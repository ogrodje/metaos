<script setup lang="ts">
import { computed, onMounted, ref, watch, shallowReactive } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { faArrowUpFromBracket, faChevronRight, faLock } from '@fortawesome/free-solid-svg-icons'
import { FontAwesomeIcon } from '@fortawesome/vue-fontawesome'
import DistributionList from '@/components/DistributionList.vue'
import DocLinks from '@/components/DocLinks.vue'
import DropboxFolderList from '@/components/DropboxFolderList.vue'
import EpisodeClips from '@/components/EpisodeClips.vue'
import EpisodePictures from '@/components/EpisodePictures.vue'
import EpisodeTranscript from '@/components/EpisodeTranscript.vue'
import Fact from '@/components/Fact.vue'
import KoofrFolderList from '@/components/KoofrFolderList.vue'
import MediaList from '@/components/MediaList.vue'
import MediaUpload from '@/components/MediaUpload.vue'
import { distributionLine } from '@/distribution'
import { type DropboxPicture, type EpisodeDetails, isRecorded, type KoofrPhoto, type LinePart, pictureParts } from '@/episodes'
import { useFlag } from '@/flagState'
import { type MediaKind, mediaParts } from '@/media'
import { transcriptsLine } from '@/transcriptions'
import { useLocale } from '@/useLocale'

// What the episode is made of, at the end of its page and the team's only: its transcript, its pictures, and its video
// and audio, each folded to a line that says what there is and what's missing, until it's wanted. Each once there's
// something to it: the pictures once it's recorded or has some, or titles to test; the video and audio once it's
// recorded; the transcript once there's a file to transcribe; its clips, while the flag clipper is on, once it has a
// full video and a transcript (or finals of clips); where it went out (its links and the posts that promote
// it) once it's out, in early access or released; none of it, e.g. for an idea, until then. While it's in
// the works, what's missing is the work left, so a part that misses something is open. A part loads what it shows once
// it's opened, e.g. the transcript's text, but the clips, whose line says how many there are; a link to one
// (#transcript, #pictures, #media, #clips, #distribution) opens it. Last, its files: its
// docs and its Koofr and Dropbox folders, not folded, as their links are what they're for.
const props = defineProps<{
  episode: EpisodeDetails
  artwork: DropboxPicture[]
  photos: KoofrPhoto[]
}>()

const emit = defineEmits<{
  // Something was uploaded or removed
  changed: []
}>()

const { t, dateLocale, path } = useLocale()

type Part = 'transcript' | 'pictures' | 'media' | 'clips' | 'distribution'

// Those opened so far, which stay as they are while they're closed again
const opened = ref<Partial<Record<Part, boolean>>>({})
// The parts' elements, as they are: shallowly, as a deep ref would unwrap the elements' types into plain objects
const parts = shallowReactive<Partial<Record<Part, HTMLDetailsElement>>>({})

function toggled(part: Part) {
  if (parts[part]?.open) opened.value = { ...opened.value, [part]: true }
}

// Opening it opens what it shows, as toggled says
function openLinked(hash: string) {
  const part = parts[hash.slice(1) as Part]
  if (part) part.open = true
}

const recorded = computed(() => isRecorded(props.episode.status))
const released = computed(() => props.episode.status === 'PUBLISHED')
const out = computed(() => released.value || props.episode.status === 'EARLY_ACCESS')
const transcribed = computed(() => props.episode.transcripts.length > 0)

// Its clips, while they're tried out (flags.ts): their line, once EpisodeClips has loaded them
const clipper = useFlag('clipper')
const clipsLine = ref<string>()

const lines = computed<Record<Part, LinePart[]>>(() => ({
  transcript: [{ text: transcriptsLine(props.episode.transcripts, t, dateLocale.value) }],
  pictures: pictureParts(props.episode, props.artwork.length, props.photos.length, t),
  media: mediaParts(props.episode.media, recorded.value, t),
  clips: [{ text: clipsLine.value ?? t('common.loading') }],
  distribution: [{ text: distributionLine(props.episode.distributions, t) }],
}))

const shown = computed<Record<Part | 'files', boolean>>(() => {
  const { episode } = props
  return {
    files: episode.documents.length > 0 || episode.koofrFolders.length > 0 || episode.dropboxFolders.length > 0,
    transcript: transcribed.value || episode.media.length > 0,
    pictures: recorded.value || lines.value.pictures.length > 0,
    media: recorded.value || episode.media.length > 0,
    clips: clipper.value && ((transcribed.value && episode.media.some((file) => file.kind === 'FULL_VIDEO'))
      || episode.media.some((file) => file.kind === 'CLIP')),
    distribution: out.value || episode.distributions.length > 0,
  }
})

const route = useRoute()
onMounted(() => {
  if (!released.value) {
    for (const part of ['pictures', 'media'] as const) {
      if (lines.value[part].some((line) => line.missing) && parts[part]) parts[part].open = true
    }
  }
  openLinked(route.hash)
})
watch(() => route.hash, openLinked)
// The clips come once the flag is known to be on, which may be after the page is: a link to them opens them then
watch(() => parts.clips, (clips) => {
  if (clips && route.hash === '#clips') clips.open = true
})

const mediaUpload = ref<InstanceType<typeof MediaUpload>>()

function upload(kind?: MediaKind) {
  mediaUpload.value?.open(kind)
}
</script>

<template>
  <!-- Released, the page is anyone's but for this part; in the works, all of it is the team's -->
  <section v-if="Object.values(shown).some(Boolean)" class="behind" aria-labelledby="behind">
    <div class="heading" :class="{ released }">
      <h2 id="behind">{{ t('episode.behind.title') }}</h2>
      <FontAwesomeIcon v-if="released" class="lock" :icon="faLock"/>
    </div>
    <p v-if="released" class="note intro">{{ t('episode.behind.teamOnly') }}</p>

    <details v-if="shown.transcript" id="transcript" :ref="(el) => { parts.transcript = el as HTMLDetailsElement }"
             @toggle="toggled('transcript')">
      <summary>
        <span class="part">{{ t('episode.behind.transcript') }}</span>
        <span class="line">{{ lines.transcript[0]!.text }}</span>
        <FontAwesomeIcon class="chevron" :icon="faChevronRight"/>
      </summary>
      <div class="inside">
        <EpisodeTranscript v-if="transcribed && opened.transcript" :transcripts="episode.transcripts" :media="episode.media"
                           :youtube-url="episode.youtubeUrl"/>
        <i18n-t v-else-if="!transcribed" keypath="episode.behind.notTranscribed" tag="p" class="note" scope="global">
          <template #link><RouterLink :to="path('/transcriptions')">{{ t('episode.behind.transcribeIt') }}</RouterLink></template>
        </i18n-t>
      </div>
    </details>

    <details v-if="shown.pictures" id="pictures" :ref="(el) => { parts.pictures = el as HTMLDetailsElement }"
             @toggle="toggled('pictures')">
      <summary>
        <span class="part">{{ t('episode.behind.pictures') }}</span>
        <span class="line">
          <template v-for="(part, i) in lines.pictures" :key="part.text"><template v-if="i"> · </template><span
            :class="{ missing: part.missing }">{{ part.text }}</span></template>
        </span>
        <FontAwesomeIcon class="chevron" :icon="faChevronRight"/>
      </summary>
      <div class="inside">
        <EpisodePictures v-if="opened.pictures" :episode="episode" :artwork="artwork" :photos="photos" @changed="emit('changed')"/>
      </div>
    </details>

    <details v-if="shown.media" id="media" :ref="(el) => { parts.media = el as HTMLDetailsElement }" @toggle="toggled('media')">
      <summary>
        <span class="part">{{ t('episode.behind.media') }}</span>
        <span class="line">
          <template v-if="!lines.media.length">{{ t('episode.behind.noneYet') }}</template>
          <template v-for="(part, i) in lines.media" :key="part.text"><template v-if="i"> · </template><span
            :class="{ missing: part.missing }">{{ part.text }}</span></template>
        </span>
        <FontAwesomeIcon class="chevron" :icon="faChevronRight"/>
      </summary>
      <div class="inside">
        <MediaList :media="episode.media" :episode="episode.id" :videos="episode.youtubeVideos" :uploads="episode.youtubeUploads"
                   @upload="upload" @changed="emit('changed')"/>
        <button type="button" class="button" aria-haspopup="dialog" @click="upload()">
          <FontAwesomeIcon :icon="faArrowUpFromBracket"/>{{ t('media.upload.open') }}
        </button>
      </div>
    </details>

    <details v-if="shown.clips" id="clips" :ref="(el) => { parts.clips = el as HTMLDetailsElement }" @toggle="toggled('clips')">
      <summary>
        <span class="part">{{ t('clips.episode.title') }}</span>
        <span class="line">{{ lines.clips[0]!.text }}</span>
        <FontAwesomeIcon class="chevron" :icon="faChevronRight"/>
      </summary>
      <div class="inside">
        <EpisodeClips :episode="episode" @line="clipsLine = $event"/>
      </div>
    </details>

    <details v-if="shown.distribution" id="distribution" :ref="(el) => { parts.distribution = el as HTMLDetailsElement }"
             @toggle="toggled('distribution')">
      <summary>
        <span class="part">{{ t('episode.behind.distribution') }}</span>
        <span class="line">{{ lines.distribution[0]!.text }}</span>
        <FontAwesomeIcon class="chevron" :icon="faChevronRight"/>
      </summary>
      <div class="inside">
        <DistributionList v-if="opened.distribution" :episode-id="episode.id" :aired-date="episode.airedDate"
                          :distributions="episode.distributions"
                          @changed="emit('changed')"/>
      </div>
    </details>

    <!-- Links, which are what it's for, so in view rather than folded -->
    <div v-if="shown.files" id="files" class="files">
      <h3 class="part">{{ t('files.title') }}</h3>
      <dl>
        <Fact v-if="episode.documents.length" :label="t('files.docs')"><span class="icons"><DocLinks :documents="episode.documents"/></span></Fact>
        <Fact v-if="episode.koofrFolders.length" label="Koofr"><KoofrFolderList :folders="episode.koofrFolders"/></Fact>
        <Fact v-if="episode.dropboxFolders.length" label="Dropbox"><DropboxFolderList :folders="episode.dropboxFolders"/></Fact>
      </dl>
    </div>

    <MediaUpload ref="mediaUpload" :episode="episode" @changed="emit('changed')"/>
  </section>
</template>

<style scoped lang="scss">
@use '../assets/heading';

.heading {
  align-items: center;

  // With the note under it
  &.released {
    padding-bottom: 4px;
  }
}

.lock {
  width: 12px;
  height: 12px;
  color: var(--muted);
}

.intro {
  margin-bottom: 12px;
}

// The parts between Hairlines, the last one's under it too
details, .files {
  border-top: 1px solid var(--hairline);
}

.files, details:last-of-type:not(:has(~ .files)) {
  border-bottom: 1px solid var(--hairline);
}

// Files, in the folded parts' columns, with what's in them in view
.files {
  display: grid;
  grid-template-columns: 136px minmax(0, 1fr) 16px;
  align-items: baseline;
  column-gap: 16px;
  padding: 14px 0;

  h3 {
    font-size: var(--text-body);
    line-height: 22px;
  }

  dl {
    display: grid;
    gap: 8px;
    font-size: var(--text-small);
    line-height: 20px;
  }
}

// The doc icons' glyphs, not their hit areas, line up with the text
.icons {
  display: flex;
  flex-wrap: wrap;
  margin: calc((20px - var(--icon-link)) / 2) 0 calc((20px - var(--icon-link)) / 2) var(--icon-link-inset);
}

// A part, what it has in a line, and which way it opens
summary {
  display: grid;
  grid-template-columns: 136px minmax(0, 1fr) 16px;
  align-items: baseline;
  column-gap: 16px;
  padding: 14px 0;
  list-style: none;
  cursor: pointer;

  &::-webkit-details-marker {
    display: none;
  }

  &:hover .part {
    text-decoration: underline;
    text-decoration-color: var(--faint);
    text-underline-offset: 3px;
  }

  &:focus-visible {
    outline-offset: -2px;
    border-radius: var(--radius-sm);
  }
}

.part {
  font-weight: 600;
}

.line {
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--muted);
}

// What it's missing, once it's recorded
.missing {
  color: var(--accent-text);
}

.chevron {
  align-self: center;
  width: 12px;
  height: 12px;
  color: var(--muted);
  transition: transform 0.15s ease-out;

  [open] > summary & {
    transform: rotate(90deg);
  }

  @media (prefers-reduced-motion: reduce) {
    transition: none;
  }
}

.inside {
  display: grid;
  gap: 16px;
  padding: 4px 0 28px;

  > .button {
    justify-self: start;
  }

  .note a {
    font-weight: 500;
    color: var(--accent-text);
  }
}

@media (max-width: 640px) {
  summary {
    grid-template-columns: minmax(0, 1fr) 16px;

    .line {
      grid-row: 2;
    }
  }

  .files {
    grid-template-columns: minmax(0, 1fr);
    row-gap: 8px;
  }
}
</style>
