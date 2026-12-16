import { type DateLocale, TIME_ZONE, type Translate } from '@/i18n'
import { formatSize } from '@/media'

// Fetching an episode's full video into MetaOS from where it already is (its Dropbox or Koofr folders, or its video on
// YouTube in Google's export of the channel, which MetaOS asks Google for where none has it), and getting it ready for
// clips: its video and a transcript of it with its words (MediaImports.kt, VideoSources.kt, YouTubeExports.kt,
// ClipSource.kt)

// PATREON only of fetches made before MetaOS stopped fetching Patreon's videos
export type VideoSourceKind = 'DROPBOX' | 'KOOFR' | 'YOUTUBE_EXPORT' | 'PATREON'

/** A video MetaOS could fetch, with a guess at whether it's the whole episode */
export interface VideoSource {
  kind: VideoSourceKind
  ref: string
  name: string
  where: string
  size: number | null
  full: boolean
  session: boolean
  why: string
  best: boolean
  // Its video on YouTube, which Google has to export first: fetching it asks for that, and waits hours
  needsExport: boolean
}

export type MediaImportStatus = 'EXPORTING' | 'QUEUED' | 'FETCHING' | 'PROBING' | 'DONE' | 'FAILED' | 'CANCELLED'

/** Fetching an episode's video, as it is now */
export interface MediaImport {
  id: string
  source: VideoSourceKind
  name: string
  status: MediaImportStatus
  // While it's EXPORTING and no export is on: when MetaOS asks Google for one
  exportAt: string | null
  queued: number | null
  percent: number | null
  error: string | null
}

export type TranscriptionStatus = 'QUEUED' | 'STARTING' | 'RECOGNIZING' | 'DONE' | 'FAILED' | 'CANCELLED'

/** Transcribing the video, as it is now */
export interface SourceTranscription {
  id: string
  provider: string
  status: TranscriptionStatus
  queued: number | null
  percent: number | null
  error: string | null
}

/** How ready an episode is for clips */
export interface ClipSource {
  ready: boolean
  preparing: boolean
  missing: string | null
  video: { id: string, name: string } | null
  transcript: { id: string } | null
  fetch: MediaImport | null
  transcription: SourceTranscription | null
}

const IMPORT_FIELDS = 'id source name status exportAt queued percent error'
const SOURCE_FIELDS = 'ready preparing missing video { id name } transcript { id } '
  + `fetch { ${IMPORT_FIELDS} } transcription { id provider status queued percent error }`

export const VIDEO_SOURCES = 'query ($episode: String!) { episodeVideoSources(episode: $episode) '
  + '{ sources { kind ref name where size full session why best needsExport } problems } }'

export const CLIP_SOURCE = `query ($episode: String!) { clipSource(episode: $episode) { ${SOURCE_FIELDS} } }`

export const PREPARE_FOR_CLIPS = 'mutation ($episode: String!, $source: String) '
  + `{ prepareEpisodeForClips(episode: $episode, source: $source) { ${SOURCE_FIELDS} } }`

export const FETCH_VIDEO = 'mutation ($episode: String!, $source: String) '
  + `{ fetchEpisodeVideo(episode: $episode, source: $source) { ${IMPORT_FIELDS} } }`

export const CANCEL_FETCH = `mutation ($id: ID!) { cancelMediaImport(id: $id) { ${IMPORT_FIELDS} } }`

const ON_FETCH: MediaImportStatus[] = ['EXPORTING', 'QUEUED', 'FETCHING', 'PROBING']
const ON_TRANSCRIPTION: TranscriptionStatus[] = ['QUEUED', 'STARTING', 'RECOGNIZING']

export const fetchOn = (fetch: MediaImport | null | undefined) => !!fetch && ON_FETCH.includes(fetch.status)

export const transcriptionOn = (job: SourceTranscription | null | undefined) => !!job && ON_TRANSCRIPTION.includes(job.status)

/** Whether MetaOS is working on it: fetching, transcribing, or between the two */
export const working = (source: ClipSource | null | undefined) =>
  !!source && !source.ready && (source.preparing || fetchOn(source.fetch) || transcriptionOn(source.transcription))

/** Where a source is, by name: Dropbox, Koofr or YouTube (Google's export of the channel); Patreon before */
export const sourceName = (kind: VideoSourceKind, t: Translate) =>
  kind === 'YOUTUBE_EXPORT' ? t('videoFetch.youtubeExport') : ({ DROPBOX: 'Dropbox', KOOFR: 'Koofr', PATREON: 'Patreon' })[kind]

/** A source in a line: where it is, how big, and whether it looks like the whole episode */
/**
 * A line split into its text and the https links in it, e.g. a video's page in YouTube Studio, where it's downloaded,
 * to show them as links; a link's text is its address without https://
 */
export function withLinks(line: string): { text: string, href?: string }[] {
  const parts: { text: string, href?: string }[] = []
  let last = 0
  for (const match of line.matchAll(/https:\/\/[^\s()]*[^\s().,;:]/g)) {
    if (match.index > last) parts.push({ text: line.slice(last, match.index) })
    parts.push({ text: match[0].slice('https://'.length), href: match[0] })
    last = match.index + match[0].length
  }
  if (last < line.length) parts.push({ text: line.slice(last) })
  return parts
}

export function sourceLine(source: VideoSource, t: Translate, dateLocale: DateLocale): string {
  return [
    sourceName(source.kind, t),
    // Its post's or video's address says nothing a person reads
    source.kind === 'PATREON' || source.kind === 'YOUTUBE_EXPORT' ? null : source.where,
    source.needsExport ? t('videoFetch.toExport') : null,
    source.size == null ? null : formatSize(source.size, dateLocale),
    source.session ? t('videoFetch.session') : null,
    t(source.full ? 'videoFetch.whole' : 'videoFetch.notWhole'),
  ].filter((part) => part != null).join(' · ')
}

// When MetaOS asks Google for an export, in Ljubljana, as the YouTube page says it (youtubeExport.ts)
const exportTime = (at: string, dateLocale: DateLocale) =>
  new Date(at).toLocaleString(dateLocale, { day: 'numeric', month: 'long', hour: '2-digit', minute: '2-digit', timeZone: TIME_ZONE })

/** How the fetch is going, in words */
export function fetchLine(fetch: MediaImport, t: Translate, dateLocale: DateLocale): string {
  const from = sourceName(fetch.source, t)
  switch (fetch.status) {
    case 'EXPORTING': return fetch.exportAt ? t('videoFetch.exportAt', { at: exportTime(fetch.exportAt, dateLocale) }) : t('videoFetch.exporting')
    case 'QUEUED': return fetch.queued ? t('videoFetch.queued', { from, n: fetch.queued }) : t('videoFetch.waiting', { from })
    case 'FETCHING': return fetch.percent != null ? t('videoFetch.fetching', { from, percent: fetch.percent }) : t('videoFetch.starting', { from })
    case 'PROBING': return t('videoFetch.probing', { name: fetch.name })
    case 'DONE': return t('videoFetch.fetched', { name: fetch.name, from })
    case 'FAILED': return t('videoFetch.failed', { from, error: fetch.error ?? '' })
    case 'CANCELLED': return t('videoFetch.cancelled', { from })
  }
}

/** How transcribing it is going, in words */
export function transcriptionLine(job: SourceTranscription, t: Translate): string {
  switch (job.status) {
    case 'QUEUED': return job.queued ? t('videoFetch.transcriptionQueued', { n: job.queued }) : t('videoFetch.transcribing')
    case 'STARTING': return t('videoFetch.transcribing')
    case 'RECOGNIZING': return job.percent != null ? t('videoFetch.transcribingPercent', { percent: job.percent }) : t('videoFetch.transcribing')
    case 'DONE': return t('videoFetch.transcribed')
    case 'FAILED': return t('videoFetch.transcriptionFailed', { error: job.error ?? '' })
    case 'CANCELLED': return t('videoFetch.transcriptionCancelled')
  }
}

/** What's going on, a line each, the fetch first: what's on, and what ended last that didn't make it ready */
export function progressLines(source: ClipSource, t: Translate, dateLocale: DateLocale): string[] {
  const fetch = source.fetch && (fetchOn(source.fetch) || (!source.video && source.fetch.status !== 'DONE'))
    ? fetchLine(source.fetch, t, dateLocale)
    : null
  const transcription = source.video && source.transcription && !source.transcript ? transcriptionLine(source.transcription, t) : null
  return [fetch, transcription].filter((line): line is string => line != null)
}
