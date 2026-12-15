<script setup lang="ts">
import { computed, nextTick, onMounted, ref, useId } from 'vue'
import { suggestClips } from '@/clipRequests'
import {
  CLIP_EPISODE, type ClipEpisodeFiles, type ClipSuggestionRun, DEFAULT_MOMENTS, MAX_MOMENTS, videoFiles,
} from '@/clips'
import { errorMessage, graphql } from '@/graphql'
import { kindLabel } from '@/media'
import { useLocale } from '@/useLocale'

// Find moments, as suggestClips does, as suggest_clips does over MCP: an episode by its code (or the episode given, on
// its page), its video, the full video unless another is chosen, how many moments, and what to look for. An agent reads
// its transcript and suggests clips, which the list then shows, each to accept or dismiss. An episode without a video
// with a transcript can be asked too: MetaOS gets them first.
const props = defineProps<{
  // The episode's code or ID, on its page: found at once, with no field for it
  episodeRef?: string
}>()
const emit = defineEmits<{ started: [run: ClipSuggestionRun] }>()
const { t } = useLocale()
const id = useId()

const typed = ref('')
const field = ref<HTMLInputElement>()
const notesField = ref<HTMLTextAreaElement>()
const episode = ref<ClipEpisodeFiles | null>()
const finding = ref(false)
const media = ref('')
const count = ref(DEFAULT_MOMENTS)
const notes = ref('')
const busy = ref(false)
const error = ref<string>()

const videos = computed(() => videoFiles(episode.value?.media ?? []))
// Whether the video chosen has a transcript; without one, or without a video, MetaOS gets them first
const prepares = computed(() => !!episode.value
  && (!media.value || !episode.value.transcripts.some((transcript) => transcript.mediaId === media.value)))
const counts = Array.from({ length: MAX_MOMENTS }, (_, i) => i + 1)

async function find(ref = typed.value.trim()) {
  if (!ref || finding.value) return
  finding.value = true
  error.value = undefined
  try {
    const data = await graphql<{ episode: ClipEpisodeFiles | null }>(CLIP_EPISODE, { ref })
    episode.value = data.episode
    media.value = data.episode ? videoFiles(data.episode.media)[0]?.id ?? '' : ''
    if (!data.episode) error.value = t('clips.form.noEpisode', { code: ref })
    else void nextTick(() => notesField.value?.focus())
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

async function start() {
  if (busy.value || !episode.value) return
  busy.value = true
  error.value = undefined
  try {
    const run = await suggestClips(episode.value.code ?? episode.value.id, media.value || null, count.value, notes.value.trim() || null)
    emit('started', run)
    notes.value = ''
  } catch (e) {
    error.value = errorMessage(e, t)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section class="suggest-form" :aria-label="t('clips.suggest.find')">
    <form @submit.prevent="episode ? start() : find()">
      <div class="fields">
        <label v-if="!episodeRef" class="field episode">
          <span class="label">{{ t('clips.form.episode') }}</span>
          <input ref="field" v-model="typed" class="input" type="text" :placeholder="t('transcriptions.form.episodePlaceholder')"
                 autocomplete="off" spellcheck="false" @change="find()" @input="episode = undefined">
        </label>

        <template v-if="episode">
          <label v-if="videos.length" class="field">
            <span class="label">{{ t('clips.form.video') }}</span>
            <select v-model="media" class="input">
              <option v-for="file in videos" :key="file.id" :value="file.id">{{ kindLabel(file.kind, t) }} · {{ file.name }}</option>
            </select>
          </label>
          <label class="field">
            <span class="label">{{ t('clips.suggest.count') }}</span>
            <select v-model.number="count" class="input count">
              <option v-for="n in counts" :key="n" :value="n">{{ n }}</option>
            </select>
          </label>
        </template>

        <button v-if="!episode && !episodeRef" type="submit" class="button" :aria-disabled="finding || !typed.trim() || undefined">
          {{ finding ? t('transcriptions.form.finding') : t('clips.form.find') }}
        </button>
      </div>

      <template v-if="episode">
        <label class="field notes">
          <span class="label">{{ t('clips.suggest.notes') }}</span>
          <textarea ref="notesField" v-model="notes" class="input" rows="2" lang="sl" maxlength="2000"
                    :placeholder="t('clips.suggest.notesPlaceholder')" :aria-describedby="`${id}-hint`"/>
        </label>

        <div class="buttons">
          <button type="submit" class="button primary" :aria-disabled="busy || undefined">
            {{ busy ? t('clips.suggest.starting') : t('clips.suggest.find') }}
          </button>
          <p :id="`${id}-hint`" class="hint">
            <span v-if="!episodeRef" lang="sl">{{ episode.code ?? '' }} {{ episode.title }}. </span>
            {{ prepares ? t('clips.suggest.prepares') : t('clips.suggest.hint') }}
          </p>
        </div>
      </template>
    </form>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-else-if="finding && episodeRef" class="hint" role="status">{{ t('transcriptions.form.finding') }}</p>
  </section>
</template>

<style scoped lang="scss">
// Under what opens it, as the form to make a clip is: rows of fields, not a box
.suggest-form {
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

  &.notes {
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

  &.count {
    width: 80px;
  }
}

textarea {
  resize: vertical;
}

.buttons {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 16px;
}

.hint {
  margin: 0;
  max-width: 680px;
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--muted);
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
