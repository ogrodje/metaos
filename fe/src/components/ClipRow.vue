<script setup lang="ts">
import { computed, nextTick, ref, useId } from 'vue'
import { RouterLink } from 'vue-router'
import { faTriangleExclamation } from '@fortawesome/free-solid-svg-icons'
import { FontAwesomeIcon } from '@fortawesome/vue-fontawesome'
import ClipFinal from '@/components/ClipFinal.vue'
import { acceptClip, cancelClip, clipSpeakers, removeClip, renderClip, updateClip } from '@/clipRequests'
import {
  CLIP_FORMATS, CLIP_STYLES, type Clip, type ClipFormat, type ClipStyle, checksLine, checkText, clipLine, coverOf,
  focusOptions, formatName, formatRange, fixesText, isOn, isSuggestion, issues, parseFixes, parseRange, playable, sortedChecks,
  specInput, statusText, stickerOf, styleName, suggestionLine,
} from '@/clips'
import { errorMessage } from '@/graphql'
import { formatSize } from '@/media'
import { formatWhen } from '@/transcriptions'
import { useLocale } from '@/useLocale'

// One clip: its cover, its title, its episode and range, where it is (in line, rendering, ready, failed), how long, its
// style and formats, and what its checks found, the issues with when in the clip they are; its finals, each with
// Download and Send to YouTube. Play shows each format's preview in its shape, with all its checks; Edit changes it on
// its row (its range, headline, style, formats, sticker, who's kept on screen, spelling) and renders its preview again;
// Render final makes the finals, the episode's video files. Cancel stops a render; Remove asks on its row first.
// [compact], in an episode's Behind the episode, leaves the episode out and stacks the columns. An agent's suggestion
// says why it was suggested, its pick and score, and has Play, Accept, which makes it a clip like any other, and Dismiss.
const props = defineProps<{ clip: Clip, compact?: boolean }>()
const emit = defineEmits<{ changed: [] }>()
const { t, dateLocale, path } = useLocale()
const id = useId()

const clip = computed(() => props.clip)
const on = computed(() => isOn(clip.value))
const suggested = computed(() => isSuggestion(clip.value))
const cover = computed(() => coverOf(clip.value))
const previews = computed(() => playable(clip.value))
const checks = computed(() => checksLine(clip.value, t))
const clean = computed(() => clip.value.previews.length > 0 && !issues(clip.value.checks).length)

// The first few issues on the row, the rest with Play
const ISSUES_SHOWN = 3
const found = computed(() => issues(clip.value.checks))

const episodeLink = computed(() => (clip.value.episode ? path(`/episodes/${clip.value.episode.code ?? clip.value.episode.id}`) : null))

// A cover that doesn't load, e.g. one whose link ran out, is the grey of a missing picture
const coverFailed = ref(false)

// What's open under the row, if anything
const open = ref<'play' | 'edit'>()
const removing = ref(false)
const busy = ref<'cancel' | 'preview' | 'final' | 'remove' | 'save' | 'accept' | 'dismiss'>()
const error = ref<string>()

async function act(what: NonNullable<typeof busy.value>, action: () => Promise<unknown>) {
  if (busy.value) return false
  busy.value = what
  error.value = undefined
  try {
    await action()
    emit('changed')
    return true
  } catch (e) {
    error.value = errorMessage(e, t)
    return false
  } finally {
    busy.value = undefined
  }
}

const cancel = () => act('cancel', () => cancelClip(clip.value.id))
const accept = () => act('accept', () => acceptClip(clip.value.id))
// Dismissed, it's removed, and the next run that finds moments leaves its moment be
const dismiss = () => act('dismiss', () => removeClip(clip.value.id))
const renderPreview = () => act('preview', () => renderClip(clip.value.id))
const renderFinal = () => act('final', () => renderClip(clip.value.id, true))

// A preview to render: one never rendered, or whose last preview failed or was cancelled
const needsPreview = computed(() => !on.value
  && (!clip.value.previews.length || (['FAILED', 'CANCELLED'].includes(clip.value.status) && clip.value.quality !== 'FINAL')))
const canFinal = computed(() => !on.value && clip.value.previews.length > 0)

function askToRemove() {
  error.value = undefined
  removing.value = true
  void nextTick(() => document.getElementById(`${id}-keep`)?.focus())
}

function keep() {
  removing.value = false
  void nextTick(() => document.getElementById(`${id}-remove`)?.focus())
}

async function remove() {
  if (await act('remove', () => removeClip(clip.value.id))) removing.value = false
}

function toggle(which: 'play' | 'edit') {
  if (open.value === which) return close()
  error.value = undefined
  open.value = which
  if (which === 'edit') startEditing()
}

function close() {
  const was = open.value
  open.value = undefined
  if (was) void nextTick(() => document.getElementById(`${id}-${was}`)?.focus())
}

// Editing: what it is now, as it's typed, and who speaks in it, which loads as it opens
const title = ref('')
const range = ref('')
const headline = ref('')
const style = ref<ClipStyle>('CHILL')
const formats = ref<ClipFormat[]>([])
const stickerText = ref('')
const stickerWord = ref('')
const focus = ref('')
const fixes = ref('')
const speakers = ref<{ words: { speaker: string | null }[], speakers: { label: string, name: string | null }[] }>()
const editError = ref<string>()
const titleField = ref<HTMLInputElement>()

function startEditing() {
  const { spec } = clip.value
  title.value = clip.value.title
  range.value = formatRange(spec.pieces)
  headline.value = spec.headline ?? ''
  style.value = spec.style
  formats.value = [...spec.formats]
  stickerText.value = spec.sticker?.text ?? ''
  stickerWord.value = spec.sticker?.word ?? ''
  focus.value = spec.focus ?? ''
  fixes.value = fixesText(spec.fixes)
  editError.value = undefined
  speakers.value = undefined
  void nextTick(() => titleField.value?.focus())
  clipSpeakers(clip.value)
    .then((found) => (speakers.value = found))
    .catch((e) => {
      console.error("The clip's speakers did not load", e)
      speakers.value = { words: [], speakers: [] }
    })
}

const focusChoices = computed(() => focusOptions(speakers.value?.words ?? [], speakers.value?.speakers ?? [], clip.value.spec.focus, t))

// Saved, then rendered: what's left as it was isn't changed, e.g. the range as it's shown, to the second, keeps its pieces
async function save() {
  if (busy.value) return
  const { spec } = clip.value
  const pieces = range.value.trim() === formatRange(spec.pieces) ? { pieces: spec.pieces, error: null } : parseRange(range.value, t)
  if (pieces.error != null) return void (editError.value = pieces.error)
  const spelling = parseFixes(fixes.value, t)
  if (spelling.error != null) return void (editError.value = spelling.error)
  if (!formats.value.length) return void (editError.value = t('clips.form.noFormat'))
  editError.value = undefined
  const changed = await act('save', async () => {
    await updateClip(clip.value.id, {
      title: title.value.trim() && title.value.trim() !== clip.value.title ? title.value.trim() : undefined,
      spec: specInput(spec, {
        pieces: pieces.pieces,
        style: style.value,
        formats: CLIP_FORMATS.filter((format) => formats.value.includes(format)),
        headline: headline.value.trim() || null,
        sticker: stickerOf(stickerText.value, stickerWord.value),
        focus: focus.value || null,
        fixes: spelling.fixes,
      }),
    })
    await renderClip(clip.value.id)
  })
  if (changed) close()
}

const shownChecks = computed(() => sortedChecks(clip.value.checks))
</script>

<template>
  <li class="clip" :class="[clip.status.toLowerCase(), { compact }]">
    <span class="picture" aria-hidden="true">
      <img v-if="cover && !coverFailed" :src="cover" alt="" loading="lazy" decoding="async" width="56" height="56" @error="coverFailed = true">
    </span>

    <div class="what">
      <span class="name" lang="sl">{{ clip.title }}</span>
      <span v-if="!compact" class="episode">
        <template v-if="clip.episode && episodeLink">
          <span v-if="clip.episode.code" class="code">{{ clip.episode.code }}</span>
          <RouterLink :to="episodeLink" lang="sl">{{ clip.episode.title }}</RouterLink>
        </template>
        <span v-else class="gone">{{ t('transcriptions.row.deletedEpisode') }}</span>
      </span>
      <span class="range">{{ formatRange(clip.spec.pieces) }} · <span class="file">{{ clip.mediaName }}</span></span>
      <span v-if="suggested && clip.suggestion" class="reason" lang="sl">{{ clip.suggestion.reason }}</span>
    </div>

    <div class="how">
      <span v-if="suggested && clip.suggestion" class="pick">{{ suggestionLine(clip.suggestion, t) }}</span>
      <span class="status" :role="on ? 'status' : undefined">{{ statusText(clip, t, dateLocale) }}</span>
      <span class="line">{{ clipLine(clip, t) }}</span>
      <span v-if="clip.error && ['FAILED', 'CANCELLED'].includes(clip.status)" class="why">{{ clip.error }}</span>
      <span v-else-if="checks" class="checks" :class="{ clean }">{{ checks }}</span>
    </div>

    <div class="when">
      <span>{{ formatWhen(clip.createdAt, dateLocale) }} · {{ clip.createdBy }}</span>
    </div>

    <div class="actions">
      <!-- An agent's suggestion: looked at, then taken or dismissed, whether or not its preview is there yet -->
      <template v-if="suggested">
        <button v-if="previews.length" :id="`${id}-play`" type="button" class="button small" :aria-expanded="open === 'play'"
                :aria-controls="`${id}-player`" @click="toggle('play')">
          {{ open === 'play' ? t('clips.row.hide') : t('clips.row.play') }}
        </button>
        <button type="button" class="button small primary" :aria-disabled="!!busy || undefined" @click="accept">
          {{ busy === 'accept' ? t('clips.row.accepting') : t('clips.row.accept') }}
        </button>
        <button type="button" class="button small quiet" :aria-disabled="!!busy || undefined" @click="dismiss">
          {{ busy === 'dismiss' ? t('clips.row.dismissing') : t('clips.row.dismiss') }}
        </button>
      </template>
      <button v-else-if="on" type="button" class="button small" :aria-disabled="busy === 'cancel' || undefined" @click="cancel">
        {{ busy === 'cancel' ? t('clips.row.cancelling') : t('common.cancel') }}
      </button>
      <template v-else-if="!removing">
        <button v-if="previews.length" :id="`${id}-play`" type="button" class="button small" :aria-expanded="open === 'play'"
                :aria-controls="`${id}-player`" @click="toggle('play')">
          {{ open === 'play' ? t('clips.row.hide') : t('clips.row.play') }}
        </button>
        <button :id="`${id}-edit`" type="button" class="button small" :aria-expanded="open === 'edit'" :aria-controls="`${id}-editor`"
                @click="toggle('edit')">{{ t('common.edit') }}</button>
        <button v-if="needsPreview" type="button" class="button small" :aria-disabled="!!busy || undefined" @click="renderPreview">
          {{ busy === 'preview' ? t('clips.row.starting') : t('clips.row.renderPreview') }}
        </button>
        <button v-if="canFinal" type="button" class="button small" :aria-disabled="!!busy || undefined" @click="renderFinal">
          {{ busy === 'final' ? t('clips.row.starting') : clip.finals.length ? t('clips.row.renderFinalAgain') : t('clips.row.renderFinal') }}
        </button>
        <button :id="`${id}-remove`" type="button" class="button small quiet" @click="askToRemove">{{ t('common.remove') }}</button>
      </template>
      <span v-else class="confirm" role="group" :aria-labelledby="`${id}-ask`" @keydown.esc="keep">
        <span :id="`${id}-ask`" class="ask">{{ t('clips.row.removeAsk') }}</span>
        <button type="button" class="button small danger" :aria-disabled="busy === 'remove' || undefined" @click="remove">
          {{ busy === 'remove' ? t('clips.row.removing') : t('common.remove') }}
        </button>
        <button :id="`${id}-keep`" type="button" class="button small" :disabled="busy === 'remove'" @click="keep">{{ t('clips.row.keep') }}</button>
      </span>
    </div>

    <p v-if="error" class="error wide" role="alert">{{ error }}</p>

    <!-- The issues the checks found, with when in the clip; Play has them all, notes too -->
    <ul v-if="found.length && open !== 'play'" class="issues wide">
      <li v-for="(check, i) in found.slice(0, ISSUES_SHOWN)" :key="i">
        <FontAwesomeIcon :icon="faTriangleExclamation"/>{{ checkText(check, t) }}
      </li>
      <li v-if="found.length > ISSUES_SHOWN && previews.length">
        <button type="button" class="text-button" @click="toggle('play')">{{ t('clips.row.allIssues', { n: found.length }) }}</button>
      </li>
    </ul>

    <!-- Its finals: the episode's video files, to download or send to YouTube -->
    <ul v-if="clip.finals.length" class="finals wide" :aria-label="t('clips.row.finals')">
      <ClipFinal v-for="final in clip.finals" :key="final.id" :final="final" :episode="clip.episode" :title="clip.title" @changed="emit('changed')"/>
    </ul>

    <!-- Each format's preview in its shape, and what the checks found -->
    <div v-if="open === 'play'" :id="`${id}-player`" class="play wide">
      <div class="previews">
        <figure v-for="preview in previews" :key="preview.format" class="preview">
          <video :class="preview.format.toLowerCase()" :src="preview.url ?? undefined" :poster="preview.coverUrl ?? undefined"
                 controls playsinline preload="metadata" :aria-label="t('clips.row.previewOf', { format: formatName(preview.format, t) })"/>
          <figcaption>
            {{ formatName(preview.format, t) }} · {{ formatSize(preview.size, dateLocale) }}
            <template v-if="preview.gridUrl"> · <a :href="preview.gridUrl" target="_blank" rel="noopener">{{ t('clips.row.frames') }}</a></template>
          </figcaption>
        </figure>
      </div>
      <p class="hint">{{ t('clips.row.previewNote') }}</p>
      <ul v-if="shownChecks.length" class="checks-list" :aria-label="t('clips.row.checks')">
        <li v-for="(check, i) in shownChecks" :key="i" :class="check.severity.toLowerCase()">
          <FontAwesomeIcon v-if="check.severity === 'ISSUE'" :icon="faTriangleExclamation"/>{{ checkText(check, t) }}
        </li>
      </ul>
    </div>

    <!-- What it is, changed here, then rendered again -->
    <form v-if="open === 'edit'" :id="`${id}-editor`" class="edit wide" :aria-label="t('clips.edit.form', { title: clip.title })"
          @submit.prevent="save" @keydown.esc="close">
      <div class="fields">
        <label class="field wide-field">
          <span class="label">{{ t('clips.edit.title') }}</span>
          <input ref="titleField" v-model="title" class="input" type="text" lang="sl" autocomplete="off">
        </label>
        <label class="field">
          <span class="label">{{ t('clips.form.range') }}</span>
          <input v-model="range" class="input" type="text" autocomplete="off" spellcheck="false" :aria-describedby="`${id}-range-hint`">
        </label>
      </div>
      <p :id="`${id}-range-hint`" class="hint">{{ t('clips.form.rangeHint') }}</p>
      <div class="fields">
        <label class="field wide-field">
          <span class="label">{{ t('clips.form.headline') }}</span>
          <input v-model="headline" class="input" type="text" lang="sl" autocomplete="off">
        </label>
        <label class="field">
          <span class="label">{{ t('clips.form.style') }}</span>
          <select v-model="style" class="input">
            <option v-for="each in CLIP_STYLES" :key="each" :value="each">{{ styleName(each, t) }}</option>
          </select>
        </label>
      </div>
      <div v-if="style === 'BOLD'" class="fields">
        <label class="field">
          <span class="label">{{ t('clips.form.sticker') }}</span>
          <input v-model="stickerText" class="input" type="text" lang="sl" autocomplete="off" :placeholder="t('clips.form.stickerPlaceholder')">
        </label>
        <label class="field">
          <span class="label">{{ t('clips.form.stickerWord') }}</span>
          <input v-model="stickerWord" class="input" type="text" lang="sl" autocomplete="off" spellcheck="false"
                 :placeholder="t('clips.form.stickerWordPlaceholder')">
        </label>
      </div>
      <fieldset class="formats">
        <legend class="label">{{ t('clips.form.formats') }}</legend>
        <label v-for="format in CLIP_FORMATS" :key="format" class="check">
          <input v-model="formats" type="checkbox" :value="format"> {{ formatName(format, t) }}
        </label>
      </fieldset>
      <label class="field">
        <span class="label">{{ t('clips.edit.focus') }}</span>
        <select v-model="focus" class="input" :aria-busy="!speakers || undefined" :aria-describedby="`${id}-focus-hint`">
          <option v-for="choice in focusChoices" :key="choice.value" :value="choice.value">{{ choice.title }}</option>
        </select>
      </label>
      <p :id="`${id}-focus-hint`" class="hint">{{ t('clips.edit.focusHint') }}</p>
      <label class="field">
        <span class="label">{{ t('clips.edit.fixes') }}</span>
        <textarea v-model="fixes" class="input" rows="3" lang="sl" spellcheck="false" :aria-describedby="`${id}-fixes-hint`"/>
      </label>
      <p :id="`${id}-fixes-hint`" class="hint">{{ t('clips.edit.fixesHint') }}</p>
      <p v-if="editError" class="error" role="alert">{{ editError }}</p>
      <div class="buttons">
        <button type="submit" class="button primary small" :aria-disabled="!!busy || undefined">
          {{ busy === 'save' ? t('clips.edit.saving') : t('clips.edit.save') }}
        </button>
        <button type="button" class="button small quiet" :disabled="busy === 'save'" @click="close">{{ t('common.cancel') }}</button>
      </div>
    </form>
  </li>
</template>

<style scoped lang="scss">
@use '../assets/pictures';

// Columns at the frame's width, the same in every row: its cover, what it is, where it is, when and by whom, and what
// may be done; compact (an episode's) and on phones, the cover beside the rest, stacked, what may be done at the right
// while there's room
.clip {
  display: grid;
  grid-template-columns: 56px minmax(0, 2fr) minmax(0, 2fr) minmax(0, 1fr) 288px;
  column-gap: 16px;
  row-gap: 4px;
  align-items: start;
  padding: 11px 0;
  border-top: 1px solid var(--rule);
}

// What's under the row, from its second column
.wide {
  grid-column: 2 / -1;
}

// Its cover, the middle of it, as a thing's picture is; grey while there's none
.picture {
  display: block;
  width: 56px;
  height: 56px;
  @include pictures.picture(true);

  img {
    display: block;
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
}

.what, .how, .when {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  font-size: var(--text-small);
  line-height: 20px;
}

.name {
  font-size: var(--text-body);
  font-weight: 500;
  color: var(--ink);
  overflow-wrap: anywhere;
}

.episode {
  display: flex;
  gap: 6px;
  min-width: 0;

  a {
    color: var(--secondary);
    overflow-wrap: anywhere;

    &:hover {
      color: var(--accent-text);
    }
  }

  .gone {
    color: var(--muted);
  }
}

.code, .file {
  font-family: var(--font-mono);
}

.code, .range, .line, .when {
  color: var(--muted);
  font-variant-numeric: tabular-nums;
}

.file {
  overflow-wrap: anywhere;
}

// Why an agent suggested it, in its words, and its pick and score
.reason {
  color: var(--secondary);
  overflow-wrap: anywhere;
}

.pick {
  font-weight: 500;
  color: var(--accent-text);
  font-variant-numeric: tabular-nums;
}

.status {
  font-weight: 500;
  color: var(--ink);
}

.failed .status, .why {
  color: var(--accent-text);
}

.cancelled .status {
  color: var(--muted);
}

.checks {
  color: var(--accent-text);

  &.clean {
    color: var(--success);
  }
}

.actions, .confirm {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: flex-end;
  gap: 6px;
}

.ask {
  font-size: var(--text-small);
  color: var(--secondary);
}

.button[aria-disabled='true'] {
  cursor: progress;
}

.error {
  margin: 0;
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--accent-text);
}

// The issues, a line each, in the accent: what needs a look
.issues, .checks-list {
  display: grid;
  gap: 2px;
  padding: 0;
  list-style: none;
  font-size: var(--text-small);
  line-height: 20px;

  li {
    display: flex;
    align-items: baseline;
    gap: 6px;
    overflow-wrap: anywhere;
  }

  svg {
    flex: none;
    width: 12px;
    height: 12px;
  }
}

.issues li, .checks-list .issue {
  color: var(--accent-text);
}

.checks-list .note {
  padding-left: 18px;
  color: var(--muted);
}

// Its finals in a box of lines, as Video and audio's files are
.finals {
  margin: 4px 0 0;
  padding: 0;
  list-style: none;
  border: 1px solid var(--hairline);
  border-radius: var(--radius);
}

// The previews side by side, each in its shape: a vertical one as tall as a phone's half, a square one as wide
.play {
  display: grid;
  gap: 12px;
  padding: 8px 0 4px;
}

.previews {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  gap: 16px;
}

.preview {
  display: grid;
  gap: 6px;
  margin: 0;

  video {
    display: block;
    width: 270px;
    max-width: 100%;
    background: var(--ink);
    border-radius: var(--radius);

    &.vertical {
      aspect-ratio: 9 / 16;
    }

    &.square {
      aspect-ratio: 1;
    }
  }

  figcaption {
    font-size: var(--text-caption);
    line-height: 18px;
    color: var(--muted);

    a {
      color: var(--accent-text);

      &:hover {
        text-decoration: underline;
      }
    }
  }
}

.hint {
  margin: 0;
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--muted);
}

// Changed on its row, under it, as wide as running text
.edit {
  display: grid;
  gap: 8px;
  max-width: 680px;
  padding: 8px 0 4px;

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
  }

  .wide-field {
    flex: 1 1 280px;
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

  textarea {
    height: auto;
    padding-block: 6px;
    line-height: 20px;
    resize: vertical;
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
    gap: 6px;
    margin-top: 4px;
  }
}

// An episode's, in its main column, and on narrower screens: the cover beside the rest, stacked
@mixin stacked {
  grid-template-columns: 56px minmax(0, 1fr);

  .what, .how, .when, .actions {
    grid-column: 2;
  }

  .actions {
    justify-content: flex-start;
  }
}

.clip.compact {
  @include stacked;
}

@media (max-width: 960px) {
  .clip {
    @include stacked;
  }
}
</style>
