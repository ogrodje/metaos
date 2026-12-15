<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { useClips, useClipSuggestionRuns } from '@/clipRequests'
import { episodeClipsLine, split, splitSuggested } from '@/clips'
import ClipForm from '@/components/ClipForm.vue'
import ClipRow from '@/components/ClipRow.vue'
import ClipSuggestForm from '@/components/ClipSuggestForm.vue'
import ClipSuggestionRuns from '@/components/ClipSuggestionRuns.vue'
import LoadError from '@/components/LoadError.vue'
import LoadingRows from '@/components/LoadingRows.vue'
import VideoFetch from '@/components/VideoFetch.vue'
import { useLocale } from '@/useLocale'

// An episode's clips, in its Behind the episode (#clips), while the flag clipper is on: those being rendered first, then
// the rest, the latest first, as the Clips page lists them, and Make a clip of this episode, which opens the form under
// it. They load as the part does, folded too, as its line says how many there are and how many are on YouTube. Find
// moments in this episode asks an agent for moments to clip, whose run shows while it's on, and whose suggestions come
// first, each to accept or dismiss.
const props = defineProps<{ episode: { id: string, code: string | null } }>()
const emit = defineEmits<{
  // What the part's line says, once they've loaded
  line: [line: string | undefined]
}>()
const { t } = useLocale()

const { clips, error, load } = useClips(() => ({ episode: props.episode.id }))
const { runs, load: loadRuns } = useClipSuggestionRuns(() => ({ episode: props.episode.id }))
const sorted = computed(() => splitSuggested(clips.value ?? []))
const parts = computed(() => split(sorted.value.rest))

watch(() => (clips.value ? episodeClipsLine(clips.value, t) : undefined), (line) => emit('line', line), { immediate: true })

const making = ref(false)
const suggesting = ref(false)
const toggleButton = ref<HTMLButtonElement>()
const suggestButton = ref<HTMLButtonElement>()

function made() {
  making.value = false
  reload()
  void nextTick(() => toggleButton.value?.focus())
}

function started() {
  suggesting.value = false
  void loadRuns()
  void nextTick(() => suggestButton.value?.focus())
}

function toggleMaking() {
  making.value = !making.value
  if (making.value) suggesting.value = false
}

function toggleSuggesting() {
  suggesting.value = !suggesting.value
  if (suggesting.value) making.value = false
}

const reload = () => void load(true).catch((e) => console.error('The clips did not load again', e))
</script>

<template>
  <div class="episode-clips">
    <LoadError v-if="error" :what="t('clips.what')" :error="error" @retry="load()"/>
    <LoadingRows v-else-if="!clips" :rows="2" :label="t('clips.loading')"/>
    <p v-else-if="!clips.length" class="note">{{ t('clips.episode.noneNote') }}</p>
    <template v-else>
      <!-- An agent's suggestions first, as they wait for a person -->
      <template v-if="sorted.suggested.length">
        <p class="note">{{ t('clips.suggested.note') }}</p>
        <ul class="list" :aria-label="t('clips.suggested.heading')">
          <ClipRow v-for="clip in sorted.suggested" :key="clip.id" :clip="clip" compact @changed="reload"/>
        </ul>
      </template>
      <ul v-if="sorted.rest.length" class="list">
        <ClipRow v-for="clip in [...parts.on, ...parts.rest]" :key="clip.id" :clip="clip" compact @changed="reload"/>
      </ul>
    </template>
    <ClipSuggestionRuns v-if="runs" :runs="runs" compact @changed="loadRuns"/>

    <!-- Without its video or a transcript of it, Fetch the video and transcribe it; nothing once it has both -->
    <VideoFetch v-if="!making && !suggesting" :episode="episode.code ?? episode.id" mode="clips" hide-when-ready/>
    <div class="buttons">
      <button ref="toggleButton" type="button" class="button" :aria-expanded="making" :aria-controls="`clip-form-${episode.id}`"
              @click="toggleMaking">
        {{ making ? t('common.cancel') : t('clips.episode.make') }}
      </button>
      <button ref="suggestButton" type="button" class="button" :aria-expanded="suggesting" :aria-controls="`clip-suggest-${episode.id}`"
              @click="toggleSuggesting">
        {{ suggesting ? t('common.cancel') : t('clips.suggest.episodeFind') }}
      </button>
    </div>
    <ClipForm v-if="making" :id="`clip-form-${episode.id}`" :episode-ref="episode.code ?? episode.id" @created="made"/>
    <ClipSuggestForm v-if="suggesting" :id="`clip-suggest-${episode.id}`" :episode-ref="episode.code ?? episode.id" @started="started"/>
  </div>
</template>

<style scoped lang="scss">
.episode-clips {
  display: grid;
  gap: 16px;

  > .buttons {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
  }
}

.list {
  margin: 0;
  padding: 0;
  list-style: none;
}

.note {
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--muted);
}
</style>
