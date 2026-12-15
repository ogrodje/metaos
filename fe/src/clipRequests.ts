import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { keepUnchanged, useLiveRefresh } from '@/changes'
import {
  ACCEPT_CLIP, CANCEL_CLIP, CANCEL_CLIP_SUGGESTIONS, type Clip, CLIP_SPEAKERS, CLIP_SUGGESTION_RUNS, type ClipSuggestionRun,
  CLIPS, type ClipSpecInput, CREATE_CLIP, isOn, keepSigned, REMOVE_CLIP, RENDER_CLIP, SUGGEST_CLIPS,
  TRANSCRIPT_SPEAKERS, UPDATE_CLIP,
} from '@/clips'
import { graphql } from '@/graphql'

// Clips through MetaOS's GraphQL (clips.ts says what they are): the Clips page's and an episode's, as they change, and
// what's done with them

// How often a list with a clip being rendered asks how far it is: a render's progress is the clipper's, which MetaOS
// reads from Temporal as it's asked, so no live update says it changed
const PROGRESS_EVERY = 10_000

/**
 * Clips as MetaOS has them, for [variables] (e.g. an episode's), or none while they're null, e.g. for someone not on the
 * team: undefined while they load, then again quietly as they change (live updates), and every few seconds while one is
 * being rendered. What's shown stays until the new ones are there, with the links to their previews as they were.
 */
export function useClips(variables: () => Record<string, unknown> | null) {
  const clips = ref<Clip[]>()
  const error = ref<unknown>()

  // Only the latest load counts: an earlier one may answer after it
  let loads = 0

  async function load(quietly = false) {
    const load = ++loads
    if (!quietly) {
      clips.value = undefined
      error.value = undefined
    }
    const asked = variables()
    if (!asked) return
    try {
      const data = await graphql<{ clips: Clip[] }>(CLIPS, { episode: null, ...asked })
      if (load !== loads) return
      clips.value = keepUnchanged(clips.value, keepSigned(clips.value, data.clips))
      error.value = undefined
    } catch (e) {
      if (load !== loads) return
      if (quietly) throw e
      error.value = e
    }
  }

  watch(() => JSON.stringify(variables()), () => void load(), { immediate: true })
  useLiveRefresh(() => load(true))

  let asking: ReturnType<typeof setInterval> | undefined
  onMounted(() => {
    asking = setInterval(() => {
      if (document.hidden || !clips.value?.some(isOn)) return
      load(true).catch((e) => console.error('The clips did not load again', e))
    }, PROGRESS_EVERY)
  })
  onBeforeUnmount(() => clearInterval(asking))

  return { clips, error, load }
}

/** Makes a clip of one of an episode's videos (its full video unless another's given) and starts its previews */
export async function createClip(episode: string, media: string | null, spec: ClipSpecInput): Promise<Clip> {
  return (await graphql<{ clip: Clip }>(CREATE_CLIP, { episode, media, spec })).clip
}

/** Changes a clip's title or spec, which its next render renders */
export async function updateClip(id: string, change: { title?: string, spec?: ClipSpecInput }): Promise<Clip> {
  // What isn't given stays as it is: left out of what's sent
  return (await graphql<{ clip: Clip }>(UPDATE_CLIP, { id, title: change.title, spec: change.spec })).clip
}

/** Renders a clip's previews again, or its finals, which become the episode's video files */
export async function renderClip(id: string, final = false): Promise<Clip> {
  return (await graphql<{ clip: Clip }>(RENDER_CLIP, { id, final })).clip
}

/** Stops a clip's render */
export async function cancelClip(id: string): Promise<Clip> {
  return (await graphql<{ clip: Clip }>(CANCEL_CLIP, { id })).clip
}

/** Removes a clip; its finals stay the episode's files until they're removed there */
export async function removeClip(id: string): Promise<void> {
  await graphql(REMOVE_CLIP, { id })
}

/** Who speaks in a clip, by their labels, and what they're named in its transcript, where it has one */
export async function clipSpeakers(clip: Pick<Clip, 'id' | 'transcriptId'>) {
  const [{ clip: words }, named] = await Promise.all([
    graphql<{ clip: { words: { speaker: string | null }[] } | null }>(CLIP_SPEAKERS, { id: clip.id }),
    clip.transcriptId
      ? graphql<{ transcript: { speakers: { label: string, name: string | null }[] } | null }>(TRANSCRIPT_SPEAKERS, { id: clip.transcriptId })
      : Promise.resolve({ transcript: null }),
  ])
  return { words: words?.words ?? [], speakers: named.transcript?.speakers ?? [] }
}

/** Accepts a clip an agent suggested: a clip like any other then, to change and render */
export async function acceptClip(id: string): Promise<Clip> {
  return (await graphql<{ clip: Clip }>(ACCEPT_CLIP, { id })).clip
}

/**
 * The runs that find moments, the latest first, for [variables] (e.g. an episode's), or none while they're null: as
 * they change (live updates), and every few seconds while one waits for its turn, as its place in line changes with no
 * live update; undefined while they load. One that fails to load is left out quietly: the clips are what the page is.
 */
export function useClipSuggestionRuns(variables: () => Record<string, unknown> | null) {
  const runs = ref<ClipSuggestionRun[]>()
  let loads = 0

  async function load() {
    const load = ++loads
    const asked = variables()
    if (!asked) return void (runs.value = undefined)
    try {
      const data = await graphql<{ clipSuggestionRuns: ClipSuggestionRun[] }>(CLIP_SUGGESTION_RUNS, { episode: null, ...asked })
      if (load === loads) runs.value = keepUnchanged(runs.value, data.clipSuggestionRuns)
    } catch (e) {
      console.error('The runs that find moments did not load', e)
    }
  }

  watch(() => JSON.stringify(variables()), () => void load(), { immediate: true })
  useLiveRefresh(load)

  let asking: ReturnType<typeof setInterval> | undefined
  onMounted(() => {
    asking = setInterval(() => {
      if (!document.hidden && runs.value?.some((run) => run.status === 'QUEUED')) void load()
    }, PROGRESS_EVERY)
  })
  onBeforeUnmount(() => clearInterval(asking))

  return { runs, load }
}

/** Asks an agent for [count] moments to clip in one of an episode's videos (its full video unless another's given) */
export async function suggestClips(episode: string, media: string | null, count: number, notes: string | null): Promise<ClipSuggestionRun> {
  return (await graphql<{ run: ClipSuggestionRun }>(SUGGEST_CLIPS, { episode, media, count, notes })).run
}

/** Stops a run that finds moments; the clips it suggested before stay */
export async function cancelClipSuggestions(id: string): Promise<ClipSuggestionRun> {
  return (await graphql<{ run: ClipSuggestionRun }>(CANCEL_CLIP_SUGGESTIONS, { id })).run
}
