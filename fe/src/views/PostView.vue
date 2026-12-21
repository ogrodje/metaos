<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { navigateTo, useHead } from '#imports'
import { keepUnchanged, useLiveRefresh } from '@/changes'
import Fact from '@/components/Fact.vue'
import FactGroup from '@/components/FactGroup.vue'
import FactPanel from '@/components/FactPanel.vue'
import LoadError from '@/components/LoadError.vue'
import LoadingRows from '@/components/LoadingRows.vue'
import MarkdownText from '@/components/MarkdownText.vue'
import NotFound from '@/components/NotFound.vue'
import PersonAvatar from '@/components/PersonAvatar.vue'
import VoteControl from '@/components/VoteControl.vue'
import { errorMessage, graphql } from '@/graphql'
import { src, srcset } from '@/images'
import { personPath } from '@/people'
import { editorPath, feedPath, type Post, POST_FIELDS, postDate, postDay, readingMinutes } from '@/posts'
import { plainText, postData, shorten, usePageMeta, useSiteUrl } from '@/seo'
import { useFirstLoad } from '@/ssr'
import { useAuthStore } from '@/stores/auth'
import { usePageTitle } from '@/title'
import { useLocale } from '@/useLocale'
import { scoreText, type Votes, votersText } from '@/votes'

// A writer's post (OG-143, Posts.kt), anyone's once it's published: what it is in its lead (title, summary, who wrote it
// and when), its cover and text in the main column at a reading measure, and at the right its votes, when it's from and
// who wrote it. Its author edits and archives it from here; the team hides one that shouldn't be here.

interface PostAt {
  post: Post
  handle: string
  slug: string
}

const auth = useAuthStore()
const route = useRoute()
const { t, dateLocale, path } = useLocale()
const siteUrl = useSiteUrl()

// The page is for the post at the address it opened at, which may be an old one of it
const handle = String(route.params.handle)
const slug = String(route.params.slug)

// Undefined while it loads; null when there's no such post, or none the user may see
const post = ref<Post | null>()
const error = ref<string>()

async function fetchPost() {
  const { postAt } = await graphql<{ postAt: PostAt | null }>(
    `query ($handle: String!, $slug: String!) { postAt(handle: $handle, slug: $slug) { handle slug post { ${POST_FIELDS} } } }`,
    { handle, slug },
  )
  return postAt
}

let loads = 0
async function load(quietly = false) {
  const current = ++loads
  try {
    const at = await fetchPost()
    if (current !== loads) return
    post.value = keepUnchanged(post.value, at?.post ?? null)
    error.value = undefined
  } catch (e) {
    if (current !== loads) return
    if (quietly) throw e
    error.value = errorMessage(e, t)
  }
}

// First as anyone sees it, as the server rendered it
const first = await useFirstLoad(`post:${handle}/${slug}`, fetchPost)
if (!first.error) post.value = first.data?.post ?? null
error.value = first.error

// An old address, by a handle or slug it had, leads to where it is now, for good
const at = first.data
if (at && (at.handle !== handle || at.slug !== slug)) {
  await navigateTo({ path: path(`/people/${at.handle}/${at.slug}`), hash: route.hash }, { redirectCode: 301, replace: true })
}

// Again once who's signed in is known: their own vote, and to its author and the team what only they see
watch(() => [auth.member, auth.team], () => void load())
useLiveRefresh(() => load(true))

usePageTitle(() => post.value?.title)

usePageMeta(() => {
  const shown = post.value
  if (!shown) return {}
  return {
    path: shown.path ? path(shown.path) : undefined,
    description: shorten(shown.summary ?? plainText(shown.body)),
    image: shown.cover,
    structured: postData(shown, siteUrl),
  }
})

// Its writer's feed, for readers that find it from the post
useHead({
  link: () => (post.value?.author?.handle
    ? [{ rel: 'alternate', type: 'application/rss+xml', title: post.value.author.name, href: siteUrl(feedPath(post.value.author.handle)) }]
    : []),
})

const date = computed(() => (post.value ? postDate(post.value) : null))
const minutes = computed(() => (post.value ? readingMinutes(post.value.body) : 0))
// Changed since it was first published, on another day
const edited = computed(() => {
  const shown = post.value
  if (!shown?.editedAt || !date.value) return null
  return postDay(shown.editedAt, dateLocale.value) !== postDay(date.value, dateLocale.value) ? shown.editedAt : null
})

// Members vote on others' posts while they're current; anyone else sees the score
const votable = computed(() => auth.member && !!post.value && !post.value.mine && !post.value.archived && post.value.status === 'PUBLISHED')

function voted(votes: Votes) {
  if (post.value) post.value = { ...post.value, votes }
}

// Its author archives it, or brings it back; the team hides it, saying why
const busy = ref(false)
const actionError = ref<string>()
const hiding = ref(false)
const reason = ref('')

async function change(mutation: string, variables: Record<string, unknown> = {}) {
  if (!post.value || busy.value) return
  busy.value = true
  actionError.value = undefined
  try {
    await graphql(`mutation ($id: ID!${Object.keys(variables).map((name) => `, $${name}: String!`).join('')}) {
      changed: ${mutation}(id: $id${Object.keys(variables).map((name) => `, ${name}: $${name}`).join('')}) { id }
    }`, { id: post.value.id, ...variables })
    hiding.value = false
    reason.value = ''
    await load(true)
  } catch (e) {
    actionError.value = errorMessage(e, t)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <main class="content">
    <LoadError v-if="error" :what="t('post.what')" :error="error" @retry="load()"/>
    <!-- None so far, while it's checked whether the user may see more, e.g. their own -->
    <LoadingRows v-else-if="post === undefined || (post === null && auth.likelyTeam && !auth.ready)" :rows="6" :label="t('post.loading')"/>
    <NotFound v-else-if="post === null" :title="t('post.notFound.title')">{{ t('post.notFound.text') }}</NotFound>

    <div v-else class="workspace">
      <div class="lead">
        <header class="title" :lang="post.language">
          <p v-if="post.hidden || post.archived || post.status !== 'PUBLISHED'" class="flags" lang="">
            <span v-if="post.hidden" class="flag hidden">{{ t('posts.status.hidden') }}</span>
            <span v-else-if="post.status !== 'PUBLISHED'" class="flag">{{ t('posts.status.unpublished') }}</span>
            <span v-if="post.archived" class="flag">{{ t('posts.status.archived') }}</span>
          </p>
          <h1>{{ post.title }}</h1>
          <p v-if="post.summary" class="subtitle">{{ post.summary }}</p>
        </header>
        <p class="byline">
          <RouterLink v-if="post.author" class="author" :to="path(personPath(post.author))">
            <PersonAvatar :image="post.author.avatar" :name="post.author.name" :size="32"/>
            <span>{{ post.author.name }}</span>
          </RouterLink>
          <span class="when">
            <time v-if="date" :datetime="date">{{ postDay(date, dateLocale) }}</time>
            <span>{{ t('post.minutes', { n: minutes }, minutes) }}</span>
          </span>
        </p>
      </div>

      <FactPanel :label="t('post.about')">
        <!-- Why the team hid it: its author's and the team's -->
        <FactGroup v-if="post.hidden" :title="t('post.hiddenTitle')">
          <p class="reason">{{ post.hiddenReason ?? t('post.hiddenNoReason') }}</p>
        </FactGroup>
        <FactGroup :title="t('votes.title')">
          <VoteControl v-if="votable" :episode-id="post.id" :title="post.title" :votes="post.votes" layout="row" on="post"
                       @voted="voted"/>
          <template v-else>
            <p class="score" :title="votersText(post.votes, t)">
              <b>{{ scoreText(post.votes.score) }}</b>
              <span>{{ t('votes.upCount', { n: post.votes.up }) }} · {{ t('votes.downCount', { n: post.votes.down }) }}</span>
            </p>
            <p class="aside">
              <template v-if="post.archived">{{ t('post.archivedVotes') }}</template>
              <template v-else-if="post.mine">{{ t('post.ownVotes') }}</template>
              <template v-else-if="!auth.member">{{ t('post.signInToVote') }}</template>
            </p>
          </template>
        </FactGroup>
        <FactGroup>
          <dl>
            <Fact v-if="date" :label="t('post.published')"><time :datetime="date">{{ postDay(date, dateLocale) }}</time></Fact>
            <Fact v-if="edited" :label="t('post.edited')"><time :datetime="edited">{{ postDay(edited, dateLocale) }}</time></Fact>
            <Fact v-if="post.archivedAt" :label="t('post.archivedOn')">
              <time :datetime="post.archivedAt">{{ postDay(post.archivedAt, dateLocale) }}</time>
            </Fact>
          </dl>
        </FactGroup>
        <FactGroup v-if="post.author" :title="t('post.author')">
          <div class="writer">
            <PersonAvatar :image="post.author.avatar" :name="post.author.name" :size="56"/>
            <div>
              <RouterLink class="name" :to="path(personPath(post.author))">{{ post.author.name }}</RouterLink>
              <p v-if="post.author.bio" class="bio">{{ post.author.bio }}</p>
              <p class="links">
                <RouterLink :to="path(personPath(post.author))">{{ t('post.allPosts') }}</RouterLink>
                <a v-if="post.author.handle" :href="feedPath(post.author.handle)">{{ t('posts.feed') }}</a>
              </p>
            </div>
          </div>
        </FactGroup>
        <!-- Its author's: edit, archive; the team's: hide -->
        <FactGroup v-if="post.mine || auth.team">
          <div class="actions">
            <RouterLink v-if="post.mine" class="button small" :to="path(editorPath(post))">{{ t('post.edit') }}</RouterLink>
            <template v-if="post.mine && post.status === 'PUBLISHED'">
              <button v-if="post.archived" type="button" class="button small" :aria-disabled="busy || undefined" @click="change('unarchivePost')">
                {{ t('post.unarchive') }}
              </button>
              <button v-else type="button" class="button small" :aria-disabled="busy || undefined" @click="change('archivePost')">
                {{ t('post.archive') }}
              </button>
            </template>
            <template v-if="auth.team">
              <button v-if="post.hidden" type="button" class="button small" :aria-disabled="busy || undefined" @click="change('unhidePost')">
                {{ t('post.unhide') }}
              </button>
              <button v-else-if="!hiding" type="button" class="text-button" @click="hiding = true">{{ t('post.hide') }}</button>
            </template>
          </div>
          <form v-if="hiding" class="hide" @submit.prevent="change('hidePost', { reason })">
            <label :for="`hide-${post.id}`">{{ t('post.hideWhy') }}</label>
            <textarea :id="`hide-${post.id}`" v-model="reason" class="input" rows="3" required/>
            <div class="actions">
              <button type="submit" class="button small danger" :aria-disabled="busy || !reason.trim() || undefined">{{ t('post.hide') }}</button>
              <button type="button" class="button small" @click="hiding = false">{{ t('common.cancel') }}</button>
            </div>
          </form>
          <p v-if="actionError" class="error" role="alert">{{ actionError }}</p>
        </FactGroup>
      </FactPanel>

      <article class="main" :lang="post.language">
        <p v-if="post.archived" class="note">{{ t('post.archivedNote') }}</p>
        <img v-if="post.cover" class="cover" :src="src(post.cover, 1280)" :srcset="srcset(post.cover)"
             sizes="(max-width: 960px) 100vw, 680px" :alt="''" :width="post.cover.width" :height="post.cover.height">
        <MarkdownText :source="post.body" article/>
      </article>
    </div>
  </main>
</template>

<style scoped lang="scss">
@use '../assets/page';
@use '../assets/pictures';

.title {
  max-width: 680px;

  h1 {
    text-wrap: balance;
  }

  .subtitle {
    margin-top: 4px;
    font-size: var(--text-lead);
    line-height: 26px;
    text-wrap: pretty;
  }
}

// Unpublished, hidden or archived: said above its title, quietly, in the accent only when the team hid it
.flags {
  display: flex;
  gap: 8px;
  margin-bottom: 4px;
}

.flag {
  padding: 0 8px;
  font-size: var(--text-caption);
  line-height: 20px;
  font-weight: 500;
  color: var(--secondary);
  background: var(--hover);
  border-radius: 999px;

  &.hidden {
    color: var(--accent-text);
    background: var(--accent-wash);
  }
}

// Who wrote it and when, under its title
.byline {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 16px;
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--muted);

  .author {
    display: inline-flex;
    align-items: center;
    gap: 10px;
    font-weight: 500;
    color: var(--ink);

    &:hover span {
      color: var(--accent-text);
    }
  }

  .when {
    display: inline-flex;
    gap: 8px;

    > * + *::before {
      content: '·';
      margin-right: 8px;
    }
  }
}

.main {
  gap: 32px;
  max-width: 680px;
}

.cover {
  display: block;
  width: 100%;
  height: auto;
  @include pictures.picture;
}

.note {
  padding: 12px 16px;
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--secondary);
  background: var(--surface);
  border-radius: var(--radius);
}

.score {
  display: flex;
  align-items: baseline;
  gap: 10px;
  font-size: var(--text-small);
  color: var(--muted);
  font-variant-numeric: tabular-nums;

  b {
    font-size: var(--text-lead);
    font-weight: 600;
    color: var(--ink);
  }
}

.aside, .reason, .bio {
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--secondary);
}

.aside:empty {
  display: none;
}

.writer {
  display: flex;
  gap: 14px;
  align-items: flex-start;

  .name {
    font-weight: 600;

    &:hover {
      color: var(--accent-text);
    }
  }

  .bio {
    margin-top: 2px;
  }

  .links {
    display: flex;
    gap: 12px;
    margin-top: 6px;
    font-size: var(--text-small);

    a {
      @include page.link;
    }
  }
}

.actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.hide {
  display: grid;
  gap: 8px;
  margin-top: 12px;
  font-size: var(--text-small);
}

.error {
  margin-top: 8px;
  font-size: var(--text-small);
  color: var(--accent-text);
}
</style>
