<script setup lang="ts">
import { computed, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { errorMessage, graphql } from '@/graphql'
import { formatWhen } from '@/transcriptions'
import { useLocale } from '@/useLocale'
import { CANCEL_FETCH, fetchLine, fetchOn } from '@/videoImports'
import {
  EXPORT_VIDEOS, type ExportFetch, exportBlocked, exportFetches, exportLine, FETCH_MISSING, type MissingVideos, usable,
  type YouTubeExportState,
} from '@/youtubeExport'

// Google's export of the channel's videos, their original files, on the YouTube page: how the latest is, Export the
// videos (once a day, as Google allows), and Fetch all missing videos, every released episode's full video MetaOS
// hasn't got, from the export, each fetched on its own, as on an episode's page; then how those fetches go. The page
// loads it with the channel and passes it in; what's done here asks it to load again.
const props = defineProps<{ state: YouTubeExportState, fetches: ExportFetch[] }>()
const emit = defineEmits<{ changed: [] }>()
const { t, dateLocale, path } = useLocale()

const line = computed(() => exportLine(props.state, t, dateLocale.value))
const blocked = computed(() => exportBlocked(props.state, t, dateLocale.value))
const missing = computed(() => (usable(props.state) ? props.state.missing.fetching.length : 0))
const shown = computed(() => exportFetches(props.fetches))
const latest = computed(() => props.state.latest)
const expired = computed(() => latest.value?.status === 'READY' && !latest.value.usable)

const busy = ref(false)
const error = ref<string>()
// What fetching them all did: how many it started, and those it left, and why
const fetched = ref<MissingVideos>()

async function act(what: () => Promise<unknown>, failed: string) {
  if (busy.value) return
  busy.value = true
  error.value = undefined
  try {
    await what()
    emit('changed')
  } catch (e) {
    error.value = t(failed, { error: errorMessage(e, t) })
  } finally {
    busy.value = false
  }
}

const exportVideos = () => act(() => graphql(EXPORT_VIDEOS), 'youtubeExport.exportFailed')

const fetchAll = () => act(async () => {
  fetched.value = (await graphql<{ fetchMissingEpisodeVideos: MissingVideos }>(FETCH_MISSING)).fetchMissingEpisodeVideos
}, 'youtubeExport.fetchFailed')

const cancel = (fetch: ExportFetch) => act(() => graphql(CANCEL_FETCH, { id: fetch.id }), 'youtubeExport.cancelFailed')

const episodeLink = (fetch: ExportFetch) => (fetch.episode ? path(`/episodes/${fetch.episode.code ?? fetch.episode.id}`) : null)
</script>

<template>
  <section class="export" aria-labelledby="export-heading">
    <div class="heading">
      <h2 id="export-heading">{{ t('youtubeExport.title') }}</h2>
      <span class="note">{{ t('youtubeExport.about') }}</span>
    </div>
    <div class="state">
      <p class="line" :class="{ problem: latest?.status === 'FAILED' || expired }" role="status">{{ line }}</p>
      <p v-if="expired" class="line problem">{{ t('youtubeExport.expired') }}</p>
      <p v-if="latest?.note" class="line muted">{{ latest.note }}</p>
      <div class="actions">
        <button
          type="button" class="button" :aria-disabled="busy || !!blocked || undefined" :aria-describedby="blocked ? 'export-blocked' : undefined"
          @click="!blocked && exportVideos()"
        >
          {{ latest ? t('youtubeExport.exportAgain') : t('youtubeExport.export') }}
        </button>
        <span v-if="blocked && state.connected" id="export-blocked" class="muted">{{ blocked }}</span>
        <button
          v-if="usable(state)" type="button" class="button primary" :aria-disabled="busy || !missing || undefined"
          @click="missing && fetchAll()"
        >
          {{ missing ? t('youtubeExport.fetchMissing', { n: missing }, missing) : t('youtubeExport.nothingMissing') }}
        </button>
      </div>
      <p v-if="error" class="line problem" role="alert">{{ error }}</p>
      <template v-if="fetched">
        <p class="line" role="status">
          {{ t('youtubeExport.fetchedMissing', { n: fetched.fetching.length }, fetched.fetching.length) }}
          {{ t('youtubeExport.skipped', { n: fetched.skipped.length }, fetched.skipped.length) }}
        </p>
        <details v-if="fetched.skipped.length" class="skipped">
          <summary>{{ t('youtubeExport.whySkipped') }}</summary>
          <ul>
            <li v-for="one in fetched.skipped" :key="one.code"><span class="code">{{ one.code }}</span> {{ one.why }}</li>
          </ul>
        </details>
      </template>
    </div>

    <ul v-if="shown.length" class="fetches">
      <li v-for="fetch in shown" :key="fetch.id" class="fetch" :class="fetch.status.toLowerCase()">
        <span class="code">{{ fetch.episode?.code ?? '—' }}</span>
        <div class="what">
          <RouterLink v-if="episodeLink(fetch)" :to="episodeLink(fetch)!" class="title" lang="sl">{{ fetch.episode?.title }}</RouterLink>
          <span class="file">{{ fetch.name }}</span>
        </div>
        <span class="status" :role="fetchOn(fetch) ? 'status' : undefined">{{ fetchLine(fetch, t, dateLocale) }}</span>
        <span class="when">{{ formatWhen(fetch.createdAt, dateLocale) }}</span>
        <div class="buttons">
          <button v-if="fetchOn(fetch)" type="button" class="button small" :aria-disabled="busy || undefined" @click="cancel(fetch)">
            {{ t('videoFetch.cancel') }}
          </button>
        </div>
      </li>
    </ul>
  </section>
</template>

<style scoped lang="scss">
.heading .note {
  margin-left: 4px;
}

.state {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 11px 0 16px;
  border-top: 1px solid var(--rule);
  font-size: var(--text-small);
  line-height: 20px;
}

.line {
  margin: 0;
}

.muted {
  color: var(--muted);
}

.problem {
  color: var(--accent-text);
}

.actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 12px;
}

.skipped {
  color: var(--muted);

  summary {
    cursor: pointer;
    color: var(--ink);
  }

  ul {
    margin: 6px 0 0;
    padding: 0;
    list-style: none;
  }
}

.code {
  font-family: var(--font-mono);
  color: var(--muted);
}

.fetches {
  margin: 0;
  padding: 0;
  list-style: none;
}

// As an upload's row: its episode's code in a column of its own, what, how far, when, and Cancel
.fetch {
  display: grid;
  grid-template-columns: 72px minmax(0, 2fr) minmax(0, 2fr) minmax(0, 1fr) 120px;
  column-gap: 16px;
  align-items: start;
  padding: 11px 0;
  border-top: 1px solid var(--rule);
  font-size: var(--text-small);
  line-height: 20px;
}

.what {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.title {
  font-size: var(--text-body);
  font-weight: 500;
  color: var(--ink);
  overflow-wrap: anywhere;

  &:hover {
    color: var(--accent-text);
  }
}

.file, .when {
  color: var(--muted);
  overflow-wrap: anywhere;
}

.status {
  font-weight: 500;
}

.failed .status {
  color: var(--accent-text);
}

.cancelled .status {
  color: var(--muted);
}

.buttons {
  display: flex;
  justify-content: flex-end;
}

@media (max-width: 640px) {
  .fetch {
    grid-template-columns: 60px minmax(0, 1fr);
  }

  .what, .status, .when, .buttons {
    grid-column: 2;
  }

  .buttons {
    justify-content: flex-start;
  }
}
</style>
