<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { faWandMagicSparkles } from '@fortawesome/free-solid-svg-icons'
import { FontAwesomeIcon } from '@fortawesome/vue-fontawesome'
import { type ArtworkKind, slotLabel, slotName } from '@/artwork'
import {
  ARTWORK_GENERATIONS, type ArtworkDraft, type ArtworkGeneration, askedLine, byVariant, CANCEL_ARTWORK, draftableKinds,
  dollars, GENERATE_ARTWORK, isOn, MAX_VARIANTS, statusLine, usableAs, USE_ARTWORK_DRAFT,
} from '@/artworkDrafts'
import { keepUnchanged, useLiveRefresh } from '@/changes'
import LoadError from '@/components/LoadError.vue'
import LoadingRows from '@/components/LoadingRows.vue'
import type { EpisodeDetails } from '@/episodes'
import { errorMessage, graphql } from '@/graphql'
import { useLocale } from '@/useLocale'

// The Drafts tab of an episode's pictures, the team's: drafts of its pictures by an image model (Artwork.kt), by
// generation, the latest first, each by variant, whose pictures go together; Draft pictures asks for more (what, how
// many variants, a note for the model); a draft is used as the episode's picture of its kind, or another of its size,
// asked on its place when that replaces one. Loaded once shown, and again as they change (live updates).
const props = defineProps<{
  episode: EpisodeDetails
}>()

const emit = defineEmits<{
  // A draft was set as one of the episode's pictures
  changed: []
}>()

const { t, dateLocale } = useLocale()

const generations = ref<ArtworkGeneration[]>()
const error = ref<string>()

// A draft's links, as first loaded: they're signed anew each time, which would load each picture again at every change
const links = new Map<string, { url: string, previewUrl: string, at: number }>()
const LINKS_FOR = 5 * 60 * 60 * 1000

function keptLinks(found: ArtworkGeneration[]): ArtworkGeneration[] {
  const now = Date.now()
  return found.map((generation) => ({
    ...generation,
    drafts: generation.drafts.map((draft) => {
      const kept = links.get(draft.id)
      if (kept && now - kept.at < LINKS_FOR) return { ...draft, url: kept.url, previewUrl: kept.previewUrl }
      links.set(draft.id, { url: draft.url, previewUrl: draft.previewUrl, at: now })
      return draft
    }),
  }))
}

async function load() {
  try {
    const { episode } = await graphql<{ episode: { artworkGenerations: ArtworkGeneration[] } | null }>(ARTWORK_GENERATIONS, { ref: props.episode.id })
    generations.value = keepUnchanged(generations.value, keptLinks(episode?.artworkGenerations ?? []))
    error.value = undefined
  } catch (e) {
    // A quiet reload that fails keeps what's shown
    if (!generations.value) error.value = errorMessage(e, t)
  }
}

onMounted(load)
useLiveRefresh(load)

const on = computed(() => generations.value?.some((it) => isOn(it.status)) ?? false)

// Draft pictures: what, how many of each, and a note
const kinds = computed(() => draftableKinds(props.episode))
const formOpen = ref(false)
const picked = ref<ArtworkKind[]>([])
const variants = ref(2)
const note = ref('')
const starting = ref(false)
const startError = ref<string>()

function openForm() {
  picked.value = [...kinds.value]
  startError.value = undefined
  formOpen.value = true
}

function toggle(kind: ArtworkKind) {
  picked.value = picked.value.includes(kind) ? picked.value.filter((it) => it !== kind) : [...picked.value, kind]
}

// As OpenRouter charged for Nano Banana: some 9 cents a 16:9 picture at 2K, 15 a cover at 4K
const estimate = computed(() => {
  const count = picked.value.length * variants.value
  const cost = picked.value.reduce((sum, kind) => sum + (kind === 'COVER' ? 0.15 : 0.09), 0) * variants.value
  return t('pictures.drafts.form.cost', { cost: dollars(cost), n: count }, count)
})

async function start() {
  starting.value = true
  startError.value = undefined
  try {
    const order = kinds.value.filter((kind) => picked.value.includes(kind))
    await graphql(GENERATE_ARTWORK, { ref: props.episode.id, kinds: order, variants: variants.value, note: note.value.trim() || null })
    formOpen.value = false
    note.value = ''
    await load()
  } catch (e) {
    startError.value = errorMessage(e, t)
  } finally {
    starting.value = false
  }
}

const cancelError = ref<Record<string, string>>({})

async function cancel(generation: ArtworkGeneration) {
  try {
    await graphql(CANCEL_ARTWORK, { id: generation.id })
    await load()
  } catch (e) {
    cancelError.value = { ...cancelError.value, [generation.id]: errorMessage(e, t) }
  }
}

// What each draft is to be used as, its own picture unless another is chosen
const target = ref<Record<string, ArtworkKind>>({})
const targetOf = (draft: ArtworkDraft) => target.value[draft.id] ?? draft.kind

// The episode's picture of a kind, which using a draft as it replaces
function current(kind: ArtworkKind) {
  const { episode } = props
  return { THUMBNAIL: episode.thumbnail, THUMBNAIL_B: episode.thumbnailB, THUMBNAIL_C: episode.thumbnailC, WEB: episode.web, COVER: episode.cover }[kind]
}

// The draft whose use is asked about, as it'd replace one; those being set; and why one wasn't
const asking = ref<string>()
const using = ref<Record<string, boolean>>({})
const useError = ref<Record<string, string>>({})

function use(draft: ArtworkDraft) {
  useError.value = { ...useError.value, [draft.id]: '' }
  if (current(targetOf(draft)) && asking.value !== draft.id) {
    asking.value = draft.id
    return
  }
  void set(draft, !!current(targetOf(draft)))
}

async function set(draft: ArtworkDraft, replace: boolean) {
  asking.value = undefined
  using.value = { ...using.value, [draft.id]: true }
  try {
    await graphql(USE_ARTWORK_DRAFT, { id: draft.id, kind: targetOf(draft), replace })
    emit('changed')
    await load()
  } catch (e) {
    useError.value = { ...useError.value, [draft.id]: errorMessage(e, t) }
  } finally {
    using.value = { ...using.value, [draft.id]: false }
  }
}
</script>

<template>
  <div class="artwork-drafts">
    <div class="intro">
      <p class="about">{{ t('pictures.drafts.about') }}</p>
      <button v-if="!formOpen" type="button" class="button" :disabled="on" @click="openForm">
        <FontAwesomeIcon :icon="faWandMagicSparkles"/>{{ t('pictures.drafts.open') }}
      </button>
    </div>

    <form v-if="formOpen" class="form" :aria-label="t('pictures.drafts.form.label')" @submit.prevent="start">
      <fieldset>
        <legend>{{ t('pictures.drafts.form.kinds') }}</legend>
        <div class="kinds">
          <button v-for="kind in kinds" :key="kind" type="button" class="chip" :aria-pressed="picked.includes(kind)" @click="toggle(kind)">
            {{ slotLabel(kind, t) }}
          </button>
        </div>
      </fieldset>
      <div class="fields">
        <label class="field">
          <span>{{ t('pictures.drafts.form.variants') }}</span>
          <select v-model.number="variants" class="input">
            <option v-for="n in MAX_VARIANTS" :key="n" :value="n">{{ n }}</option>
          </select>
        </label>
        <label class="field note">
          <span>{{ t('pictures.drafts.form.note') }}</span>
          <input v-model="note" class="input" type="text" maxlength="2000" :placeholder="t('pictures.drafts.form.notePlaceholder')">
        </label>
      </div>
      <div class="actions">
        <button type="submit" class="button primary" :disabled="!picked.length || starting">
          {{ starting ? t('pictures.drafts.form.starting') : t('pictures.drafts.form.start') }}
        </button>
        <button type="button" class="button quiet" @click="formOpen = false">{{ t('common.cancel') }}</button>
        <span class="estimate">{{ estimate }}</span>
      </div>
      <p v-if="startError" class="error" role="alert">{{ t('pictures.drafts.form.failed', { error: startError }) }}</p>
    </form>

    <LoadError v-if="error" :what="t('pictures.tabs.drafts')" :error="error" @retry="load"/>
    <LoadingRows v-else-if="!generations" :rows="2"/>
    <p v-else-if="!generations.length" class="none">{{ t('pictures.drafts.none') }}</p>

    <section v-for="generation in generations" v-else :key="generation.id" class="generation">
      <header class="heading">
        <span class="asked">{{ askedLine(generation, dateLocale) }}</span>
        <span class="status" :class="generation.status.toLowerCase()" aria-live="polite">{{ statusLine(generation, t) }}</span>
        <button v-if="isOn(generation.status)" type="button" class="text-button" @click="cancel(generation)">
          {{ t('pictures.drafts.cancel') }}
        </button>
      </header>
      <p v-if="generation.note" class="note">{{ t('pictures.drafts.note', { note: generation.note }) }}</p>
      <p v-if="generation.error" class="error">{{ generation.error }}</p>
      <p v-if="cancelError[generation.id]" class="error" role="alert">{{ t('pictures.drafts.cancelFailed', { error: cancelError[generation.id] }) }}</p>

      <div v-for="row in byVariant(generation.drafts)" :key="row.variant" class="variant">
        <h4 class="variant-title">{{ t('pictures.drafts.variant', { n: row.variant }) }}</h4>
        <ul class="drafts">
          <li v-for="draft in row.drafts" :key="draft.id" :class="{ cover: draft.kind === 'COVER' }">
            <a class="shot" :href="draft.url" target="_blank" rel="noopener" :title="t('pictures.drafts.fullSize')">
              <img :src="draft.previewUrl" :width="draft.width" :height="draft.height" loading="lazy"
                   :alt="t('pictures.drafts.alt', { name: slotName(draft.kind, t), n: draft.variant })">
            </a>
            <p class="title">{{ slotLabel(draft.kind, t) }}</p>
            <p v-if="draft.usedAs" class="used">{{ t('pictures.drafts.used', { name: slotName(draft.usedAs, t) }) }}</p>
            <div v-if="asking === draft.id" class="ask" role="group">
              <span>{{ t('pictures.drafts.replaceAsk', { name: slotName(targetOf(draft), t) }) }}</span>
              <button type="button" class="button small danger" @click="set(draft, true)">{{ t('pictures.drafts.replace') }}</button>
              <button type="button" class="button small quiet" @click="asking = undefined">{{ t('pictures.drafts.keep') }}</button>
            </div>
            <div v-else class="use">
              <select v-if="usableAs(draft).length > 1" v-model="target[draft.id]" class="input small" :aria-label="t('pictures.drafts.useAs')">
                <option v-for="kind in usableAs(draft)" :key="kind" :value="kind">{{ slotLabel(kind, t) }}</option>
              </select>
              <button type="button" class="button small" :disabled="using[draft.id]" @click="use(draft)">
                {{ current(targetOf(draft)) ? t('pictures.drafts.replace') : t('pictures.drafts.use') }}
              </button>
            </div>
            <p v-if="useError[draft.id]" class="error" role="alert">{{ t('pictures.drafts.useFailed', { error: useError[draft.id] }) }}</p>
          </li>
        </ul>
      </div>
    </section>
  </div>
</template>

<style scoped lang="scss">
@use '../assets/pictures';

.artwork-drafts {
  display: grid;
  gap: 16px;
}

.intro {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  gap: 8px 16px;

  .about {
    flex: 1 1 320px;
    max-width: 680px;
    font-size: var(--text-small);
    line-height: 20px;
    color: var(--secondary);
  }

  .button {
    gap: 8px;
  }
}

.form {
  display: grid;
  gap: 12px;
  padding: 14px 16px;
  background: var(--surface);
  border-radius: var(--radius);

  fieldset {
    margin: 0;
    padding: 0;
    border: 0;
  }

  legend,
  .field span {
    margin-bottom: 6px;
    font-size: var(--text-caption);
    line-height: 16px;
    font-weight: 500;
    color: var(--secondary);
  }
}

.kinds {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

// As ChipGroup's, but more than one may be pressed
.chip {
  padding: 3px 10px;
  font: inherit;
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--secondary);
  background: #FFFFFF;
  border: 1px solid var(--faint);
  border-radius: 999px;
  cursor: pointer;

  &[aria-pressed="true"] {
    color: var(--ink);
    border-color: var(--ink);
  }
}

.fields {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
}

.field {
  display: grid;

  &.note {
    flex: 1 1 280px;
  }
}

.actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.estimate {
  font-size: var(--text-caption);
  color: var(--muted);
}

.none {
  font-size: var(--text-small);
  color: var(--muted);
}

.generation {
  display: grid;
  gap: 10px;
  padding-top: 14px;
  border-top: 1px solid var(--rule);
}

.heading {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 4px 12px;
  font-size: var(--text-small);
  line-height: 20px;

  .asked {
    font-weight: 500;
  }

  .status {
    color: var(--secondary);

    &.queued,
    &.generating {
      color: var(--accent);
    }
  }
}

.note {
  font-size: var(--text-caption);
  color: var(--secondary);
}

.error {
  font-size: var(--text-caption);
  color: var(--accent-text);
}

.variant-title {
  margin-bottom: 6px;
  font-size: var(--text-caption);
  line-height: 16px;
  font-weight: 500;
  color: var(--muted);
}

// A variant's pictures in a row, the cover square and narrower
.drafts {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(180px, 1fr));
  gap: 14px;
  padding: 0;
  list-style: none;
}

.shot {
  display: block;
  aspect-ratio: 16 / 9;
  @include pictures.picture;

  img {
    display: block;
    width: 100%;
    height: 100%;
    object-fit: cover;
  }

  .cover & {
    aspect-ratio: 1;
    max-width: 60%;
  }
}

.title {
  margin-top: 6px;
  font-size: var(--text-small);
  line-height: 19px;
  font-weight: 500;
}

.used {
  font-size: var(--text-caption);
  color: var(--accent);
}

.use,
.ask {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-top: 6px;
  font-size: var(--text-caption);
}

.input.small {
  max-width: 140px;
  padding-top: 2px;
  padding-bottom: 2px;
  font-size: var(--text-caption);
}
</style>
