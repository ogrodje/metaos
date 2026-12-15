import type { DateLocale, Translate } from '@/i18n'
import { matches } from '@/lists'
import { formatDuration, formatSize, type MediaKind } from '@/media'
import { ordinal } from '@/transcriptions'
import { YOUTUBE_FIELDS, type YouTubeUpload, type YouTubeVideo } from '@/youtube'

// Clips: short vertical (1080 × 1920) and square (1080 × 1080) videos of a range of an episode's video, with its
// captions and a headline, in a style, which the clipper renders as previews, then as finals, which become the episode's
// video files (kind CLIP) and go to YouTube or are downloaded. As the Clips page and an episode's page show them: MetaOS's
// GraphQL clips and clip, and createClip, updateClip, renderClip, cancelClip and removeClip (clipRequests.ts asks them),
// as list_clips, create_clip, ... have them over MCP. An agent finds moments to clip, too (suggestClips, Find moments):
// its runs, and the clips it suggests, which a person accepts (acceptClip) or dismisses (removeClip). With no Nuxt in it,
// as the unit tests load it.

export type ClipStyle = 'CHILL' | 'BOLD'
export type ClipFormat = 'VERTICAL' | 'SQUARE'

/**
 * Where a clip is: suggested by an agent or a draft, not rendered; waiting for its turn at the clipper or being
 * rendered; then ready, failed or cancelled. A suggestion's previews render as any clip's do: whether a person took it
 * is its suggestion's.
 */
export type ClipStatus = 'SUGGESTED' | 'DRAFT' | 'QUEUED' | 'RENDERING' | 'READY' | 'FAILED' | 'CANCELLED'

/** A preview, half the size at 15 fps, to look at; or the final, full size at 30 fps */
export type ClipQuality = 'PREVIEW' | 'FINAL'

/** What a render's checks found: something to fix, or only to know */
export type ClipCheckSeverity = 'ISSUE' | 'NOTE'

export const CLIP_STYLES: ClipStyle[] = ['CHILL', 'BOLD']
export const CLIP_FORMATS: ClipFormat[] = ['VERTICAL', 'SQUARE']

/** At most this long, all its pieces together, as MetaOS takes them */
export const MAX_CLIP_SECONDS = 180

/** A piece of the source video, in its seconds */
export interface ClipPiece {
  start: number
  end: number
}

/** BOLD's sticker: its text, shown when [word] is said, else from the start */
export interface ClipSticker {
  text: string
  word: string | null
}

/** Who's on screen from..to (the source's seconds), rather than whoever speaks: a person, or a transcript's speaker */
export interface ClipWho {
  from: number
  to: number
  person: { id: string, name: string } | null
  speaker: string | null
}

/** How a word heard is written in the captions, e.g. gams as GaMS */
export interface ClipFix {
  word: string
  replacement: string
}

export interface ClipSpec {
  pieces: ClipPiece[]
  // Pauses longer than this many seconds are cut out; null keeps them
  tight: number | null
  style: ClipStyle
  formats: ClipFormat[]
  headline: string | null
  sticker: ClipSticker | null
  // A speaker's label or a person's ID kept on screen throughout; null: whoever speaks
  focus: string | null
  who: ClipWho[]
  fixes: ClipFix[]
  endCard: boolean
}

/** A word of what's said in a clip's pieces, in the source's seconds, with the spelling fixes */
export interface ClipWord {
  start: number
  end: number
  text: string
  speaker: string | null
}

/** The latest preview of one of a clip's formats, its links signed for an hour */
export interface ClipPreview {
  format: ClipFormat
  width: number
  height: number
  // Bytes
  size: number
  url: string | null
  // A frame a second, in one picture
  gridUrl: string | null
  coverUrl: string | null
}

/** Something a render's checks found, at a time in the clip (seconds), in one of its formats or all */
export interface ClipCheck {
  format: ClipFormat | null
  kind: string
  severity: ClipCheckSeverity
  at: number | null
  message: string
}

/** A final, one of the episode's video files (kind CLIP), one a format */
export interface ClipFinal {
  id: string
  kind: MediaKind
  name: string
  size: number
  uploadedAt: string
  clipFormat: ClipFormat | null
  info: { duration: number | null, width: number | null, height: number | null }
}

/** The clip's episode, with its videos on YouTube and its files' uploads there, which say what YouTube has of the finals */
export interface ClipEpisode {
  id: string
  code: string | null
  title: string
  youtubeVideos: YouTubeVideo[]
  youtubeUploads: YouTubeUpload[]
}

export interface Clip {
  id: string
  // Null once the episode is deleted
  episode: ClipEpisode | null
  mediaId: string
  mediaName: string
  transcriptId: string | null
  title: string
  status: ClipStatus
  // What's rendering, or was rendered last
  quality: ClipQuality | null
  // While it's QUEUED, its place in line, 1 next
  queued: number | null
  // While it's RENDERING, how far, by tens
  percent: number | null
  error: string | null
  spec: ClipSpec
  // Seconds, once rendered: its pieces' length without the pauses cut out
  duration: number | null
  previews: ClipPreview[]
  finals: ClipFinal[]
  checks: ClipCheck[]
  // Why an agent suggested it, where one did; null for one a person made
  suggestion: ClipSuggestion | null
  createdBy: string
  createdAt: string
  updatedAt: string
}

/** Why an agent suggested a clip: the run that found it, its rank there (1 the best), why and its score; and whether a person took it */
export interface ClipSuggestion {
  runId: string
  rank: number
  reason: string
  // 0 to 100
  score: number | null
  accepted: boolean
  acceptedAt: string | null
}

const SPEC_FIELDS = 'pieces { start end } tight style formats headline sticker { text word } focus '
  + 'who { from to person { id name } speaker } fixes { word replacement } endCard'

export const CLIP_FIELDS = 'id mediaId mediaName transcriptId title status quality queued percent error duration createdBy createdAt updatedAt '
  + `episode { id code title ${YOUTUBE_FIELDS} } spec { ${SPEC_FIELDS} } `
  + 'previews { format width height size url gridUrl coverUrl } '
  + 'finals { id kind name size uploadedAt clipFormat info { duration width height } } '
  + 'checks { format kind severity at message } '
  + 'suggestion { runId rank reason score accepted acceptedAt }'

/** The latest clips, or an episode's (by its ID), the latest first */
export const CLIPS = `query ($episode: ID) { clips(episode: $episode, limit: 200) { ${CLIP_FIELDS} } }`

/** A clip's speakers, for who's kept on screen: those in its words, and their names in its transcript */
export const CLIP_SPEAKERS = 'query ($id: ID!) { clip(id: $id) { id words { speaker } } }'
export const TRANSCRIPT_SPEAKERS = 'query ($id: ID!) { transcript(id: $id) { id speakers { label name } } }'

/** An episode's video files to make a clip of, and whether it has transcripts, by its code or ID */
export const CLIP_EPISODE = 'query ($ref: String!) { episode(ref: $ref) { id code title '
  + 'media { id name kind info { duration width height } } transcripts { mediaId } } }'

export const CREATE_CLIP = 'mutation ($episode: String!, $media: ID, $spec: ClipSpecInput!) '
  + `{ clip: createClip(episode: $episode, media: $media, spec: $spec, render: true) { ${CLIP_FIELDS} } }`

export const UPDATE_CLIP = 'mutation ($id: ID!, $title: String, $spec: ClipSpecInput) '
  + `{ clip: updateClip(id: $id, title: $title, spec: $spec) { ${CLIP_FIELDS} } }`

export const RENDER_CLIP = 'mutation ($id: ID!, $final: Boolean!) '
  + `{ clip: renderClip(id: $id, final: $final) { ${CLIP_FIELDS} } }`

export const CANCEL_CLIP = `mutation ($id: ID!) { clip: cancelClip(id: $id) { ${CLIP_FIELDS} } }`

export const REMOVE_CLIP = 'mutation ($id: ID!) { removeClip(id: $id) }'

export const ACCEPT_CLIP = `mutation ($id: ID!) { clip: acceptClip(id: $id) { ${CLIP_FIELDS} } }`

/**
 * Where a run that finds moments is: waiting for its turn among MetaOS's agents, getting the episode's video and its
 * transcript first, the agent reading it; then done, failed or cancelled
 */
export type ClipSuggestionStatus = 'QUEUED' | 'PREPARING' | 'RUNNING' | 'DONE' | 'FAILED' | 'CANCELLED'

/** An agent reading one of an episode's videos' transcript for moments to clip, which it keeps as suggested clips */
export interface ClipSuggestionRun {
  id: string
  // Null once it's deleted
  episode: { id: string, code: string | null, title: string } | null
  // The video it reads, once it's known: none while the episode has none yet
  mediaId: string | null
  mediaName: string | null
  status: ClipSuggestionStatus
  // While QUEUED, its place in line among the agents, 1 next
  queued: number | null
  count: number
  notes: string | null
  // How many moments it kept, once it's DONE
  found: number | null
  error: string | null
  requestedBy: string | null
  createdAt: string
  finishedAt: string | null
}

const RUN_FIELDS = 'id episode { id code title } mediaId mediaName status queued count notes found error requestedBy createdAt finishedAt'

/** The latest runs, or an episode's (by its ID), the latest first */
export const CLIP_SUGGESTION_RUNS = `query ($episode: ID) { clipSuggestionRuns(episode: $episode, limit: 20) { ${RUN_FIELDS} } }`

export const SUGGEST_CLIPS = 'mutation ($episode: String!, $media: ID, $count: Int, $notes: String) '
  + `{ run: suggestClips(episode: $episode, media: $media, count: $count, notes: $notes) { ${RUN_FIELDS} } }`

export const CANCEL_CLIP_SUGGESTIONS = `mutation ($id: ID!) { run: cancelClipSuggestions(id: $id) { ${RUN_FIELDS} } }`

/** How many moments a run keeps, as MetaOS takes it, and by default */
export const MAX_MOMENTS = 10
export const DEFAULT_MOMENTS = 5

/** Whether an agent suggested it and nobody has accepted or dismissed it yet */
export function isSuggestion(clip: Pick<Clip, 'suggestion'>) {
  return !!clip.suggestion && !clip.suggestion.accepted
}

/** The suggestions, the latest run's first, each run's by rank; and the other clips */
export function splitSuggested<T extends Pick<Clip, 'suggestion' | 'createdAt'>>(clips: T[]) {
  const suggested = clips.filter(isSuggestion)
  // A run's at once, so a run is as late as its latest
  const latest = new Map<string, string>()
  for (const clip of suggested) {
    const run = clip.suggestion!.runId
    if ((latest.get(run) ?? '') < clip.createdAt) latest.set(run, clip.createdAt)
  }
  suggested.sort((a, b) => latest.get(b.suggestion!.runId)!.localeCompare(latest.get(a.suggestion!.runId)!)
    || a.suggestion!.runId.localeCompare(b.suggestion!.runId) || a.suggestion!.rank - b.suggestion!.rank)
  return { suggested, rest: clips.filter((clip) => !isSuggestion(clip)) }
}

/** Why it's suggested, in a line: its rank and score, e.g. Pick 1 · 92/100 */
export function suggestionLine(suggestion: Pick<ClipSuggestion, 'rank' | 'score'>, t: Translate) {
  return [t('clips.suggested.rank', { rank: suggestion.rank }), suggestion.score != null ? `${suggestion.score}/100` : null]
    .filter(Boolean).join(' · ')
}

const RUN_ON: ClipSuggestionStatus[] = ['QUEUED', 'PREPARING', 'RUNNING']

/** Whether it's finding moments, or getting ready to, or waiting its turn */
export function isRunOn(run: Pick<ClipSuggestionRun, 'status'>) {
  return RUN_ON.includes(run.status)
}

/**
 * The runs a list shows, the latest first: those on, and the latest that ended, when it failed or found nothing that
 * holds up, to say so; those that found moments are their suggestions, and one cancelled was meant to be
 */
export function runsShown<T extends Pick<ClipSuggestionRun, 'status' | 'found' | 'createdAt'>>(runs: T[]) {
  const sorted = [...runs].sort((a, b) => b.createdAt.localeCompare(a.createdAt))
  const latest = sorted.find((run) => !isRunOn(run))
  const unlucky = latest && (latest.status === 'FAILED' || (latest.status === 'DONE' && !latest.found))
  return sorted.filter((run) => isRunOn(run) || (unlucky && run === latest))
}

/** Where a run is, as people say it, e.g. Finding moments…, 2nd in line, Found no moments */
export function runText(run: Pick<ClipSuggestionRun, 'status' | 'queued' | 'found'>, t: Translate, dateLocale: DateLocale) {
  switch (run.status) {
    case 'QUEUED':
      if (run.queued === 1) return t('clips.runs.next')
      return run.queued ? t('clips.runs.inLine', { place: ordinal(run.queued, dateLocale) }) : t('clips.runs.waiting')
    case 'PREPARING':
      return t('clips.runs.preparing')
    case 'RUNNING':
      return t('clips.runs.running')
    case 'DONE':
      return run.found ? t('clips.runs.found', { n: run.found }, run.found) : t('clips.runs.foundNone')
    case 'FAILED':
      return t('clips.runs.failed')
    case 'CANCELLED':
      return t('clips.runs.cancelled')
  }
}

/** An episode's video file, as a clip is made of one */
export interface EpisodeVideo {
  id: string
  name: string
  kind: MediaKind
  info: { duration: number | null, width: number | null, height: number | null }
}

/** An episode's files and transcripts, for making a clip of it */
export interface ClipEpisodeFiles {
  id: string
  code: string | null
  title: string
  media: EpisodeVideo[]
  transcripts: { mediaId: string }[]
}

/** The video files a clip can be made of: the full video first, then the bonuses; not clips */
export function videoFiles(media: EpisodeVideo[]): EpisodeVideo[] {
  return [...media.filter((file) => file.kind === 'FULL_VIDEO'), ...media.filter((file) => file.kind === 'BONUS_VIDEO')]
}

const ON: ClipStatus[] = ['QUEUED', 'RENDERING']

/** Whether it's being rendered, or waiting for its turn */
export function isOn(clip: Pick<Clip, 'status'>) {
  return ON.includes(clip.status)
}

/** A time in a video, e.g. 12:30 or 1:02:05 */
export const formatTime = formatDuration

/**
 * A time as typed: seconds (750, 750.5), m:ss (12:30) or h:mm:ss (1:02:05), a fraction of a second after a point; null
 * when it isn't one
 */
export function parseTime(text: string): number | null {
  const match = /^(\d+)(?::(\d{1,2}))?(?::(\d{1,2}))?(\.\d+)?$/.exec(text.trim())
  if (!match) return null
  const [, first, second, third, fraction] = match
  const parts = [first, second, third].filter((part): part is string => part !== undefined).map(Number)
  if (parts.slice(1).some((part) => part > 59)) return null
  const whole = parts.reduce((total, part) => total * 60 + part, 0)
  return whole + (fraction ? Number(fraction) : 0)
}

/** How long pieces are together, in seconds */
export function piecesLength(pieces: ClipPiece[]) {
  return pieces.reduce((total, piece) => total + (piece.end - piece.start), 0)
}

/** A clip's pieces as they're typed and shown, e.g. 12:30–13:05, 14:10–14:40 */
export function formatRange(pieces: ClipPiece[]) {
  return pieces.map((piece) => `${formatTime(piece.start)}–${formatTime(piece.end)}`).join(', ')
}

export type ParsedRange = { pieces: ClipPiece[], error: null } | { pieces: null, error: string }

/**
 * The pieces of a range as typed, e.g. 12:30-13:05, or several apart by commas, e.g. 12:30-13:05, 14:10-14:40, in order
 * and not overlapping, at most MAX_CLIP_SECONDS together and within the video's [duration] where it's known; else why
 * not, in the page's language
 */
export function parseRange(text: string, t: Translate, duration?: number | null): ParsedRange {
  const refused = (key: string, params: Record<string, unknown> = {}): ParsedRange => ({ pieces: null, error: t(key, params) })
  const typed = text.replace(/[‐-―−]/g, '-').replace(/\s*-\s*/g, '-').split(/[\s,;]+/).filter(Boolean)
  if (!typed.length) return refused('clips.range.empty')
  const pieces: ClipPiece[] = []
  for (const piece of typed) {
    const times = piece.split('-')
    const [start, end] = times.map(parseTime)
    if (times.length !== 2 || start == null || end == null) return refused('clips.range.invalid', { piece })
    if (end <= start) return refused('clips.range.backwards', { piece })
    const before = pieces.at(-1)
    if (before && start < before.end) return refused('clips.range.order')
    if (duration && end > duration) return refused('clips.range.beyond', { piece, length: formatTime(duration) })
    pieces.push({ start, end })
  }
  const length = piecesLength(pieces)
  if (length > MAX_CLIP_SECONDS) {
    return refused('clips.range.tooLong', { length: formatTime(length), max: formatTime(MAX_CLIP_SECONDS) })
  }
  return { pieces, error: null }
}

/** How long a clip is: as rendered, without its pauses, else its pieces together */
export function clipLength(clip: Pick<Clip, 'duration' | 'spec'>) {
  return clip.duration ?? piecesLength(clip.spec.pieces)
}

/** A format's name, e.g. Vertical 9:16 */
export const formatName = (format: ClipFormat, t: Translate) => t(`clips.format.${format}`)

/** A style's name, e.g. Bold */
export const styleName = (style: ClipStyle, t: Translate) => t(`clips.style.${style}`)

/** Where a clip is, as people say it, e.g. 2nd in line, Rendering the preview · 40%, Final ready */
export function statusText(clip: Pick<Clip, 'status' | 'quality' | 'queued' | 'percent'>, t: Translate, dateLocale: DateLocale) {
  const final = clip.quality === 'FINAL'
  switch (clip.status) {
    case 'SUGGESTED':
      return t('clips.status.suggested')
    case 'DRAFT':
      return t('clips.status.draft')
    case 'QUEUED':
      if (clip.queued === 1) return t('clips.status.next')
      return clip.queued ? t('clips.status.inLine', { place: ordinal(clip.queued, dateLocale) }) : t('clips.status.waiting')
    case 'RENDERING':
      return clip.percent != null
        ? t(final ? 'clips.status.renderingFinalPercent' : 'clips.status.renderingPercent', { percent: clip.percent })
        : t(final ? 'clips.status.renderingFinal' : 'clips.status.rendering')
    case 'READY':
      return t(final ? 'clips.status.finalReady' : 'clips.status.ready')
    case 'FAILED':
      return t(final ? 'clips.status.finalFailed' : 'clips.status.failed')
    case 'CANCELLED':
      return t('clips.status.cancelled')
  }
}

/** What a clip is, in a line: how long, its style and formats, e.g. 0:42 · Bold · Vertical 9:16, Square 1:1 */
export function clipLine(clip: Pick<Clip, 'duration' | 'spec'>, t: Translate) {
  return [
    formatTime(clipLength(clip)),
    styleName(clip.spec.style, t),
    clip.spec.formats.map((format) => formatName(format, t)).join(', '),
  ].join(' · ')
}

/** The issues a render's checks found, first in the clip first, then those in no place in it */
export function issues(checks: ClipCheck[]) {
  return byTime(checks.filter((check) => check.severity === 'ISSUE'))
}

/** What the checks found, the issues first, each by when in the clip */
export function sortedChecks(checks: ClipCheck[]) {
  const rank = (check: ClipCheck) => (check.severity === 'ISSUE' ? 0 : 1)
  return byTime(checks).sort((a, b) => rank(a) - rank(b))
}

const byTime = (checks: ClipCheck[]) => [...checks].sort((a, b) => (a.at ?? Infinity) - (b.at ?? Infinity))

/** One check, as a line: when in the clip, in which format, and what, e.g. 0:12 · Vertical 9:16 · A face is under the headline */
export function checkText(check: ClipCheck, t: Translate) {
  return [check.at != null ? formatTime(check.at) : null, check.format ? formatName(check.format, t) : null, check.message]
    .filter(Boolean).join(' · ')
}

/**
 * What a clip's checks found, in a line, once it's rendered: No issues, or how many issues and notes, e.g. 2 issues ·
 * 1 note; null before it's rendered, as there's nothing checked
 */
export function checksLine(clip: Pick<Clip, 'checks' | 'previews'>, t: Translate): string | null {
  if (!clip.previews.length) return null
  const found = clip.checks.filter((check) => check.severity === 'ISSUE').length
  const notes = clip.checks.length - found
  if (!found && !notes) return t('clips.checks.clean')
  return [
    found ? t('clips.checks.issues', { n: found }, found) : t('clips.checks.noIssues'),
    notes ? t('clips.checks.notes', { n: notes }, notes) : null,
  ].filter(Boolean).join(' · ')
}

/** Those on, rendering first, then first in line first; and the rest, the latest first */
export function split<T extends Pick<Clip, 'status' | 'queued' | 'createdAt'>>(clips: T[]) {
  const rank = (clip: T) => (clip.status === 'QUEUED' ? 1 : 0)
  const on = clips.filter(isOn).sort((a, b) =>
    rank(a) - rank(b) || (a.queued ?? Infinity) - (b.queued ?? Infinity) || a.createdAt.localeCompare(b.createdAt))
  const rest = clips.filter((clip) => !isOn(clip)).sort((a, b) => b.createdAt.localeCompare(a.createdAt))
  return { on, rest }
}

/** Which clips the Clips page shows by where they are, as its address says, e.g. ?status=failed */
export type StatusFilter = 'all' | 'on' | 'ready' | 'draft' | 'suggested' | 'failed' | 'cancelled'
export const STATUS_FILTERS: StatusFilter[] = ['all', 'on', 'ready', 'draft', 'suggested', 'failed', 'cancelled']

/** And by style, e.g. ?style=bold */
export type StyleFilter = 'all' | 'chill' | 'bold'
export const STYLE_FILTERS: StyleFilter[] = ['all', 'chill', 'bold']

export function inStatus(clip: Pick<Clip, 'status' | 'suggestion'>, which: StatusFilter) {
  if (which === 'all') return true
  if (which === 'on') return isOn(clip)
  // An agent's suggestion is one until it's accepted, whatever its preview's status
  if (which === 'suggested') return isSuggestion(clip)
  return clip.status === which.toUpperCase()
}

export function inStyle(clip: Pick<Clip, 'spec'>, which: StyleFilter) {
  return which === 'all' || clip.spec.style === which.toUpperCase()
}

/** What a clip is found by: its episode's code and title, its title and headline, and its video's name */
export function clipText(clip: Pick<Clip, 'episode' | 'title' | 'spec' | 'mediaName'>) {
  return [clip.episode?.code, clip.episode?.title, clip.title, clip.spec.headline, clip.mediaName].filter(Boolean).join(' ')
}

/** The clips a page's filters leave */
export function filterClips<T extends Pick<Clip, 'status' | 'suggestion' | 'spec' | 'episode' | 'title' | 'mediaName'>>(
  clips: T[], filters: { status: StatusFilter, style: StyleFilter, find: string },
) {
  return clips.filter((clip) => inStatus(clip, filters.status) && inStyle(clip, filters.style) && matches(clipText(clip), filters.find))
}

/** A final's videos on YouTube: those MetaOS sent there from it */
export function finalOnYouTube(final: Pick<ClipFinal, 'id'>, episode: Pick<ClipEpisode, 'youtubeVideos'> | null) {
  return episode?.youtubeVideos.filter((video) => video.mediaId === final.id) ?? []
}

/** Whether any of a clip's finals is on YouTube */
export function onYouTube(clip: Pick<Clip, 'finals' | 'episode'>) {
  return clip.finals.some((final) => finalOnYouTube(final, clip.episode).length > 0)
}

/**
 * An episode's clips, in a line: how many, how many an agent suggested that wait for a person, and how many are on
 * YouTube, e.g. 3 clips · 5 suggestions · 1 on YouTube
 */
export function episodeClipsLine(clips: Pick<Clip, 'finals' | 'episode' | 'status' | 'suggestion'>[], t: Translate) {
  if (!clips.length) return t('clips.episode.none')
  const made = clips.filter((clip) => !isSuggestion(clip)).length
  const suggested = clips.length - made
  const sent = clips.filter(onYouTube).length
  const on = clips.filter(isOn).length
  return [
    made ? t('clips.count', { n: made }, made) : null,
    suggested ? t('clips.suggested.count', { n: suggested }, suggested) : null,
    sent ? t('clips.episode.onYouTube', { n: sent }, sent) : null,
    on ? t('clips.episode.rendering', { n: on }, on) : null,
  ].filter(Boolean).join(' · ')
}

/** A final, in a line: its format, size in pixels, length and how big it is, e.g. Vertical 9:16 · 1080 × 1920 · 0:42 · 18 MB */
export function finalLine(final: ClipFinal, t: Translate, dateLocale: DateLocale) {
  const { width, height, duration } = final.info
  return [
    final.clipFormat ? formatName(final.clipFormat, t) : null,
    width && height ? `${width} × ${height}` : null,
    duration ? formatTime(duration) : null,
    formatSize(final.size, dateLocale),
  ].filter(Boolean).join(' · ')
}

/** A clip's previews in its formats' order, those with a video to play */
export function playable(clip: Pick<Clip, 'previews' | 'spec'>) {
  const order = (preview: ClipPreview) => {
    const at = clip.spec.formats.indexOf(preview.format)
    return at < 0 ? CLIP_FORMATS.indexOf(preview.format) + CLIP_FORMATS.length : at
  }
  return clip.previews.filter((preview) => preview.url).sort((a, b) => order(a) - order(b))
}

/** A clip's picture in a list: its first preview's cover */
export function coverOf(clip: Pick<Clip, 'previews' | 'spec'>) {
  return playable(clip)[0]?.coverUrl ?? clip.previews.find((preview) => preview.coverUrl)?.coverUrl ?? null
}

// A link MetaOS signed (Cloud Storage's V4 signature) is good till X-Goog-Date plus X-Goog-Expires seconds
const SIGNED_AT = /^(\d{4})(\d{2})(\d{2})T(\d{2})(\d{2})(\d{2})Z$/

/** Until when a signed link works, in milliseconds; null when it doesn't say */
export function signedUntil(url: string): number | null {
  try {
    const params = new URL(url).searchParams
    const at = SIGNED_AT.exec(params.get('X-Goog-Date') ?? '')
    const expires = Number(params.get('X-Goog-Expires'))
    if (!at || !expires) return null
    const [, year, month, day, hour, minute, second] = at.map(Number) as number[]
    return Date.UTC(year!, month! - 1, day!, hour!, minute!, second!) + expires * 1000
  } catch {
    return null
  }
}

// How long a link kept from before has to go on working, at least
const KEEP_FOR = 10 * 60_000

/** The link from before, when it's to the same file and works a while yet; else the new one */
function sameLink(before: string | null | undefined, now: string | null, at: number) {
  if (!before || !now || before === now) return now
  const path = (url: string) => {
    try {
      const parsed = new URL(url)
      return parsed.origin + parsed.pathname
    } catch {
      return url
    }
  }
  const until = signedUntil(before)
  return path(before) === path(now) && until != null && until - at > KEEP_FOR ? before : now
}

/**
 * The clips as loaded, with their previews' links from before where they're to the same files: MetaOS signs them anew
 * each time it's asked, and a new link would load a video that's playing again, or a cover, though nothing changed
 */
export function keepSigned<T extends Pick<Clip, 'id' | 'previews'>>(before: T[] | undefined, next: T[], at = Date.now()): T[] {
  if (!before?.length) return next
  const earlier = new Map(before.map((clip) => [clip.id, clip]))
  return next.map((clip) => {
    const was = earlier.get(clip.id)
    if (!was) return clip
    return {
      ...clip,
      previews: clip.previews.map((preview) => {
        const old = was.previews.find((each) => each.format === preview.format)
        if (!old) return preview
        return {
          ...preview,
          url: sameLink(old.url, preview.url, at),
          gridUrl: sameLink(old.gridUrl, preview.gridUrl, at),
          coverUrl: sameLink(old.coverUrl, preview.coverUrl, at),
        }
      }),
    }
  })
}

export type ParsedFixes = { fixes: ClipFix[], error: null } | { fixes: null, error: string }

// Between a word as it's heard and as it's written: =, → or ->
const FIX = /^(.+?)\s*(?:=|→|->)\s*(.+)$/

/** Spelling fixes as typed, one a line, as heard = as written, e.g. gams = GaMS; else why not, in the page's language */
export function parseFixes(text: string, t: Translate): ParsedFixes {
  const fixes: ClipFix[] = []
  for (const line of text.split('\n').map((each) => each.trim()).filter(Boolean)) {
    const match = FIX.exec(line)
    if (!match) return { fixes: null, error: t('clips.fixes.invalid', { line }) }
    fixes.push({ word: match[1]!.trim(), replacement: match[2]!.trim() })
  }
  return { fixes, error: null }
}

/** Spelling fixes as they're typed, one a line */
export function fixesText(fixes: ClipFix[]) {
  return fixes.map((fix) => `${fix.word} = ${fix.replacement}`).join('\n')
}

/** A clip's spec as MetaOS takes it (ClipSpecInput) */
export interface ClipSpecInput {
  pieces: ClipPiece[]
  tight?: number | null
  style: ClipStyle
  formats: ClipFormat[]
  headline: string | null
  sticker: ClipSticker | null
  focus: string | null
  who: { from: number, to: number, person: string | null, speaker: string | null }[]
  fixes: ClipFix[]
  endCard: boolean
}

/** A clip's spec as MetaOS takes it, with [changes]; a sticker only in BOLD, whose it is */
export function specInput(spec: ClipSpec, changes: Partial<ClipSpecInput> = {}): ClipSpecInput {
  const input: ClipSpecInput = {
    pieces: spec.pieces.map(({ start, end }) => ({ start, end })),
    tight: spec.tight,
    style: spec.style,
    formats: [...spec.formats],
    headline: spec.headline,
    sticker: spec.sticker ? { text: spec.sticker.text, word: spec.sticker.word } : null,
    focus: spec.focus,
    who: spec.who.map((who) => ({ from: who.from, to: who.to, person: who.person?.id ?? null, speaker: who.speaker })),
    fixes: spec.fixes.map(({ word, replacement }) => ({ word, replacement })),
    endCard: spec.endCard,
    ...changes,
  }
  return input.style === 'BOLD' ? input : { ...input, sticker: null }
}

/** A sticker as typed: none without text; the word it's shown at, where one's given */
export function stickerOf(text: string, word: string): ClipSticker | null {
  return text.trim() ? { text: text.trim(), word: word.trim() || null } : null
}

/** Who may be kept on screen throughout: whoever speaks, or one of the speakers in the clip, by name where they're named */
export function focusOptions(
  words: Pick<ClipWord, 'speaker'>[], speakers: { label: string, name: string | null }[], focus: string | null, t: Translate,
) {
  const labels = [...new Set(words.map((word) => word.speaker).filter((speaker): speaker is string => !!speaker))]
    .sort((a, b) => a.localeCompare(b, undefined, { numeric: true }))
  const options = [
    { value: '', title: t('clips.edit.whoeverSpeaks') },
    ...labels.map((label) => ({ value: label, title: speakers.find((s) => s.label === label)?.name ?? t('transcriptions.speaker', { label }) })),
  ]
  // Someone set otherwise, e.g. by a person's ID over MCP, stays as they are
  if (focus && !labels.includes(focus)) options.push({ value: focus, title: t('clips.edit.focusAsSet') })
  return options
}
