<script setup lang="ts">
import { computed, nextTick, onMounted, ref, useId } from 'vue'
import { createClip } from '@/clipRequests'
import {
  CLIP_EPISODE, CLIP_FORMATS, CLIP_STYLES, type Clip, type ClipEpisodeFiles, type ClipFormat, type ClipStyle, formatName,
  formatTime, parseRange, piecesLength, stickerOf, styleName, videoFiles,
} from '@/clips'
import { errorMessage, graphql } from '@/graphql'
import VideoFetch from '@/components/VideoFetch.vue'
import { kindLabel } from '@/media'
import { useLocale } from '@/useLocale'

// Making a clip, as createClip does, as create_clip does over MCP: an episode by its code, which finds its videos (or
// the episode given, on its page); the video, its full video unless another is chosen; the range, as typed, e.g.
// 12:30-13:05, or pieces apart by commas; the style; the formats, vertical to begin with; its headline, and BOLD's
// sticker. MetaOS renders a preview of each format at once; the finals once they've been looked at.
const props = defineProps<{
  // The episode's code or ID, on its page: found at once, with no field for it
  episodeRef?: string
}>()
const emit = defineEmits<{ created: [clip: Clip] }>()
const { t } = useLocale()
const id = useId()

const typed = ref('')
const field = ref<HTMLInputElement>()
const rangeField = ref<HTMLInputElement>()
const episode = ref<ClipEpisodeFiles | null>()
const finding = ref(false)
const media = ref('')
const range = ref('')
const style = ref<ClipStyle>('CHILL')
const formats = ref<ClipFormat[]>(['VERTICAL'])
const headline = ref('')
const stickerText = ref('')
const stickerWord = ref('')
const busy = ref(false)
const error = ref<string>()

const videos = computed(() => videoFiles(episode.value?.media ?? []))
const video = computed(() => videos.value.find((file) => file.id === media.value))
const transcribed = computed(() => (episode.value?.transcripts.length ?? 0) > 0)
const ready = computed(() => !!episode.value && videos.value.length > 0 && transcribed.value)

// What the range typed comes to, as it's typed: its length, or what's wrong with it once there's something
const parsed = computed(() => (range.value.trim() ? parseRange(range.value, t, video.value?.info.duration) : null))

async function find(ref = typed.value.trim()) {
  if (!ref || finding.value) return
  finding.value = true
  error.value = undefined
  try {
    const data = await graphql<{ episode: ClipEpisodeFiles | null }>(CLIP_EPISODE, { ref })
    episode.value = data.episode
    media.value = data.episode ? videoFiles(data.episode.media)[0]?.id ?? '' : ''
    const name = data.episode?.code ?? data.episode?.title
    if (!data.episode) error.value = t('clips.form.noEpisode', { code: ref })
    else if (!videoFiles(data.episode.media).length) error.value = t('clips.form.noVideo', { episode: name })
    else if (!data.episode.transcripts.length) error.value = t('clips.form.noTranscript', { episode: name })
    else void nextTick(() => rangeField.value?.focus())
  } catch (e) {
    error.value = errorMessage(e, t)
  } finally {
    finding.value = false
  }
}

onMounted(() => {
  if (props.episodeRef) void find(props.episodeRef)
  else field.value?.focus()
})

async function make() {
  if (busy.value || !episode.value || !ready.value) return
  const pieces = parseRange(range.value, t, video.value?.info.duration)
  if (pieces.error != null) {
    error.value = pieces.error
    rangeField.value?.focus()
    return
  }
  if (!formats.value.length) return void (error.value = t('clips.form.noFormat'))
  busy.value = true
  error.value = undefined
  try {
    const clip = await createClip(episode.value.code ?? episode.value.id, media.value || null, {
      pieces: pieces.pieces,
      style: style.value,
      // In the order MetaOS lists them, whichever was ticked first
      formats: CLIP_FORMATS.filter((format) => formats.value.includes(format)),
      headline: headline.value.trim() || null,
      sticker: style.value === 'BOLD' ? stickerOf(stickerText.value, stickerWord.value) : null,
      focus: null,
      who: [],
      fixes: [],
      endCard: true,
    })
    emit('created', clip)
    range.value = ''
    headline.value = ''
    stickerText.value = ''
    stickerWord.value = ''
  } catch (e) {
    error.value = errorMessage(e, t)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section class="clip-form" :aria-label="t('clips.make')">
    <form @submit.prevent="episode ? make() : find()">
      <div class="fields">
        <label v-if="!episodeRef" class="field episode">
          <span class="label">{{ t('clips.form.episode') }}</span>
          <input ref="field" v-model="typed" class="input" type="text" :placeholder="t('transcriptions.form.episodePlaceholder')"
                 autocomplete="off" spellcheck="false" @change="find()" @input="episode = undefined">
        </label>

        <template v-if="ready">
          <label class="field">
            <span class="label">{{ t('clips.form.video') }}</span>
            <select v-model="media" class="input">
              <option v-for="file in videos" :key="file.id" :value="file.id">{{ kindLabel(file.kind, t) }} · {{ file.name }}</option>
            </select>
          </label>
          <label class="field range">
            <span class="label">{{ t('clips.form.range') }}</span>
            <input ref="rangeField" v-model="range" class="input" type="text" :placeholder="t('clips.form.rangePlaceholder')"
                   autocomplete="off" spellcheck="false" :aria-describedby="`${id}-range`"
                   :aria-invalid="parsed?.error != null || undefined">
          </label>
          <label class="field">
            <span class="label">{{ t('clips.form.style') }}</span>
            <select v-model="style" class="input">
              <option v-for="each in CLIP_STYLES" :key="each" :value="each">{{ styleName(each, t) }}</option>
            </select>
          </label>
        </template>

        <button v-if="!episode && !episodeRef" type="submit" class="button" :aria-disabled="finding || !typed.trim() || undefined">
          {{ finding ? t('transcriptions.form.finding') : t('clips.form.find') }}
        </button>
      </div>

      <p v-if="ready" :id="`${id}-range`" class="hint" :class="{ problem: parsed?.error != null }">
        <template v-if="parsed?.error != null">{{ parsed.error }}</template>
        <template v-else-if="parsed">{{ t('clips.form.length', { length: formatTime(piecesLength(parsed.pieces)) }) }}</template>
        <template v-else>{{ t('clips.form.rangeHint') }}</template>
      </p>

      <template v-if="ready">
        <div class="fields">
          <label class="field wide">
            <span class="label">{{ t('clips.form.headline') }}</span>
            <input v-model="headline" class="input" type="text" lang="sl" autocomplete="off" :placeholder="t('clips.form.headlinePlaceholder')">
          </label>
          <template v-if="style === 'BOLD'">
            <label class="field">
              <span class="label">{{ t('clips.form.sticker') }}</span>
              <input v-model="stickerText" class="input" type="text" lang="sl" autocomplete="off" :placeholder="t('clips.form.stickerPlaceholder')">
            </label>
            <label class="field">
              <span class="label">{{ t('clips.form.stickerWord') }}</span>
              <input v-model="stickerWord" class="input" type="text" lang="sl" autocomplete="off" spellcheck="false"
                     :placeholder="t('clips.form.stickerWordPlaceholder')">
            </label>
          </template>
        </div>

        <fieldset class="formats">
          <legend class="label">{{ t('clips.form.formats') }}</legend>
          <label v-for="format in CLIP_FORMATS" :key="format" class="check">
            <input v-model="formats" type="checkbox" :value="format"> {{ formatName(format, t) }}
          </label>
        </fieldset>

        <div class="buttons">
          <button type="submit" class="button primary" :aria-disabled="busy || undefined">
            {{ busy ? t('clips.form.making') : t('clips.form.make') }}
          </button>
          <p class="hint">
            <span v-if="!episodeRef && episode" lang="sl">{{ episode.code ?? '' }} {{ episode.title }}. </span>{{ t('clips.form.hint') }}
          </p>
        </div>
      </template>
    </form>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <!-- Without its video or a transcript of it, MetaOS fetches the one and transcribes it, then finds it again -->
    <VideoFetch v-if="episode && !ready" :episode="episode.code ?? episode.id" mode="clips" @done="find(episode.code ?? episode.id)"/>
    <p v-else-if="finding && episodeRef" class="hint" role="status">{{ t('transcriptions.form.finding') }}</p>
  </section>
</template>

<style scoped lang="scss">
// Under what opens it, the page's heading or the episode's clips: rows of fields, not a box
.clip-form {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

form {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.fields {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  gap: 12px;
}

.field {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;

  &.episode {
    width: 160px;
  }

  &.range {
    width: 240px;
  }

  &.wide {
    flex: 1 1 320px;
    max-width: 560px;
  }
}

.label {
  font-size: var(--text-caption);
  line-height: 16px;
  font-weight: 600;
  color: var(--muted);
}

select {
  max-width: 320px;
}

.formats {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 16px;
  padding: 0;
  border: 0;

  legend {
    float: left;
    margin-right: 4px;
  }
}

.check {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: var(--text-small);
  line-height: 20px;
}

.buttons {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 16px;
}

.hint {
  margin: 0;
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--muted);

  &.problem {
    color: var(--accent-text);
  }
}

.error {
  margin: 0;
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--accent-text);
}

.button[aria-disabled='true'] {
  cursor: progress;
}
</style>
