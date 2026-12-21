<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { concerns, LONG_IN_PRODUCTION_DAYS, SOON_DAYS } from '@/attention'
import { keepUnchanged, useLiveRefresh } from '@/changes'
import ConcernRow from '@/components/ConcernRow.vue'
import EpisodeCard from '@/components/EpisodeCard.vue'
import JoinOgrodje from '@/components/JoinOgrodje.vue'
import LoadError from '@/components/LoadError.vue'
import LoadingRows from '@/components/LoadingRows.vue'
import RecentActivity from '@/components/RecentActivity.vue'
import SessionCard from '@/components/SessionCard.vue'
import SupporterLogos from '@/components/SupporterLogos.vue'
import StageBar from '@/components/StageBar.vue'
import {
  bySession, type Change, CHANGE_FIELDS, daysFrom, type Episode, EPISODE_FIELDS, episodePath, type EpisodeStatus,
  LIST_PICTURE_FIELDS, listPicture, relativeDate, type SessionGroup,
} from '@/episodes'
import { src, srcset } from '@/images'
import { graphql } from '@/graphql'
import { usePageMeta } from '@/seo'
import { useFirstLoad } from '@/ssr'
import { useAuthStore } from '@/stores/auth'
import { useLocale } from '@/useLocale'

const auth = useAuthStore()
const { t, dateLocale, path } = useLocale()

const released = ref<Episode[]>()
// What went wrong, said in the page's language as it's shown (LoadError)
const releasedError = ref<unknown>()

// What's being made - for the team only. The episodes as they come, for what needs attention, and by recording
// session, for their lists.
const making = ref<{ upcoming: Episode[], inProduction: Episode[] }>()
const upcoming = ref<SessionGroup[]>()
const inProduction = ref<SessionGroup[]>()
const makingError = ref<unknown>()

// How many episodes are at each stage, and what the team did lately: the team's too
const stages = ref<{ status: EpisodeStatus, count: number }[]>()
const recent = ref<Change[]>()
const STAGES: EpisodeStatus[] = ['IDEA', 'PLANNED', 'SCHEDULED', 'RECORDED', 'IN_PRODUCTION', 'READY', 'EARLY_ACCESS', 'PUBLISHED']

// What needs attention, the most pressing first: a recording date that passed, then what's coming up without what it
// needs, then the latest releases that aren't on YouTube or Patreon, then what's been in production long
const attention = computed(() => (making.value
  ? concerns(making.value.upcoming, making.value.inProduction, t, new Date(), released.value ?? [])
  : []))

interface Section {
  id: string
  title: string
  groups: SessionGroup[]
  count: number
}

// What's coming up first, as it's what's due; only those with episodes in them, once they've loaded
const sections = computed(() =>
  [
    { id: 'upcoming-recordings', title: t('home.upcoming'), groups: upcoming.value },
    { id: 'in-production', title: t('home.inProduction'), groups: inProduction.value },
  ].flatMap(({ id, title, groups }): Section[] =>
    groups?.length ? [{ id, title, groups, count: groups.reduce((n, group) => n + group.episodes.length, 0) }] : []),
)

// A session's date that passed while it's still among the upcoming recordings (a cancelled one says so instead)
function overdue(section: Section, group: SessionGroup) {
  return section.id === 'upcoming-recordings' && !!group.session && !group.session.cancelledAt
    && daysFrom(new Date(), group.session.date) < 0
}

async function fetchReleased() {
  return (await graphql<{ releasedEpisodes: Episode[] }>(`{
    releasedEpisodes(limit: 8) { ${EPISODE_FIELDS} ${LIST_PICTURE_FIELDS} }
  }`)).releasedEpisodes
}

// The lists load again when the user signs in or out, as on the team they have more in them, e.g. docs, and quietly
// when MetaOS's data changes: what's shown stays until the new lists are there, and stays if they don't come. Only the
// latest load counts: an earlier one may answer after it.
let loads = 0

async function loadReleased(load: number, quietly: boolean) {
  try {
    const loaded = await fetchReleased()
    if (load !== loads) return
    released.value = keepUnchanged(released.value, loaded)
    releasedError.value = undefined
  } catch (error) {
    if (load !== loads) return
    if (quietly) throw error
    releasedError.value = error
  }
}

async function loadMaking(load: number, quietly: boolean) {
  try {
    const data = await graphql<{
      upcomingRecordings: Episode[]
      inProduction: Episode[]
      episodes: { status: EpisodeStatus }[]
      ideas: { id: string }[]
      recentChanges: Change[]
    }>(`{
      upcomingRecordings { ${EPISODE_FIELDS} }
      inProduction { ${EPISODE_FIELDS} }
      episodes { status }
      ideas { id }
      recentChanges(limit: 60) { ${CHANGE_FIELDS} about { kind id name code path } }
    }`)
    if (load !== loads) return
    making.value = keepUnchanged(making.value, { upcoming: data.upcomingRecordings, inProduction: data.inProduction })
    stages.value = keepUnchanged(stages.value, STAGES.map((status) => ({
      status, count: status === 'IDEA' ? data.ideas.length : data.episodes.filter((e) => e.status === status).length,
    })))
    recent.value = keepUnchanged(recent.value, data.recentChanges)
    upcoming.value = keepUnchanged(upcoming.value, bySession(data.upcomingRecordings))
    inProduction.value = keepUnchanged(inProduction.value, bySession(data.inProduction))
    makingError.value = undefined
  } catch (error) {
    if (load !== loads) return
    if (quietly) throw error
    makingError.value = error
  }
}

function loadLists(quietly = false) {
  const load = ++loads
  if (!quietly) {
    making.value = undefined
    upcoming.value = undefined
    inProduction.value = undefined
    makingError.value = undefined
    releasedError.value = undefined
  }
  return Promise.all([loadReleased(load, quietly), auth.team && loadMaking(load, quietly)])
}

// First the releases, as the server rendered them; what's being made, the team's, in the browser only, once it's known
// the user is on the team, which it already is when they came from another page
const first = await useFirstLoad('releases', fetchReleased)
released.value = first.data
releasedError.value = first.error

watch(() => auth.team, () => void loadLists())
onMounted(() => {
  if (auth.team) void loadMaking(++loads, false)
})
useLiveRefresh(() => loadLists(true))

usePageMeta(() => ({
  description: t('home.description'),
}))
</script>

<template>
  <main class="content">
    <h1 class="visually-hidden">{{ t('pages.home') }}</h1>

    <!-- Signed in, what's being made, and of it first what needs attention; at the side how many are at each stage, the
         releases and what the team did lately. Its place is kept while one who was signed in last time is checked. -->
    <div v-if="auth.likelyTeam" class="home">
      <div class="main">
        <LoadError v-if="makingError" :what="t('home.makingWhat')" :error="makingError"
                   @retry="loadLists()"/>
        <section v-else-if="!making" aria-labelledby="needs-attention">
          <div class="heading"><h2 id="needs-attention">{{ t('home.needsAttention') }}</h2></div>
          <LoadingRows :rows="3" :label="t('home.loadingMaking')"/>
        </section>

        <template v-else>
          <section aria-labelledby="needs-attention">
            <div class="heading">
              <h2 id="needs-attention">{{ t('home.needsAttention') }}</h2>
              <span class="count">{{ attention.length }}</span>
            </div>
            <ul v-if="attention.length" class="episodes">
              <ConcernRow v-for="concern in attention" :key="concern.episode.id" :concern="concern"/>
            </ul>
            <p v-else class="all-clear">{{ t('home.allClear', { soon: SOON_DAYS, long: LONG_IN_PRODUCTION_DAYS }) }}</p>
          </section>

          <!-- What's being made, by recording session, each a card with its episodes a line each -->
          <section v-for="section in sections" :key="section.id" :aria-labelledby="section.id">
            <div class="heading">
              <h2 :id="section.id">{{ section.title }}</h2>
              <span class="count">{{ section.count }}</span>
            </div>
            <SessionCard v-for="group in section.groups" :key="group.key" :group="group" :overdue="overdue(section, group)"/>
          </section>
        </template>
      </div>

      <aside class="rail" :aria-label="t('home.lately')">
        <section v-if="!makingError" aria-labelledby="by-stage">
          <div class="heading"><h2 id="by-stage">{{ t('home.byStage') }}</h2></div>
          <StageBar v-if="stages" :counts="stages"/>
          <LoadingRows v-else :rows="4" :label="t('home.loadingStages')"/>
        </section>

        <section aria-labelledby="latest-releases">
          <div class="heading">
            <h2 id="latest-releases">{{ t('home.latestReleases') }}</h2>
            <RouterLink class="text-button more" :to="path('/episodes')">{{ t('home.allEpisodes') }}</RouterLink>
          </div>
          <LoadError v-if="releasedError" :what="t('home.latestWhat')" :error="releasedError" @retry="loadLists()"/>
          <LoadingRows v-else-if="!released" :rows="3" :label="t('home.loadingLatest')"/>
          <ul v-else class="releases">
            <li v-for="episode in released.slice(0, 3)" :key="episode.id">
              <RouterLink class="shot" :to="path(episodePath(episode))" tabindex="-1" aria-hidden="true">
                <img v-if="listPicture(episode)" :src="src(listPicture(episode)!, 320)" :srcset="srcset(listPicture(episode)!)" sizes="56px" alt="">
              </RouterLink>
              <div>
                <RouterLink class="title" :to="path(episodePath(episode))" lang="sl">{{ episode.title }}</RouterLink>
                <p class="meta"><span class="code">{{ episode.code }}</span><template v-if="episode.airedDate"> · {{ relativeDate(episode.airedDate, dateLocale) }}</template></p>
              </div>
            </li>
          </ul>
        </section>

        <section aria-labelledby="recent-activity">
          <div class="heading"><h2 id="recent-activity">{{ t('home.recentActivity') }}</h2></div>
          <RecentActivity v-if="recent" :changes="recent"/>
          <LoadingRows v-else-if="!makingError" :rows="4" :label="t('home.loadingRecent')"/>
        </section>
      </aside>
    </div>

    <!-- Everyone else: the releases, as the server renders them, then the call to join Ogrodje's professionals, or for a
         member what they do (OG-109) -->
    <template v-else>
      <section aria-labelledby="latest-releases">
        <div class="heading">
          <h2 id="latest-releases">{{ t('home.latestReleases') }}</h2>
          <RouterLink class="text-button more" :to="path('/episodes')">{{ t('home.allEpisodes') }}</RouterLink>
        </div>
        <LoadError v-if="releasedError" :what="t('home.latestWhat')" :error="releasedError" @retry="loadLists()"/>
        <LoadingRows v-else-if="!released" :rows="3" tall :label="t('home.loadingLatest')"/>
        <ul v-else class="episode-cards">
          <EpisodeCard v-for="episode in released" :key="episode.id" :episode="episode"/>
        </ul>
      </section>

      <JoinOgrodje v-if="auth.ready && !auth.authenticated"/>
      <JoinOgrodje v-else-if="auth.member" member/>
    </template>

    <!-- Who supports Ogrodje, for everyone, large, as the other pages have them in their footer -->
    <SupporterLogos large class="supporters"/>
  </main>
</template>

<style scoped lang="scss">
@use '../assets/page';
@use '../assets/pictures';

// What's being made, and at the side the releases and what the team did lately
.home {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 320px;
  column-gap: 56px;
  align-items: start;

  > .main, > .rail {
    display: flex;
    flex-direction: column;
    gap: 48px;
    min-width: 0;
  }

  > .rail {
    gap: 40px;
  }
}

.releases {
  padding: 0;
  list-style: none;

  li {
    display: grid;
    grid-template-columns: 56px minmax(0, 1fr);
    gap: 12px;
    padding: 10px 0;
    border-top: 1px solid var(--rule);
  }

  .shot {
    display: block;
    aspect-ratio: 1;
    @include pictures.picture($small: true);

    img {
      display: block;
      width: 100%;
      height: 100%;
      object-fit: cover;
    }
  }

  .title {
    display: block;
    font-size: var(--text-small);
    line-height: 19px;
    font-weight: 600;
  }

  .meta {
    margin-top: 2px;
    font-size: var(--text-caption);
    line-height: 18px;
    color: var(--muted);
  }

  .code {
    font-family: var(--font-mono);
  }
}

.supporters {
  margin-top: 64px;
}

.all-clear {
  max-width: 70ch;
  padding: 12px 0;
  border-top: 1px solid var(--rule);
  color: var(--secondary);
}

// One column on narrower screens: what's being made, then the rest
@media (max-width: 960px) {
  .home {
    grid-template-columns: minmax(0, 1fr);
    row-gap: 48px;
  }
}
</style>
