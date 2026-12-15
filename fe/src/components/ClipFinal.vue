<script setup lang="ts">
import { computed, nextTick, ref, useId } from 'vue'
import { faFileVideo } from '@fortawesome/free-regular-svg-icons'
import { faArrowDown, faArrowUpRightFromSquare } from '@fortawesome/free-solid-svg-icons'
import { faYoutube } from '@fortawesome/free-brands-svg-icons'
import { FontAwesomeIcon } from '@fortawesome/vue-fontawesome'
import { type ClipEpisode, type ClipFinal, finalLine } from '@/clips'
import { errorMessage } from '@/graphql'
import { downloadUrl } from '@/mediaUploads'
import { useLocale } from '@/useLocale'
import { fileOnYouTube, isOn, privacyName, uploadLine } from '@/youtube'
import { cancelYouTubeUpload, uploadToYouTube } from '@/youtubeUploads'

// One of a clip's finals, which is one of its episode's video files: its format and what's in it, what YouTube has of it
// (the videos MetaOS sent there from it, and an upload that's on or failed), Download, and Send to YouTube, which asks
// for a title, the clip's to begin with, and a description on its line, and sends it as a private video, as Video and
// audio's files are sent (MediaList.vue)
const props = defineProps<{
  final: ClipFinal
  episode: ClipEpisode | null
  // What it's sent to YouTube as unless it's changed
  title: string
}>()
const emit = defineEmits<{ changed: [] }>()
const { t, dateLocale } = useLocale()
const id = useId()

const youtube = computed(() => fileOnYouTube(props.final.id, props.episode?.youtubeVideos ?? [], props.episode?.youtubeUploads ?? []))
const uploading = computed(() => !!youtube.value.upload && isOn(youtube.value.upload))

const busy = ref(false)
const error = ref<string>()
const sending = ref(false)
const title = ref('')
const description = ref('')

function askToSend() {
  error.value = undefined
  title.value = props.title.slice(0, 100)
  description.value = ''
  sending.value = true
  void nextTick(() => document.getElementById(`${id}-title`)?.focus())
}

function dontSend() {
  sending.value = false
  void nextTick(() => document.getElementById(`${id}-send`)?.focus())
}

async function send() {
  if (busy.value || !props.episode) return
  busy.value = true
  error.value = undefined
  try {
    await uploadToYouTube(props.episode.code ?? props.episode.id, props.final.id, {
      title: title.value.trim(), description: description.value.trim() || undefined,
    })
    sending.value = false
    emit('changed')
  } catch (e) {
    error.value = t('youtube.sendFailed', { error: errorMessage(e, t) })
  } finally {
    busy.value = false
  }
}

async function cancelUpload() {
  const upload = youtube.value.upload
  if (busy.value || !upload) return
  busy.value = true
  error.value = undefined
  try {
    await cancelYouTubeUpload(upload.id)
    emit('changed')
  } catch (e) {
    error.value = t('youtube.cancelFailed', { error: errorMessage(e, t) })
  } finally {
    busy.value = false
  }
}

async function download() {
  if (busy.value) return
  busy.value = true
  error.value = undefined
  try {
    // Saved as a file, by its name, as Cloud Storage says (Content-Disposition), so the page stays
    window.location.assign(await downloadUrl(props.final.id))
  } catch (e) {
    error.value = t('media.list.downloadFailed', { error: errorMessage(e, t) })
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <li class="final">
    <span class="icon"><FontAwesomeIcon :icon="faFileVideo"/></span>
    <span class="text">
      <span class="what">{{ finalLine(final, t, dateLocale) }}</span>
      <span class="name">{{ final.name }}</span>
      <span v-for="video in youtube.videos" :key="video.id" class="youtube">
        <FontAwesomeIcon :icon="faYoutube"/>{{ t('youtube.on') }} · {{ privacyName(video.privacy, t) }} ·
        <a :href="video.studioUrl" target="_blank" rel="noopener">{{ t('youtube.studio') }}<FontAwesomeIcon class="external" :icon="faArrowUpRightFromSquare"/></a>
      </span>
      <span v-if="youtube.upload" class="youtube" :class="{ failed: youtube.upload.status === 'FAILED' }" role="status">
        <FontAwesomeIcon :icon="faYoutube"/>{{ uploadLine(youtube.upload, t) }}
        <button v-if="uploading" type="button" class="text-button" :disabled="busy" @click="cancelUpload">{{ t('youtube.cancel') }}</button>
      </span>
      <span v-if="error" class="error" role="alert">{{ error }}</span>
    </span>
    <span class="actions">
      <button type="button" class="button small" :aria-disabled="busy || undefined" @click="download">
        <FontAwesomeIcon :icon="faArrowDown"/>{{ t('media.list.download') }}
      </button>
      <button v-if="episode && !uploading" :id="`${id}-send`" type="button" class="button small" :aria-expanded="sending"
              @click="sending ? dontSend() : askToSend()">
        <FontAwesomeIcon :icon="faYoutube"/>{{ youtube.videos.length ? t('youtube.sendAgain') : t('youtube.send') }}
      </button>
    </span>
    <form v-if="sending" class="send" :aria-label="t('youtube.form', { name: final.name })" @submit.prevent="send" @keydown.esc="dontSend">
      <label :for="`${id}-title`">{{ t('youtube.title') }}</label>
      <input :id="`${id}-title`" v-model="title" class="input" type="text" maxlength="100" lang="sl" :aria-describedby="`${id}-title-hint`">
      <p :id="`${id}-title-hint`" class="hint">{{ t('clips.final.titleHint') }}</p>
      <label :for="`${id}-description`">{{ t('youtube.description') }}</label>
      <textarea :id="`${id}-description`" v-model="description" class="input" rows="4" lang="sl" :aria-describedby="`${id}-description-hint`"/>
      <p :id="`${id}-description-hint`" class="hint">{{ t('youtube.descriptionHint') }}</p>
      <p class="hint">{{ t('youtube.privateNote') }}</p>
      <span class="buttons">
        <button type="submit" class="button primary small" :aria-disabled="busy || undefined">{{ busy ? t('youtube.sending') : t('youtube.start') }}</button>
        <button type="button" class="button small" :disabled="busy" @click="dontSend">{{ t('common.cancel') }}</button>
      </span>
    </form>
  </li>
</template>

<style scoped lang="scss">
// A line in the clip's box of finals, as Video and audio's files are
.final {
  display: grid;
  grid-template-columns: 36px minmax(0, 1fr) auto;
  align-items: start;
  gap: 12px;
  padding: 12px;

  & + & {
    border-top: 1px solid var(--rule);
  }
}

.icon {
  display: grid;
  place-items: center;
  width: 36px;
  height: 36px;
  color: var(--secondary);
  background: var(--hover);
  border-radius: var(--radius);

  svg {
    width: 16px;
    height: 16px;
  }
}

.text {
  display: grid;
  gap: 2px;
  min-width: 0;
  font-size: var(--text-caption);
  line-height: 18px;
}

.what {
  font-size: var(--text-small);
  line-height: 20px;
  font-weight: 500;
  font-variant-numeric: tabular-nums;
}

.name {
  font-family: var(--font-mono);
  color: var(--muted);
  overflow-wrap: anywhere;
}

.error {
  color: var(--accent-text);
}

// What YouTube has of the file: a line each
.youtube {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 6px;
  color: var(--secondary);

  &.failed {
    color: var(--accent-text);
  }

  a {
    display: inline-flex;
    align-items: center;
    gap: 4px;
  }

  .external {
    width: 10px;
    height: 10px;
  }
}

.actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: flex-end;
  gap: 6px;
}

// What it's sent to YouTube as, asked on its line, under it
.send {
  grid-column: 2 / -1;
  display: grid;
  gap: 4px;
  max-width: 560px;
  padding-top: 4px;
  font-size: var(--text-caption);
  line-height: 18px;

  label {
    margin-top: 6px;
    font-weight: 600;
  }

  textarea {
    height: auto;
    padding-block: 6px;
    line-height: 20px;
    resize: vertical;
  }

  .hint {
    color: var(--muted);
  }

  .buttons {
    display: flex;
    gap: 6px;
    margin-top: 8px;
  }
}

@media (max-width: 640px) {
  .final {
    grid-template-columns: 36px minmax(0, 1fr);
  }

  .actions {
    grid-column: 2;
    justify-content: flex-start;
  }
}
</style>
