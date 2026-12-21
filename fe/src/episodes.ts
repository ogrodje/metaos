// Episodes as MetaOS's GraphQL API has them (src/main/resources/graphql/schema.graphqls)

import { TIME_ZONE, type DateLocale, type Translate } from '@/i18n'
import type { Comment } from '@/comments'
import type { Distribution } from '@/distribution'
import { type Image, IMAGE_FIELDS } from '@/images'
import type { MediaFile } from '@/media'
import type { YouTubeUpload, YouTubeVideo } from '@/youtube'
import type { EpisodeTranscript } from '@/transcriptions'
import type { Votes } from '@/votes'

// A candidate could be the episode's guest, until they're confirmed as one; only signed-in users get them
export type Role = 'HOST' | 'CO_HOST' | 'GUEST' | 'PRODUCER' | 'CONSULTANT' | 'DESIGNER' | 'CANDIDATE'

export type EpisodeStatus =
  | 'IDEA'
  | 'PLANNED'
  | 'SCHEDULED'
  | 'RECORDED'
  | 'IN_PRODUCTION'
  | 'READY'
  | 'EARLY_ACCESS'
  | 'PUBLISHED'
  | 'ON_HOLD'
  | 'CANCELLED'

export interface EpisodePerson {
  personId: string
  // Their address, /people/<handle>
  handle?: string | null
  name: string
  roles: Role[]
  // Only where a page asks for it, e.g. an episode's
  avatar?: Image | null
}

/** A Google Doc linked to an episode or a session; only signed-in users get them */
export interface GoogleDoc {
  fileId: string
  url: string
}

export interface Session {
  id: string
  date: string
  // What it's called, e.g. AWS Community Day Adria 2026; without one it goes by its location (sessionName)
  name: string | null
  // Where it is, e.g. the venue
  location: string | null
  // When it was called off, an instant; null while it's on. Its episodes that weren't recorded were cancelled with it.
  cancelledAt: string | null
  documents: GoogleDoc[]
  koofrFolders: KoofrFolderLink[]
  dropboxFolders: DropboxFolderLink[]
}

export interface Episode {
  id: string
  code: string | null
  title: string
  show: string | null
  // Its show's, as hex RGB
  showColor: string | null
  status: EpisodeStatus
  session: Session | null
  recordingDate: string | null
  airedDate: string | null
  youtubeUrl: string | null
  spotifyUrl: string | null
  applePodcastsUrl: string | null
  patreonUrl: string | null
  // Its audio and its bonus on Patreon, where a page asks for them (PATREON_FIELDS)
  patreonAudioUrl?: string | null
  patreonBonusUrl?: string | null
  patreonBonusAudioUrl?: string | null
  // Markdown, e.g. a sentence
  tinySummary: string | null
  // 16:9, and square, e.g. for podcast apps: where a list asks for them (LIST_PICTURE_FIELDS)
  thumbnail?: Image | null
  cover?: Image | null
  people: EpisodePerson[]
  documents: GoogleDoc[]
  koofrFolders: KoofrFolderLink[]
  dropboxFolders: DropboxFolderLink[]
}

/** A photo in a Koofr folder: its thumbnail, from MetaOS with the sign-in token, and its folder in Koofr */
export interface KoofrPhoto {
  name: string
  path: string
  thumbnail: string
  url: string
}

/** A Koofr folder shared with Ogrodje's bot: a place, by name when Koofr answers, a path in it, and where it opens */
export interface KoofrFolder {
  place: string
  placeName: string | null
  path: string
  url: string
  photos: KoofrPhoto[]
}

/** A Koofr folder as lists have it, for a link; only signed-in users get them */
export type KoofrFolderLink = Pick<KoofrFolder, 'path' | 'url'>

/**
 * A Dropbox folder in a folder shared with Ogrodje's bot: where it is now, as it's linked by its Dropbox ID, and where
 * it opens; missing once it's gone from there
 */
export interface DropboxFolder {
  place: string
  placeName: string | null
  path: string
  missing: boolean
  url: string
}

/** A Dropbox folder as lists have it, for a link; only signed-in users get them */
export type DropboxFolderLink = Pick<DropboxFolder, 'path' | 'url'>

/** A picture in a Dropbox folder, e.g. artwork: its thumbnail, from MetaOS with the sign-in token, and its folder's link */
export interface DropboxPicture {
  name: string
  path: string
  thumbnail: string
  url: string
}

/** A Dropbox folder with the first pictures in it, e.g. an episode's artwork */
export interface DropboxFolderWithPictures extends DropboxFolder {
  pictures: DropboxPicture[]
}

/** One field of a change; from and to are null when there's nothing short to show, e.g. a summary */
export interface FieldChange {
  field: string
  from: string | null
  to: string | null
}

/** What a change is to (ChangeKind in the schema) */
export type ChangeKind =
  | 'EPISODE' | 'SESSION' | 'PERSON' | 'DOCUMENT' | 'KOOFR_FOLDER' | 'DROPBOX_FOLDER' | 'COMMENT' | 'VOTE' | 'ACCOUNT' | 'MEDIA' | 'DISTRIBUTION'
  | 'ORGANISATION' | 'EVENT' | 'CLIP' | 'POST' | 'OTHER'

/** The episode, session or person a change is to, e.g. on the home page's recent activity */
export interface ChangeSubject {
  kind: 'EPISODE' | 'SESSION' | 'PERSON' | 'ORGANISATION' | 'POST'
  id: string
  // An episode's title, a session's date and place, a person's or an organisation's name, a post's title
  name: string
  code: string | null
  // A person's page, at their handle, or a post's address, once it's published (Posts.kt)
  path?: string | null
}

/** A change from the audit log, told as what happened */
export interface Change {
  at: string
  actor: string | null
  client: string | null
  tool: string | null
  kind: ChangeKind
  // The comment it's a change to, when it's one to a comment
  commentId: string | null
  // What it's a change to, among the latest changes to everything (recentChanges); not in a page's own history
  about?: ChangeSubject | null
  summary: string
  fields: FieldChange[]
}

/** A person, as an episode names who recommended it; their page is at their ID */
export interface PersonName {
  id: string
  name: string
  // Their address, /people/<handle>, where a query asks for it
  handle?: string | null
  // Where a page asks for it, e.g. the Ideas page
  avatar?: Image | null
}

/** An episode idea, as the Ideas page lists them: with when it was added, as they're listed the newest first */
export interface Idea extends Episode {
  addedDate: string
  recommendedBy: PersonName | null
  votes: Votes
}

/** An episode with everything about it, for its page */
export interface EpisodeDetails extends Episode {
  // What the title is A/B tested against
  titleB: string | null
  titleC: string | null
  // 1920 × 1080, and those that go with titles B and C, as they're tested together; and the thumbnail without its words,
  // for ogrodje.si
  thumbnail: Image | null
  thumbnailB: Image | null
  thumbnailC: Image | null
  web: Image | null
  // 3000 × 3000, e.g. for podcast apps
  cover: Image | null
  summary: string | null
  machineSummary: string | null
  addedDate: string
  recommendedBy: PersonName | null
  koofrFolders: KoofrFolder[]
  dropboxFolders: DropboxFolderWithPictures[]
  // The organisations that supported its production, by name
  supportedBy: { id: string, name: string, websiteUrl: string | null }[]
  history: Change[]
  comments: Comment[]
  // The team's votes on it as an idea, kept once it moved on; none for anyone not on the team
  votes: Votes
  // Its video and audio, and their transcripts, the latest first; none for anyone not on the team
  media: MediaFile[]
  // Its videos on Ogrodje's YouTube channel, and its files' uploads there; none for anyone not on the team
  youtubeVideos: YouTubeVideo[]
  youtubeUploads: YouTubeUpload[]
  transcripts: EpisodeTranscript[]
  // Where it went out: its links, then the posts that promote it; none for anyone not on the team
  distributions: Distribution[]
  // What it's spoken in, BCP-47: its show's language, else Slovenian
  language: string
}

/** A session with everything about it, for its page */
export interface SessionDetails extends Session {
  address: string | null
  // Why it was called off, as the team said
  cancelReason: string | null
  episodes: Episode[]
  koofrFolders: KoofrFolder[]
  dropboxFolders: DropboxFolder[]
  history: Change[]
  comments: Comment[]
}

// All the photos, as the page shows them a few at a time; their thumbnails it fetches only as they're shown
export const KOOFR_FIELDS = 'koofrFolders { place placeName path url photos { name path thumbnail url } }'
export const DROPBOX_FIELDS = 'dropboxFolders { place placeName path missing url }'
// An episode's artwork: all the pictures in its Dropbox folders
export const ARTWORK_FIELDS = 'dropboxFolders { pictures { name path thumbnail url } }'

/** The photos of an episode's or session's Koofr folders */
export function photosOf(folders: KoofrFolder[]) {
  return folders.flatMap((folder) => folder.photos)
}

/** The pictures of an episode's Dropbox folders, its artwork */
export function artworkOf(folders: DropboxFolderWithPictures[]) {
  return folders.flatMap((folder) => folder.pictures)
}
// A change's own fields, as an episode's or session's history has them and the latest changes too
export const CHANGE_FIELDS = 'at actor client tool kind commentId summary fields { field from to }'
export const HISTORY_FIELDS = `history { ${CHANGE_FIELDS} }`
// An episode's thumbnail and cover, for a list of them
export const LIST_PICTURE_FIELDS = `thumbnail { ${IMAGE_FIELDS} } cover { ${IMAGE_FIELDS} }`

/** An episode's picture in a list, a row each: its cover, which is square, or else its thumbnail, cropped to a square */
export function listPicture(episode: Pick<Episode, 'cover' | 'thumbnail'>) {
  return episode.cover ?? episode.thumbnail ?? null
}
// An episode's thumbnails, web picture and cover, from MetaOS's public bucket
export const PICTURE_FIELDS = ['thumbnail', 'thumbnailB', 'thumbnailC', 'web', 'cover'].map((kind) => `${kind} { ${IMAGE_FIELDS} }`).join(' ')

/** An episode's page: at its code, or at its ID while it has none */
export function episodePath(episode: Pick<Episode, 'id' | 'code'>) {
  return `/episodes/${encodeURIComponent(episode.code ?? episode.id)}`
}

export function sessionPath(session: Pick<Session, 'id'>) {
  return `/sessions/${session.id}`
}

/** The fields of an Episode, for a query */
export const EPISODE_FIELDS = `
  id code title show showColor status recordingDate airedDate youtubeUrl spotifyUrl applePodcastsUrl patreonUrl
  tinySummary
  session {
    id date name location cancelledAt documents { fileId url } koofrFolders { path url } dropboxFolders { path url }
  }
  people { personId handle name roles }
  documents { fileId url }
  koofrFolders { path url }
  dropboxFolders { path url }
`

// The rest of an episode's links on Patreon, beside its video (patreonUrl), while flag patreon-links is on (flags.ts)
export const PATREON_FIELDS = 'patreonAudioUrl patreonBonusUrl patreonBonusAudioUrl'

const platforms = {
  YouTube: 'youtubeUrl',
  Spotify: 'spotifyUrl',
  'Apple Podcasts': 'applePodcastsUrl',
  Patreon: 'patreonUrl',
  'Patreon audio': 'patreonAudioUrl',
  'Patreon bonus': 'patreonBonusUrl',
  'Patreon bonus audio': 'patreonBonusAudioUrl',
} as const

export type Platform = keyof typeof platforms

// Patreon's but the full episode's video, which are listed only while flag patreon-links is on
const MORE_PATREON: Platform[] = ['Patreon audio', 'Patreon bonus', 'Patreon bonus audio']

export type Linked = Partial<Pick<Episode, (typeof platforms)[Platform]>>

/** Where to watch or listen to an episode; on Patreon its video only, unless [allPatreon] */
export function links(episode: Linked, allPatreon = false) {
  return (Object.keys(platforms) as Platform[]).flatMap((platform) => {
    const url = episode[platforms[platform]]
    return url && (allPatreon || !MORE_PATREON.includes(platform)) ? [{ platform, url }] : []
  })
}

/** A role as a word in a sentence, e.g. co-host, sovoditelj (locales: episodes.role) */
export function roleName(role: Role, t: Translate) {
  return t(`episodes.role.${role}`)
}

/** A stage as a label, e.g. In production, V produkciji (locales: episodes.status) */
export function statusName(status: EpisodeStatus, t: Translate) {
  return t(`episodes.status.${status}`)
}

const RECORDED: EpisodeStatus[] = ['RECORDED', 'IN_PRODUCTION', 'READY', 'EARLY_ACCESS', 'PUBLISHED']

/** Whether an episode is recorded: its pictures, video and audio come then, and before, a missing one isn't missing yet */
export function isRecorded(status: EpisodeStatus) {
  return RECORDED.includes(status)
}

/** A part of a line that says what something has, e.g. cover; or what it's missing, e.g. no web picture */
export interface LinePart {
  text: string
  missing?: boolean
}

type Pictured = Pick<EpisodeDetails, 'status' | 'title' | 'titleB' | 'titleC' | 'thumbnail' | 'thumbnailB' | 'thumbnailC' | 'web' | 'cover'>

/**
 * What an episode's pictures are, in a line, with what's missing once it's recorded, e.g. 3 titles tested · cover ·
 * no web picture · 4 artwork files · 9 photos; its titles only when it has more than one, as they're tested
 */
export function pictureParts(episode: Pictured, artwork: number, photos: number, t: Translate): LinePart[] {
  const recorded = isRecorded(episode.status)
  const variants = [
    { letter: 'A', title: episode.title, image: episode.thumbnail },
    { letter: 'B', title: episode.titleB, image: episode.thumbnailB },
    { letter: 'C', title: episode.titleC, image: episode.thumbnailC },
  ].filter((variant) => variant.title)
  const tested = variants.length > 1
  return [
    ...(tested ? [{ text: t('episodes.pictures.titlesTested', { n: variants.length }) }] : episode.thumbnail ? [{ text: t('episodes.pictures.thumbnail') }] : []),
    ...(recorded ? variants.filter((v) => !v.image).map((v) => ({ text: tested ? t('episodes.pictures.noThumbnailOf', { letter: v.letter }) : t('episodes.pictures.noThumbnail'), missing: true })) : []),
    ...(episode.cover ? [{ text: t('episodes.pictures.cover') }] : recorded ? [{ text: t('episodes.pictures.noCover'), missing: true }] : []),
    ...(episode.web ? [{ text: t('episodes.pictures.web') }] : recorded ? [{ text: t('episodes.pictures.noWeb'), missing: true }] : []),
    ...(artwork ? [{ text: t('episodes.pictures.artwork', { n: artwork }, artwork) }] : []),
    ...(photos ? [{ text: t('episodes.pictures.photos', { n: photos }, photos) }] : []),
  ]
}

function named(episode: Pick<Episode, 'people'>, role: Role) {
  return episode.people.filter((person) => person.roles.includes(role)).map((person) => person.name)
}

/** The names of an episode's guests, whom a list of episodes names instead of everyone on it */
export function guests(episode: Pick<Episode, 'people'>) {
  return named(episode, 'GUEST')
}

/** The names of those who could be an episode's guests, e.g. an idea's */
export function candidates(episode: Pick<Episode, 'people'>) {
  return named(episode, 'CANDIDATE')
}

// Dates in the page's language (dateLocale: 22 Oct 2026, 22. okt. 2026), whatever the browser's, and in Ogrodje's time
// zone, wherever the browser is: the server renders them so too, and the browser's have to match
export { TIME_ZONE }

export function formatDate(date: string, dateLocale: DateLocale) {
  return new Date(date).toLocaleDateString(dateLocale, { dateStyle: 'medium', timeZone: TIME_ZONE })
}

const DAY = 24 * 60 * 60 * 1000

/** Days from [today] to [date], both as calendar days where the user is: 1 is tomorrow, -1 yesterday */
export function daysFrom(today: Date, date: string) {
  const [year, month, day] = date.slice(0, 10).split('-').map(Number)
  const then = Date.UTC(year!, month! - 1, day!)
  const now = Date.UTC(today.getFullYear(), today.getMonth(), today.getDate())
  return Math.round((then - now) / DAY)
}

/** How far [date] is from [today], e.g. tomorrow, in 5 days, 3 weeks ago, 4 months ago, in the page's language */
export function relativeDate(date: string, dateLocale: DateLocale, today = new Date()) {
  const relative = new Intl.RelativeTimeFormat(dateLocale, { numeric: 'auto' })
  const days = daysFrom(today, date)
  const size = Math.abs(days)
  if (size < 14) return relative.format(days, 'day')
  if (size < 60) return relative.format(Math.trunc(days / 7), 'week')
  return relative.format(Math.trunc(days / 30), 'month')
}

/** What a session goes by: its name, else its location; null when it has neither, and goes by its date */
export function sessionName(session: Pick<Session, 'name' | 'location'>) {
  return session.name ?? session.location ?? null
}

/** Where a session is, when its name doesn't say it already: its location, unless that's what it goes by */
export function sessionPlace(session: Pick<Session, 'name' | 'location'>) {
  return session.location && session.location !== sessionName(session) ? session.location : null
}

/** A session as people know it: when, and what it's called, e.g. 22 Oct 2026 · AWS Community Day Adria */
export function sessionTitle(session: Pick<Session, 'date' | 'name' | 'location'>, dateLocale: DateLocale) {
  return [formatDate(session.date, dateLocale), sessionName(session)].filter(Boolean).join(' · ')
}

/** Renames a session (or clears its name, with ''), answering with what it's called now */
export const RENAME_SESSION = 'mutation ($id: ID!, $name: String!) { session: updateSession(id: $id, name: $name) { id name location } }'

/** Calls a session off, saying why, which cancels its episodes that weren't recorded, as cancel_session does */
export const CANCEL_SESSION = 'mutation ($id: ID!, $reason: String) { session: cancelSession(id: $id, reason: $reason) { id } }'
/** Takes a session's cancellation back, which brings back the episodes it cancelled, as reinstate_session does */
export const REINSTATE_SESSION = 'mutation ($id: ID!) { session: reinstateSession(id: $id) { id } }'

/** A session's name or date, as lists label it, and that it's cancelled */
export function sessionLabel(session: Pick<Session, 'date' | 'name' | 'location' | 'cancelledAt'>, dateLocale: DateLocale, t: Translate) {
  const label = sessionName(session) ?? formatDate(session.date, dateLocale)
  return session.cancelledAt ? t('sessions.cancelledLabel', { label }) : label
}

export interface SessionGroup {
  key: string
  session: Session | null
  episodes: Episode[]
}

/**
 * Episodes by their recording session, in the order they come in. Those without one come first, together, so that
 * when they're listed without a heading they don't look like part of the session above them.
 */
export function bySession(episodes: Episode[]): SessionGroup[] {
  const groups = new Map<string, SessionGroup>()
  for (const episode of episodes) {
    const key = episode.session?.id ?? 'none'
    const group = groups.get(key) ?? { key, session: episode.session, episodes: [] }
    group.episodes.push(episode)
    groups.set(key, group)
  }
  return [...groups.values()].sort((a, b) => Number(a.session !== null) - Number(b.session !== null))
}
