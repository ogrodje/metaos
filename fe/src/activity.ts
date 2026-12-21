// An episode's or a recording session's activity: its discussion and its history in one feed, oldest first, as on
// GitHub. One person's changes made close together read as one entry, e.g. creating an episode and adding its people.

import { type Comment, DISCORD_CLIENT } from '@/comments'
import { type Change, type ChangeSubject, type EpisodeStatus, type FieldChange, statusName } from '@/episodes'
import { type DateLocale, TIME_ZONE, type Translate } from '@/i18n'

/** How far apart one person's changes may be and still read as one entry */
export const BURST_MINUTES = 15

/**
 * A line of an entry: a field and what it became, or a change told in words (without a label). The changes' summaries
 * are History.kt's, in English, as the API has them; what this file adds to them, and the fields' names, are the page's
 * language ([t], [dateLocale]).
 */
export interface ActivityLine {
  label: string | null
  text: string
}

/** Changes one person made close together */
export interface ChangeEntry {
  type: 'changes'
  key: string
  // When the first and the last of them were made
  at: string
  until: string
  // Who made them; null for changes made outside MetaOS, e.g. by a migration
  actor: string | null
  // How, e.g. MetaOS, or MCP · create_episode, assign_person_to_episode; null outside MetaOS
  how: string | null
  headline: string
  lines: ActivityLine[]
  // How many changes of the history it stands for
  count: number
}

export interface CommentEntry {
  type: 'comment'
  key: string
  at: string
  comment: Comment
}

export type ActivityEntry = ChangeEntry | CommentEntry

/** What a feed shows: everything, only the comments, or only the changes */
export type ActivityFilter = 'all' | 'comments' | 'changes'

/**
 * The [comments] and the [changes] (both oldest first, as the API has them) as one feed, oldest first. Writing or
 * editing a comment that's shown is in its card already, so those changes are left out; deleting one isn't.
 */
export function activity(changes: Change[], comments: Comment[], t: Translate, dateLocale: DateLocale): ActivityEntry[] {
  const shown = new Set(comments.map((comment) => comment.id))
  const told = changes.filter((change) => !(change.kind === 'COMMENT' && change.commentId && shown.has(change.commentId)))
  const entries: ActivityEntry[] = [
    ...bursts(told).map((burst) => entry(burst, t, dateLocale)),
    ...comments.map((comment): CommentEntry => ({ type: 'comment', key: `comment-${comment.id}`, at: comment.createdAt, comment })),
  ]
  // Stable, so a change and a comment at the same moment keep that order
  return entries.sort((a, b) => Date.parse(a.at) - Date.parse(b.at))
}

/** The entries a filter shows */
export function filtered(entries: ActivityEntry[], filter: ActivityFilter) {
  if (filter === 'comments') return entries.filter((entry) => entry.type === 'comment')
  if (filter === 'changes') return entries.filter((entry) => entry.type === 'changes')
  return entries
}

// Consecutive changes by the same person, each within BURST_MINUTES of the one before
function bursts(changes: Change[]): Change[][] {
  const found: Change[][] = []
  for (const change of changes) {
    const burst = found.at(-1)
    const last = burst?.at(-1)
    if (burst && last && last.actor === change.actor && outside(last) === outside(change)
      && Date.parse(change.at) - Date.parse(last.at) <= BURST_MINUTES * 60_000) burst.push(change)
    else found.push([change])
  }
  return found
}

// Made without signing in to MetaOS, e.g. with psql or by a migration
function outside(change: Change) {
  return !change.actor && !change.client
}

function entry(changes: Change[], t: Translate, dateLocale: DateLocale): ChangeEntry {
  const first = changes[0]!
  const last = changes.at(-1)!
  const { headline, lines } = told(changes, t, dateLocale)
  return {
    type: 'changes', key: `changes-${first.at}`, at: first.at, until: last.at, actor: first.actor, how: how(changes),
    headline, lines, count: changes.length,
  }
}

// How they were made: on MetaOS's pages, through Iva in Discord or MCP with their tools, or through an MCP client
// without a tool's name
function how(changes: Change[]): string | null {
  const toolsOf = (of: Change[]) => [...new Set(of.flatMap((change) => (change.tool ? [change.tool] : [])))]
  const discord = changes.filter((change) => change.client === DISCORD_CLIENT)
  const others = changes.filter((change) => change.client !== DISCORD_CLIENT)
  const tools = toolsOf(others)
  const parts = [
    ...(others.some((change) => !change.tool && change.client === 'metaos-ui') ? ['MetaOS'] : []),
    ...(discord.length ? [['Discord', ...toolsOf(discord)].join(' · ')] : []),
    ...(tools.length ? [`MCP · ${tools.join(', ')}`]
      : others.some((change) => change.client && change.client !== 'metaos-ui') ? ['MCP'] : []),
  ]
  return parts.length ? parts.join(', ') : null
}

// The episode's or session's own fields, as changes to them have them
const OWN = new Set(['EPISODE', 'SESSION'])

// What the changes did: a headline, and a line for each field (what it was first and became last) and each other change
function told(changes: Change[], t: Translate, dateLocale: DateLocale): { headline: string, lines: ActivityLine[] } {
  const fields = mergedFields(changes, t)
  const others = otherSummaries(changes)
  const lines: ActivityLine[] = [...fields, ...others.map((text) => ({ label: null, text }))]
  const created = changes.find((change) => change.summary.startsWith('Created the'))
  if (created) return { headline: created.summary, lines }
  if (changes.length === 1 || (others.length === 1 && !fields.length)) {
    const headline = others.length === 1 && !fields.length ? others[0]! : changes[0]!.summary
    return { headline, lines: lines.filter((line) => line.text !== headline) }
  }
  return { headline: headlineOf(changes, others, t, dateLocale), lines }
}

// The fields of an episode and a session, by the names History.kt gives them (EPISODE_COLUMNS, SESSION_COLUMNS), as
// their messages have them (activity.fields); one it doesn't know keeps its name
const FIELDS: Record<string, string> = {
  'Code': 'code', 'Title': 'title', 'Title B': 'titleB', 'Title C': 'titleC', 'Status': 'status', 'Show': 'show',
  'Session': 'session', 'Recommended by': 'recommendedBy', 'Recording date': 'recordingDate', 'Aired': 'aired',
  'Added': 'added', 'Patreon (audio only)': 'patreonAudio', 'Patreon bonus': 'patreonBonus',
  'Patreon bonus (audio only)': 'patreonBonusAudio', 'Summary': 'summary', 'Tiny summary': 'tinySummary',
  'AI summary': 'machineSummary', 'Thumbnail': 'thumbnail', 'Thumbnail B': 'thumbnailB', 'Thumbnail C': 'thumbnailC',
  'Web picture': 'web', 'Cover': 'cover', 'Name': 'name', 'Date': 'date', 'Location': 'location', 'Address': 'address',
  'Reason': 'cancelReason',
}

function fieldName(field: string, t: Translate) {
  return FIELDS[field] ? t(`activity.fields.${FIELDS[field]}`) : field
}

const STATUSES = new Set<string>([
  'IDEA', 'PLANNED', 'SCHEDULED', 'RECORDED', 'IN_PRODUCTION', 'READY', 'EARLY_ACCESS', 'PUBLISHED', 'ON_HOLD', 'CANCELLED',
])

// A status as the history says it, e.g. in production, by its name in the page's language
function statusValue(value: string | null, t: Translate) {
  const status = value?.toUpperCase().replaceAll(' ', '_')
  return status && STATUSES.has(status) ? statusName(status as EpisodeStatus, t) : value
}

// Each field once, in the order it first changed: from what it was before the first change to what the last made it.
// A status shows each step, as an episode moves through them.
function mergedFields(changes: Change[], t: Translate): ActivityLine[] {
  const merged = new Map<string, { from: string | null, to: string | null, steps: (string | null)[] }>()
  for (const change of changes.filter((change) => OWN.has(change.kind))) {
    for (const field of change.fields) {
      const seen = merged.get(field.field)
      if (seen) {
        seen.to = field.to
        seen.steps.push(field.to)
      } else {
        merged.set(field.field, { from: field.from, to: field.to, steps: [field.from, field.to] })
      }
    }
  }
  return [...merged].flatMap(([label, { from, to, steps }]) => {
    if (from !== null && from === to) return []
    const status = label === 'Status'
    const path = steps.filter((step, i) => step !== null && step !== steps[i - 1])
    const text = status && path.length > 2
      ? path.map((step) => statusValue(step, t)).join(' → ')
      : value(status ? { field: label, from: statusValue(from, t), to: statusValue(to, t) } : { field: label, from, to }, t)
    return [{ label: fieldName(label, t), text }]
  })
}

function value(field: FieldChange, t: Translate) {
  if (field.from === null && field.to === null) return t('activity.changed')
  if (field.from === null) return field.to!
  if (field.to === null) return t('activity.removedWas', { from: field.from })
  return `${field.from} → ${field.to}`
}

// The changes told in words, but for those to the episode's or session's own fields, which are lines of their own. A
// folder linked, unlinked and linked again is linked once, and the link Dropbox makes to a folder just linked isn't
// worth a line.
function otherSummaries(changes: Change[]): string[] {
  const told = new Map<string, string>()
  changes.forEach((change, i) => {
    if (OWN.has(change.kind) && change.fields.length) return
    if (change.summary.startsWith('Changed the') && !change.fields.length) return
    if (change.kind === 'KOOFR_FOLDER' || change.kind === 'DROPBOX_FOLDER') {
      const folder = `${change.kind}:${change.summary.slice(change.summary.indexOf(' folder ') + 8)}`
      const before = told.get(folder)
      if (change.summary.startsWith('Unlinked') && before?.startsWith('Linked')) told.delete(folder)
      else if (!(change.summary.startsWith('Made a link') && before?.startsWith('Linked'))) told.set(folder, change.summary)
      return
    }
    told.set(`${i}`, change.summary)
  })
  return [...told.values()]
}

// What a burst of changes did, as one sentence: changed the episode, added 4 people and linked the Koofr folder
function headlineOf(changes: Change[], others: string[], t: Translate, dateLocale: DateLocale): string {
  const parts: string[] = []
  const own = changes.find((change) => OWN.has(change.kind) && change.fields.length)
  if (own) parts.push(own.summary)
  // People added to the episode, removed from it, or given another role on it, rather than a person's own changes
  const people = changes.filter((change) => change.kind === 'PERSON'
    && (/^(Added|Removed) /.test(change.summary) || change.summary.endsWith("'s role")))
  const added = people.filter((change) => change.summary.startsWith('Added '))
  const removed = people.filter((change) => change.summary.startsWith('Removed '))
  if (added.length) parts.push(added.length === 1 ? added[0]!.summary : t('activity.addedPeople', { n: added.length }, added.length))
  if (removed.length) {
    parts.push(removed.length === 1 ? removed[0]!.summary : t('activity.removedPeople', { n: removed.length }, removed.length))
  }
  if (people.length > added.length + removed.length) parts.push(t('activity.changedRoles'))
  const counted = new Set(people.map((change) => change.summary))
  // The same change more than once, e.g. two comments, once, with how often
  const times = new Map<string, number>()
  for (const summary of others.filter((summary) => !counted.has(summary))) times.set(summary, (times.get(summary) ?? 0) + 1)
  parts.push(...[...times].map(([summary, n]) =>
    (n === 1 ? summary : n === 2 ? t('activity.twice', { what: summary }) : t('activity.times', { what: summary, n }))))
  const more = parts.length - 2
  const said = parts.length > 3 ? [...parts.slice(0, 2), t('activity.moreChanges', { n: more }, more)] : parts
  const sentence = said.map((part, i) => (i ? part.charAt(0).toLowerCase() + part.slice(1) : part.charAt(0).toUpperCase() + part.slice(1)))
  return sentence.length ? listed(sentence, dateLocale) : t('activity.changes', { n: changes.length }, changes.length)
}

// A, B and C, in the page's language
function listed(parts: string[], dateLocale: DateLocale) {
  return new Intl.ListFormat(dateLocale, { type: 'conjunction' }).format(parts)
}

/**
 * Whether [entry] is new to whoever's looking: made since they last opened the page ([seen], null the first time, when
 * nothing is), and not by them ([me], their name as the history has it), as their own comments and changes aren't news
 */
export function isNew(entry: ActivityEntry, seen: number | null, me: string | null) {
  if (seen === null || Date.parse(entry.type === 'changes' ? entry.until : entry.at) <= seen) return false
  return entry.type === 'comment' ? !entry.comment.mine : entry.actor === null || entry.actor !== me
}

// The day, the same in every language, to tell days apart
const dayOf = (at: Date) => at.toLocaleDateString('en-GB', { dateStyle: 'medium', timeZone: TIME_ZONE })

/** When an entry was, as short as a side panel has room for: today, 15:14; yesterday, 17:32; 23 Oct; 23 Oct 2025 */
export function shortWhen(at: string, t: Translate, dateLocale: DateLocale, now = new Date()) {
  const date = new Date(at)
  const time = date.toLocaleTimeString(dateLocale, { hour: '2-digit', minute: '2-digit', timeZone: TIME_ZONE })
  const day = dayOf(date)
  if (day === dayOf(now)) return t('activity.today', { time })
  if (day === dayOf(new Date(now.getTime() - 86_400_000))) return t('activity.yesterday', { time })
  const year = (d: Date) => d.toLocaleDateString('en-GB', { year: 'numeric', timeZone: TIME_ZONE })
  return date.toLocaleDateString(dateLocale, {
    day: 'numeric', month: 'short', ...(year(date) === year(now) ? {} : { year: 'numeric' }), timeZone: TIME_ZONE,
  })
}

/** One person's changes made close together, to whatever they were to, for the home page */
export interface RecentEntry {
  key: string
  at: string
  until: string
  actor: string | null
  how: string | null
  headline: string
  // What they were to: the first few, and how many more there are
  about: ChangeSubject[]
  more: number
  count: number
}

// How many of what a burst of changes was to an entry names
const NAMED = 3

const KINDS: ChangeSubject['kind'][] = ['EPISODE', 'SESSION', 'PERSON', 'ORGANISATION', 'POST']

/**
 * The latest [changes] to everything (recentChanges, oldest first) as entries, the newest first: one person's changes
 * within BURST_MINUTES of each other are one, told as an episode's activity tells them when they're to one thing, and
 * counted by what they're to when to several, e.g. Created 28 episodes
 */
export function recentActivity(changes: Change[], t: Translate, dateLocale: DateLocale): RecentEntry[] {
  return bursts(changes).map((burst): RecentEntry => {
    const subjects = new Map<string, ChangeSubject>()
    for (const change of burst) if (change.about) subjects.set(`${change.about.kind}:${change.about.id}`, change.about)
    const about = [...subjects.values()]
    const first = burst[0]!
    return {
      key: `recent-${first.at}`, at: first.at, until: burst.at(-1)!.at, actor: first.actor, how: how(burst),
      headline: about.length > 1 ? counted(burst, about, t, dateLocale) : told(burst, t, dateLocale).headline,
      about: about.slice(0, NAMED), more: Math.max(0, about.length - NAMED), count: burst.length,
    }
  }).reverse()
}

// Created 3 episodes, or Changed 2 episodes and 1 person: a sentence of its own for one kind, as in Slovenian its words
// agree with it, else the kinds counted in a list
function counted(changes: Change[], about: ChangeSubject[], t: Translate, dateLocale: DateLocale) {
  const created = about.every((subject) =>
    changes.some((change) => change.about?.id === subject.id && change.summary.startsWith('Created the')))
  const verb = created ? 'created' : 'changed'
  const counts = KINDS.flatMap((kind) => {
    const n = about.filter((subject) => subject.kind === kind).length
    return n ? [{ kind, n }] : []
  })
  if (counts.length === 1) return t(`activity.recent.${verb}.${counts[0]!.kind}`, { n: counts[0]!.n }, counts[0]!.n)
  const list = listed(counts.map(({ kind, n }) => t(`activity.recent.count.${kind}`, { n }, n)), dateLocale)
  return t(`activity.recent.${verb}.several`, { list })
}

