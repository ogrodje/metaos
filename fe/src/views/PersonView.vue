<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { navigateTo } from '#imports'
import { type Account, ACCOUNT_FIELDS } from '@/accounts'
import { keepUnchanged, useLiveRefresh } from '@/changes'
import EpisodeCard from '@/components/EpisodeCard.vue'
import EpisodeRow from '@/components/EpisodeRow.vue'
import Fact from '@/components/Fact.vue'
import FactGroup from '@/components/FactGroup.vue'
import FactPanel from '@/components/FactPanel.vue'
import LoadError from '@/components/LoadError.vue'
import LoadingRows from '@/components/LoadingRows.vue'
import NotFound from '@/components/NotFound.vue'
import PersonAvatar from '@/components/PersonAvatar.vue'
import PictureEdit from '@/components/PictureEdit.vue'
import ProfileEdit from '@/components/ProfileEdit.vue'
import PersonSignIns, { type MyAccount } from '@/components/PersonSignIns.vue'
import PersonPosts from '@/components/PersonPosts.vue'
import WriterSwitch from '@/components/WriterSwitch.vue'
import SocialLinks from '@/components/SocialLinks.vue'
import ViewToggle, { type ListView } from '@/components/ViewToggle.vue'
import { type Episode, EPISODE_FIELDS, episodePath, LIST_PICTURE_FIELDS, type Role, roleName } from '@/episodes'
import { errorMessage, graphql } from '@/graphql'
import { IMAGE_FIELDS } from '@/images'
import { seasonOf, seasonTitle } from '@/lists'
import { organisationPath, type Work, WORK_FIELDS, workPeriod } from '@/organisations'
import { isPersonId, type Person, personPath, rolesOf, socialLinks } from '@/people'
import { POST_ITEM_FIELDS, type PostItem, writerPath } from '@/posts'
import { useQueryState } from '@/query'
import { personData, shorten, usePageMeta, useSiteUrl } from '@/seo'
import { useFirstLoad } from '@/ssr'
import { useAuthStore } from '@/stores/auth'
import { usePageTitle } from '@/title'
import { useLocale } from '@/useLocale'

/** A person with everything about them, for their page: their episodes whole, those they recommended, and their sign-ins */
interface PersonDetails extends Omit<Person, 'episodes' | 'accounts'> {
  episodes: { episode: Episode, roles: Role[] }[]
  recommended: Episode[]
  accounts: Account[]
  // Where they work or worked, the team's
  organisations: (Work & { organisation: { id: string, name: string } })[]
  // Their address, /people/<handle>; whether the team turned writing on for them; their published posts
  handle: string | null
  writer: boolean
  posts: PostItem[]
}

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()
const { t, dateLocale, path } = useLocale()
const siteUrl = useSiteUrl()

// The page is for the person in the path when it opens: going to another person opens another page. At their handle
// (OG-143), or by their ID or a handle they had, which lead to the one they have now
const id = String(route.params.id)
const byHandle = !isPersonId(id)

// Undefined while it loads; null when there's no such person, or none the user may see
const person = ref<PersonDetails | null>()
const error = ref<string>()
// Your account, which may say this person is you, and whether you may link accounts to people
const me = ref<MyAccount | null>()
const canLinkAccounts = ref(false)
// The person you are, by your account or your verified email, whose profile you keep (OG-109)
const myPerson = ref<string | null>(null)
// Whether you write posts: staff, and members the team turned writing on for (Posts.kt)
const iWrite = ref(false)

interface PersonPage {
  person: PersonDetails | null
  me: { person: { id: string } | null, account: MyAccount | null, canLinkAccounts: boolean, writer: boolean } | null
}

// Everything about them, and your account; for anyone not on the team, only their released episodes, and none they
// recommended nor their sign-ins
async function fetchPerson(id: string) {
  return graphql<PersonPage>(`query ($id: ${byHandle ? 'String!' : 'ID!'}) {
    person: ${byHandle ? 'personByHandle(handle: $id)' : 'person(id: $id)'} {
      id name handle writer bio homepageUrl linkedinUrl twitterUrl instagramUrl facebookUrl githubUrl avatar { ${IMAGE_FIELDS} }
      posts { ${POST_ITEM_FIELDS} }
      episodes { episode { ${EPISODE_FIELDS} ${LIST_PICTURE_FIELDS} } roles }
      recommended { ${EPISODE_FIELDS} }
      accounts { ${ACCOUNT_FIELDS} }
      organisations { ${WORK_FIELDS} organisation { id name } }
    }
    me { person { id } account { id username name email person { id } } canLinkAccounts writer }
  }`, { id })
}

function show(data: PersonPage) {
  person.value = keepUnchanged(person.value, data.person)
  me.value = keepUnchanged(me.value, data.me?.account ?? null)
  canLinkAccounts.value = data.me?.canLinkAccounts === true
  myPerson.value = data.me?.person?.id ?? null
  iWrite.value = data.me?.writer === true
}

// Only the latest load counts: an earlier one may answer after it
let loads = 0

// Quietly when MetaOS's data changes: what's shown stays until the new is there, and stays if it doesn't come
async function loadPerson(id: string, quietly = false) {
  const load = ++loads
  try {
    const data = await fetchPerson(id)
    if (load !== loads) return
    show(data)
    error.value = undefined
  } catch (e) {
    if (load !== loads) return
    if (quietly) throw e
    error.value = errorMessage(e, t)
  }
}

// First as anyone may see them, as the server rendered it
const first = await useFirstLoad(`person:${byHandle ? '@' : ''}${id}`, () => fetchPerson(id))
if (first.data) show(first.data)
error.value = first.error

// Everyone is at their handle, the one they have now: from their ID's address, or a handle they had, for good
function atTheirHandle(handle: string | null | undefined) {
  if (!handle || (byHandle && handle === id)) return undefined
  return { path: path(writerPath(handle)), query: route.query, hash: route.hash }
}
const moved = atTheirHandle(first.data?.person?.handle)
if (moved) await navigateTo(moved, { redirectCode: 301, replace: true })
// As the team, or a member, sees them once signed in
watch(() => person.value?.handle, (handle) => {
  const to = atTheirHandle(handle)
  if (to) void router.replace(to)
})

// Again when the user signs in or out: on the team, with all of their episodes, also of someone who isn't on a released
// one, who was none so far, and loads until it's known; a member, with those in the works, and their own page
watch(() => [auth.member, auth.team], () => {
  if (person.value === null) person.value = undefined
  void loadPerson(id)
})
useLiveRefresh(() => loadPerson(id, true))

usePageTitle(() => person.value?.name)

// For search engines and link previews: who they are and their picture
usePageMeta(() => {
  const shown = person.value
  if (!shown) return {}
  // E.g. Engineer @ Somewhere. Host, guest on Ogrodje.
  const about = [shown.bio?.replace(/[\s.]+$/, ''), shown.episodes.length ? t('person.onOgrodje', { roles: rolesOf(shown, t) }) : null]
    .filter(Boolean)
  return {
    path: path(personPath(shown)),
    description: about.length ? shorten(`${about.join('. ')}.`) : null,
    image: shown.avatar,
    structured: personData(shown, siteUrl),
  }
})

// After a link or an unlink, as the Discussion does after a comment
function reloadQuietly() {
  loadPerson(id, true).catch((e) => console.error('The person did not load again', e))
}

// In the order an episode's people are listed
const ROLES: Role[] = ['HOST', 'CO_HOST', 'GUEST', 'PRODUCER', 'CONSULTANT', 'DESIGNER', 'CANDIDATE']

// How many episodes they're on as each role, hosts first: also which of them are shown
const roleCounts = computed(() => ROLES.flatMap((role) => {
  const count = (person.value?.episodes ?? []).filter((on) => on.roles.includes(role)).length
  return count ? [{ role, count }] : []
}))
const role = useQueryState<Role | 'all'>('role', 'all', ['all', ...ROLES])
function pick(picked: Role) {
  role.value = role.value === picked ? 'all' : picked
}

// Their episodes, those of the role picked, each with what they are on it
const theirs = computed(() => (person.value?.episodes ?? [])
  .filter((on) => role.value === 'all' || on.roles.includes(role.value))
  .map((on) => ({ episode: on.episode, as: on.roles.map((r) => roleName(r, t)).join(', ') })))

// Being made, and ideas, the team's: first, as that's what's next
const comingUp = computed(() => theirs.value.filter(({ episode }) => episode.status !== 'PUBLISHED'))
const released = computed(() => theirs.value.filter(({ episode }) => episode.status === 'PUBLISHED'))

// Released ones by season, as the Episodes page lists them
const bySeason = computed(() => {
  const groups = new Map<string, typeof released.value>()
  for (const on of released.value) {
    const title = seasonTitle(seasonOf(on.episode), t)
    groups.set(title, [...(groups.get(title) ?? []), on])
  }
  return [...groups].map(([title, episodes]) => ({ title, episodes }))
})

const view = useQueryState<ListView>('view', 'list', ['list', 'grid'])

// Where it began: their first released episode, the oldest
const firstOn = computed(() => released.value.length ? (person.value?.episodes ?? [])
  .filter((on) => on.episode.status === 'PUBLISHED').at(-1)?.episode : undefined)

// What they recommended: the first few, until all are asked for
const RECOMMENDED = 5
const allRecommended = ref(false)
const recommended = computed(() => {
  const all = person.value?.recommended ?? []
  return allRecommended.value ? all : all.slice(0, RECOMMENDED)
})

const hasLinks = computed(() => (person.value ? socialLinks(person.value).length > 0 : false))

// Your own page, once you're a member: you keep your profile and picture; the team keeps anyone's (Profiles.kt)
const mine = computed(() => auth.member && !!person.value && myPerson.value === person.value.id)
// And you write there, when you're a writer
const writesHere = computed(() => mine.value && iWrite.value)

// A writer's posts come first (OG-143), and their released episodes are a row of cards under them until all are asked
// for, or a role is picked; without posts, the page is their episodes as ever
const hasPosts = computed(() => !!person.value && (person.value.posts.length > 0 || writesHere.value))
const allReleased = ref(false)
const condensed = computed(() => hasPosts.value && !allReleased.value && role.value === 'all' && released.value.length > 3)
const editable = computed(() => auth.team || mine.value)
const editing = ref(false)
</script>

<template>
  <main class="content">
    <LoadError v-if="error" :what="t('person.what')" :error="error" @retry="loadPerson(id)"/>
    <!-- None so far, while it's checked whether the user is on the team, who may see everyone -->
    <LoadingRows v-else-if="person === undefined || (person === null && auth.likelyTeam && !auth.ready)" :rows="6"
                 :label="t('person.loading')"/>
    <NotFound v-else-if="person === null" :title="t('person.notFound.title')">
      <template v-if="auth.team">{{ t('person.notFound.team') }}</template>
      <template v-else>{{ t('person.notFound.everyone') }}</template>
    </NotFound>

    <!-- Who they are, as an episode's page has what it is; at the right their episodes as what, and where they're online;
         under them their episodes -->
    <div v-else class="workspace">
      <div class="lead">
        <header class="person">
          <PersonAvatar :image="person.avatar" :name="person.name" :size="96"/>
          <div class="title">
            <h1>{{ person.name }}</h1>
            <p v-if="person.episodes.length" class="meta">{{ rolesOf(person, t) }}</p>
            <p v-if="person.bio" class="subtitle">{{ person.bio }}</p>
            <p v-if="mine" class="yours">{{ t('profile.yours') }}</p>
            <!-- Their avatar and profile, their own to change, and the team's -->
            <div v-if="editable" class="edits">
              <PictureEdit class="avatar-edit" :of="{ person: person.id }" :image="person.avatar" @changed="reloadQuietly"/>
              <button v-if="!editing" type="button" class="text-button" @click="editing = true">{{ t('profile.edit') }}</button>
            </div>
          </div>
        </header>
        <ProfileEdit v-if="editable && editing" class="profile-edit" :person="person" @saved="reloadQuietly" @close="editing = false"/>
      </div>

      <FactPanel :label="t('person.about', { name: person.name })" tall>
        <FactGroup v-if="roleCounts.length || person.recommended.length" :title="t('person.onEpisodes')" :count="person.episodes.length">
          <!-- Each also shows only those -->
          <ul class="roles" :aria-label="t('person.byRole')">
            <li v-for="{ role: r, count } in roleCounts" :key="r">
              <button type="button" class="role" :aria-pressed="role === r" @click="pick(r)">
                <span class="name">{{ roleName(r, t) }}</span><b>{{ count }}</b>
              </button>
            </li>
            <li v-if="person.recommended.length">
              <a class="role" href="#recommended"><span class="name">{{ t('person.recommendedRole') }}</span><b>{{ person.recommended.length }}</b></a>
            </li>
          </ul>
        </FactGroup>
        <!-- Where they work now, then where they did, the team's -->
        <FactGroup v-if="person.organisations.length" :title="t('person.worksAt')">
          <ul class="work">
            <li v-for="work in person.organisations" :key="work.id" :class="{ former: !work.current }">
              <RouterLink :to="path(organisationPath(work.organisation))">{{ work.organisation.name }}</RouterLink>
              <span v-if="work.title || workPeriod(work, t, dateLocale)" class="aside">
                {{ [work.title, workPeriod(work, t, dateLocale)].filter(Boolean).join(' · ') }}
              </span>
            </li>
          </ul>
        </FactGroup>
        <!-- Whether they write posts, which the team turns on and off (Posts.kt) -->
        <FactGroup v-if="auth.team" :title="t('posts.writing')">
          <WriterSwitch :person="person" @changed="reloadQuietly"/>
        </FactGroup>
        <FactGroup v-if="hasLinks || firstOn">
          <dl>
            <Fact v-if="hasLinks" :label="t('person.online')"><span class="icons"><SocialLinks :person="person"/></span></Fact>
            <Fact v-if="person.homepageUrl" :label="t('person.website')">
              <a :href="person.homepageUrl">{{ person.homepageUrl.replace(/^https?:\/\/(www\.)?/, '').replace(/\/$/, '') }}</a>
            </Fact>
            <Fact v-if="firstOn" :label="t('person.firstOn')">
              <RouterLink :to="path(episodePath(firstOn))">{{ firstOn.code ?? firstOn.title }}</RouterLink> <span class="aside" lang="sl">{{ firstOn.title }}</span>
            </Fact>
          </dl>
        </FactGroup>
      </FactPanel>

      <div class="main">
        <p v-if="!person.episodes.length && !person.recommended.length && !hasPosts" class="note">
          {{ t('person.noEpisodes') }}
        </p>

        <!-- What they wrote, the latest first; on your own page, where you write -->
        <PersonPosts v-if="hasPosts" :posts="person.posts" :handle="person.handle" :writes-here="writesHere"/>

        <section v-if="comingUp.length" aria-labelledby="coming-up">
          <div class="heading">
            <h2 id="coming-up">{{ t('person.comingUp') }}</h2>
            <span class="count">{{ comingUp.length }}</span>
          </div>
          <ul class="episodes">
            <EpisodeRow v-for="on in comingUp" :key="on.episode.id" :episode="on.episode" :role="on.as"/>
          </ul>
        </section>

        <section v-if="released.length" aria-labelledby="released">
          <div class="heading">
            <h2 id="released">{{ hasPosts ? t('person.onOgrodjeHeading') : t('person.released') }}</h2>
            <span class="count">{{ released.length }}</span>
            <button v-if="condensed" type="button" class="text-button more" @click="allReleased = true">
              {{ t('people.showAll', { n: released.length }, released.length) }}
            </button>
            <ViewToggle v-else v-model="view" class="view"/>
          </div>
          <ul v-if="condensed" class="episode-cards">
            <EpisodeCard v-for="on in released.slice(0, 3)" :key="on.episode.id" :episode="on.episode" :role="t('person.as', { roles: on.as })"/>
          </ul>
          <ul v-else-if="view === 'grid'" class="episode-cards">
            <EpisodeCard v-for="on in released" :key="on.episode.id" :episode="on.episode" :role="t('person.as', { roles: on.as })"/>
          </ul>
          <template v-for="group in bySeason" v-else :key="group.title">
            <h3 class="subheading">{{ group.title }} <span class="count">{{ group.episodes.length }}</span></h3>
            <ul class="episodes">
              <EpisodeRow v-for="on in group.episodes" :key="on.episode.id" :episode="on.episode" :role="on.as" thumbnail/>
            </ul>
          </template>
        </section>

        <section v-if="person.recommended.length" id="recommended" aria-labelledby="recommended-heading">
          <div class="heading">
            <h2 id="recommended-heading">{{ t('person.recommended') }}</h2>
            <span class="count">{{ person.recommended.length }}</span>
            <button v-if="person.recommended.length > RECOMMENDED" type="button" class="text-button more" :aria-expanded="allRecommended"
                    @click="allRecommended = !allRecommended">
              {{ allRecommended ? t('person.showFirstFew') : t('people.showAll', { n: person.recommended.length }, person.recommended.length) }}
            </button>
          </div>
          <ul class="episodes">
            <EpisodeRow v-for="episode in recommended" :key="episode.id" :episode="episode"/>
          </ul>
        </section>

        <PersonSignIns :person="person" :accounts="person.accounts" :me="me" :can-link="canLinkAccounts" @changed="reloadQuietly"/>
      </div>
    </div>
  </main>
</template>

<style scoped lang="scss">
@use '../assets/page';

// Their picture beside who they are
.person {
  display: flex;
  align-items: center;
  gap: 20px;
}

// Under what it is, as the team changes it
// Its picture and profile, side by side under the name; the profile's form under the lead
.edits {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 4px 16px;
  margin-top: 8px;
}

.yours {
  margin-top: 4px;
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--accent-text);
}

.profile-edit {
  margin-top: 24px;
  padding-top: 24px;
  border-top: 1px solid var(--rule);
}

// How many episodes as what, a line each, as Home's stages are; each a button that shows only those, pressed while it
// does
.roles {
  padding: 0;
  list-style: none;

  li + li {
    border-top: 1px solid var(--rule);
  }
}

.role {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  width: 100%;
  padding: 6px 8px;
  margin: 0 -8px;
  box-sizing: content-box;
  font-size: var(--text-small);
  line-height: 20px;
  text-align: left;
  color: var(--ink);
  background: none;
  border: 0;
  border-radius: var(--radius-sm);
  cursor: pointer;

  .name::first-letter {
    text-transform: uppercase;
  }

  .name {
    display: inline-block;
  }

  b {
    font-weight: 600;
    font-variant-numeric: tabular-nums;
  }

  &:hover {
    color: var(--ink);
    background: var(--hover);
  }

  &[aria-pressed="true"] {
    color: #FFFFFF;
    background: var(--ink);
  }
}

.view {
  margin-left: auto;
  align-self: center;
}

.icons {
  display: flex;
  flex-wrap: wrap;
  margin: calc((20px - var(--icon-link)) / 2) 0 calc((20px - var(--icon-link)) / 2) var(--icon-link-inset);
}

.aside {
  color: var(--muted);
}

.work {
  display: grid;
  gap: 4px;
  padding: 0;
  list-style: none;

  li {
    display: flex;
    flex-wrap: wrap;
    gap: 0 8px;
  }

  a {
    @include page.link;
  }

  .former a {
    color: var(--secondary);
  }
}

dd a {
  @include page.link;
}

@media (max-width: 640px) {
  .person {
    gap: 14px;
  }
}
</style>
