<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, useId, watch } from 'vue'
import { keepUnchanged, useLiveRefresh } from '@/changes'
import { errorMessage, graphql } from '@/graphql'
import { useLocale } from '@/useLocale'
import {
  CANCEL_FETCH, CLIP_SOURCE, type ClipSource, FETCH_VIDEO, fetchLine, fetchOn, PREPARE_FOR_CLIPS, progressLines, sourceLine, type VideoSource,
  VIDEO_SOURCES, withLinks, working,
} from '@/videoImports'

// Fetching an episode's full video into MetaOS from where it already is, its Dropbox or Koofr folders or its video on
// YouTube, from Google's export of the channel (episodeVideoSources), for one that has none: the videos found, the best
// guess chosen, and, for clips, Fetch the video and transcribe it (prepareEpisodeForClips), which also transcribes it
// once it's there; else Fetch the video (fetchEpisodeVideo). A video on YouTube that no export has yet says Google
// exports it first, which takes hours. Where nothing MetaOS can fetch is the whole episode, its videos on the channel
// say where in YouTube Studio a person downloads them, to upload here (to Cloud Storage), as Google's export doesn't
// reach Ogrodje's channel, a Brand Account (the problems' links). Then how it's going, as it changes (live updates, and every few seconds while
// it's on, as a place in line changes without one), with Cancel while it's fetching or waiting for the export.
const props = defineProps<{
  // The episode's code or ID
  episode: string
  // For clips, its video and a transcript of it; else its video alone
  mode: 'clips' | 'video'
  // Nothing at all when it has them already, as where it's offered whether or not it's needed
  hideWhenReady?: boolean
}>()
const emit = defineEmits<{
  // The video is there, and, for clips, its transcript too
  done: []
}>()
const { t, dateLocale } = useLocale()
const id = useId()

const source = ref<ClipSource>()
const sources = ref<VideoSource[]>()
const problems = ref<string[]>([])
const chosen = ref('')
const busy = ref(false)
const error = ref<string>()

const done = computed(() => !!source.value && (props.mode === 'clips' ? source.value.ready : !!source.value.video))
// Whether it had them when it was first loaded
const hadThem = ref(false)
const on = computed(() => working(source.value) || fetchOn(source.value?.fetch))
// With its video there, getting it ready for clips is transcribing it: no source to choose
const needsVideo = computed(() => !!source.value && !source.value.video)
const lines = computed(() => (source.value ? progressLines(source.value, t, dateLocale.value) : []))
// The one chosen is fetched once Google has exported the channel's videos
const exportFirst = computed(() => !!sources.value?.find((it) => it.ref === chosen.value)?.needsExport)
const doneLine = computed(() => {
  if (props.mode === 'clips') return t('videoFetch.ready')
  const fetch = source.value?.fetch
  return fetch?.status === 'DONE' ? fetchLine(fetch, t, dateLocale.value) : t('videoFetch.has', { name: source.value?.video?.name ?? '' })
})

async function load(quietly = false) {
  try {
    const data = await graphql<{ clipSource: ClipSource }>(CLIP_SOURCE, { episode: props.episode })
    source.value = keepUnchanged(source.value, data.clipSource)
    if (!quietly) error.value = undefined
  } catch (e) {
    if (quietly) throw e
    error.value = errorMessage(e, t)
  }
}

async function find() {
  try {
    const data = await graphql<{ episodeVideoSources: { sources: VideoSource[], problems: string[] } }>(VIDEO_SOURCES, { episode: props.episode })
    sources.value = data.episodeVideoSources.sources
    problems.value = data.episodeVideoSources.problems
    chosen.value = sources.value.find((it) => it.best)?.ref ?? sources.value[0]?.ref ?? ''
  } catch (e) {
    error.value = errorMessage(e, t)
  }
}

onMounted(async () => {
  await load()
  hadThem.value = done.value
  if (needsVideo.value && !on.value) await find()
})

// Once a fetch that was on ended without the video, e.g. failed, another can be chosen
watch(on, (now) => {
  if (!now && needsVideo.value && !sources.value) void find()
})

watch(done, (now, before) => {
  if (now && before === false) emit('done')
})

useLiveRefresh(() => load(true))

// A place in line and how far a provider got change without a live update
let asking: ReturnType<typeof setInterval> | undefined
onMounted(() => {
  asking = setInterval(() => {
    if (document.hidden || !on.value) return
    load(true).catch((e) => console.error('How the video is fetched did not load again', e))
  }, 5_000)
})
onBeforeUnmount(() => clearInterval(asking))

async function start() {
  if (busy.value) return
  busy.value = true
  error.value = undefined
  try {
    const picked = needsVideo.value ? chosen.value || null : null
    if (props.mode === 'clips') {
      const data = await graphql<{ prepareEpisodeForClips: ClipSource }>(PREPARE_FOR_CLIPS, { episode: props.episode, source: picked })
      source.value = data.prepareEpisodeForClips
    } else {
      await graphql(FETCH_VIDEO, { episode: props.episode, source: picked })
      await load(true)
    }
  } catch (e) {
    error.value = errorMessage(e, t)
  } finally {
    busy.value = false
  }
}

async function cancel() {
  const fetch = source.value?.fetch
  if (busy.value || !fetch) return
  busy.value = true
  error.value = undefined
  try {
    await graphql(CANCEL_FETCH, { id: fetch.id })
    await load(true)
    if (needsVideo.value && !sources.value) await find()
  } catch (e) {
    error.value = errorMessage(e, t)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section v-if="!(hideWhenReady && (hadThem || !source))" class="video-fetch" :aria-labelledby="`${id}-title`">
    <h4 :id="`${id}-title`" class="title">{{ mode === 'clips' ? t('videoFetch.prepareTitle') : t('videoFetch.title') }}</h4>
    <p v-if="!source && !error" class="note" role="status">{{ t('videoFetch.loading') }}</p>

    <template v-else-if="source">
      <p v-if="done" class="note" role="status">{{ doneLine }}</p>

      <template v-else>
        <ul v-if="lines.length" class="progress" role="status">
          <li v-for="line in lines" :key="line">{{ line }}</li>
        </ul>
        <button v-if="fetchOn(source.fetch)" type="button" class="button small" :aria-disabled="busy || undefined" @click="cancel">
          {{ t('videoFetch.cancel') }}
        </button>

        <template v-if="!on">
          <template v-if="needsVideo">
            <p v-if="!sources" class="note" role="status">{{ t('videoFetch.finding') }}</p>
            <p v-else-if="!sources.length" class="note">{{ t('videoFetch.none') }}</p>
            <fieldset v-else class="sources">
              <legend class="label">{{ t('videoFetch.found', { n: sources.length }, sources.length) }}</legend>
              <label v-for="each in sources" :key="each.ref" class="source">
                <input v-model="chosen" type="radio" :name="`${id}-source`" :value="each.ref">
                <span class="text">
                  <span class="name">{{ each.name }}<span v-if="each.best" class="best">{{ t('videoFetch.best') }}</span></span>
                  <span class="line">{{ sourceLine(each, t, dateLocale) }}</span>
                </span>
              </label>
            </fieldset>
            <p v-if="exportFirst" class="note">{{ t('videoFetch.exportFirst') }}</p>
            <ul v-if="problems.length" class="problems">
              <li v-for="problem in problems" :key="problem">
                <template v-for="(part, i) in withLinks(problem)" :key="i">
                  <a v-if="part.href" :href="part.href" target="_blank" rel="noopener">{{ part.text }}</a>
                  <template v-else>{{ part.text }}</template>
                </template>
              </li>
            </ul>
          </template>

          <button v-if="!needsVideo || sources?.length" type="button" class="button primary" :aria-disabled="busy || undefined" @click="start">
            <template v-if="mode === 'video'">{{ t('videoFetch.fetch') }}</template>
            <template v-else-if="needsVideo">{{ t('videoFetch.prepare') }}</template>
            <template v-else>{{ t('videoFetch.transcribe') }}</template>
          </button>
        </template>
      </template>
    </template>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
  </section>
</template>

<style scoped lang="scss">
// Under what opens it, a row of the episode's files or the clip form: lines, not a box
.video-fetch {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
}

.title {
  margin: 0;
  font-size: var(--text-small);
  line-height: 20px;
  font-weight: 600;
}

.note,
.progress,
.problems {
  margin: 0;
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--muted);
}

.progress,
.problems {
  padding: 0;
  list-style: none;
}

.progress {
  color: var(--ink);
}

.problems a {
  overflow-wrap: anywhere;
}

.sources {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin: 0;
  padding: 0;
  border: 0;
}

.label {
  margin-bottom: 2px;
  font-size: var(--text-caption);
  line-height: 16px;
  font-weight: 600;
  color: var(--muted);
}

.source {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  cursor: pointer;

  input {
    margin-top: 3px;
  }
}

.text {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.name {
  font-size: var(--text-small);
  line-height: 20px;
  overflow-wrap: anywhere;
}

.best {
  margin-left: 8px;
  font-size: var(--text-caption);
  font-weight: 600;
  color: var(--accent-text);
}

.line {
  font-size: var(--text-caption);
  line-height: 16px;
  color: var(--muted);
  overflow-wrap: anywhere;
}

.error {
  margin: 0;
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--accent-text);
}
</style>
