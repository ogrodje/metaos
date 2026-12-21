// Writers' posts (OG-143, Posts.kt): Markdown, at /people/<handle>/<slug> once published, with a draft only their author
// sees while it's written. What the pages ask for and how they say it, without Nuxt, for the unit tests.

import type { Translate } from '@/i18n'
import { type Image, IMAGE_FIELDS } from '@/images'
import type { Votes } from '@/votes'

export type PostStatus = 'DRAFT' | 'PUBLISHED' | 'UNPUBLISHED'

export interface PostAuthor {
  id: string
  name: string
  handle: string | null
  bio: string | null
  avatar: Image | null
}

/** What its author wrote and hasn't published */
export interface PostDraft {
  title: string
  summary: string | null
  body: string
  cover: Image | null
  language: string
  // Sent back with the next save, which MetaOS refuses once another was saved meanwhile
  version: number
  savedAt: string
}

export interface Post {
  id: string
  author: PostAuthor | null
  // Where it is on the site, /people/<handle>/<slug>, under its author's page, once it's published
  path: string | null
  slug: string | null
  status: PostStatus
  title: string
  summary: string | null
  body: string
  cover: Image | null
  language: string
  publishedAt: string | null
  firstPublishedAt: string | null
  editedAt: string | null
  updatedAt: string | null
  // Its author archived it: still at its address, no longer current, taking no more votes
  archived: boolean
  archivedAt: string | null
  hidden: boolean
  hiddenReason: string | null
  draft: PostDraft | null
  mine: boolean
  votes: Votes
}

/** A post in a list: no text, no draft */
export type PostItem = Omit<Post, 'body' | 'draft' | 'hiddenReason'>

const VOTES = 'votes { score up down mine voters { name username person { id name handle } vote } }'
const AUTHOR = `author { id name handle bio avatar { ${IMAGE_FIELDS} } }`

/** A post in a list, for a query */
export const POST_ITEM_FIELDS = `
  id path slug status title summary cover { ${IMAGE_FIELDS} } language publishedAt firstPublishedAt editedAt updatedAt
  archived archivedAt hidden mine ${VOTES}
`

/** A post whole, for its page */
export const POST_FIELDS = `
  ${POST_ITEM_FIELDS} body hiddenReason ${AUTHOR}
`

/** A post as its author writes it, with its draft */
export const POST_EDIT_FIELDS = `
  ${POST_FIELDS}
  draft { title summary body cover { ${IMAGE_FIELDS} } language version savedAt }
`

/** Votes on a post, by its ID, answering with its votes as `votes` */
export const VOTE_ON_POST = `mutation ($ref: ID!, $vote: Vote!) { votes: voteOnPost(id: $ref, vote: $vote) { score up down mine voters { name username person { id name handle } vote } } }`

/** A writer's page, as anyone's is (personPath) */
export function writerPath(handle: string) {
  return `/people/${handle}`
}

/** A post's page: where it is once it's published, else nowhere but its author's editor */
export function postPath(post: Pick<Post, 'path'>) {
  return post.path
}

/** Where its author writes it */
export function editorPath(post: Pick<Post, 'id'>) {
  return `/write/${post.id}`
}

/** The writer's feed */
export function feedPath(handle: string) {
  return `/people/${handle}/feed.xml`
}

/** The day it's dated by: when it was first published, else when it was last saved */
export function postDate(post: Pick<Post, 'firstPublishedAt' | 'publishedAt' | 'updatedAt'>) {
  return post.firstPublishedAt ?? post.publishedAt ?? post.updatedAt
}

/** E.g. 21. december 2026, in the page's language, in Ljubljana */
export function postDay(iso: string | null, dateLocale: string) {
  if (!iso) return null
  return new Intl.DateTimeFormat(dateLocale, { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'Europe/Ljubljana' })
    .format(new Date(iso))
}

/** How long it takes to read, at 200 words a minute, at least a minute */
export function readingMinutes(markdown: string) {
  const words = markdown.replace(/```[\s\S]*?```/g, ' ').replace(/!\[[^\]]*]\([^)]*\)/g, ' ').split(/\s+/).filter(Boolean).length
  return Math.max(1, Math.round(words / 200))
}

/** What a post is, as its author sees it: a draft, published (with changes not yet published), archived, or taken off */
export function statusText(post: Pick<Post, 'status' | 'hidden' | 'archived'> & { draft: unknown }, t: Translate) {
  if (post.hidden) return t('posts.status.hidden')
  if (post.status === 'PUBLISHED' && post.draft) return t('posts.status.changed')
  if (post.status === 'PUBLISHED') return post.archived ? t('posts.status.archived') : t('posts.status.published')
  if (post.status === 'UNPUBLISHED') return t('posts.status.unpublished')
  return t('posts.status.draft')
}

/** The address a title would get, as MetaOS makes it (Posts.kt addressOf): lowercase, no diacritics, words by dashes */
export function slugOf(title: string) {
  return title.normalize('NFD').replace(/\p{M}/gu, '').replace(/[đĐ]/g, 'd').toLowerCase()
    .replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '').slice(0, 80).replace(/-+$/, '')
}

/** What the editor has, to tell whether it's changed since it was saved */
export interface DraftFields {
  title: string
  summary: string
  body: string
  language: string
}

export function draftFields(post: Pick<Post, 'title' | 'summary' | 'body' | 'language' | 'draft'>): DraftFields {
  const from = post.draft ?? post
  return {
    title: from.title,
    summary: from.summary ?? '',
    body: from.body,
    language: from.language,
  }
}

/** Only the fields that changed, as savePostDraft takes them: an empty one clears it, but the title and text stay */
export function changedFields(saved: DraftFields, now: DraftFields): Partial<DraftFields> {
  return Object.fromEntries((Object.keys(now) as (keyof DraftFields)[])
    .filter((key) => saved[key] !== now[key])
    .map((key) => [key, now[key]]))
}

/** Whether there's a version to publish: a title and text */
export function publishable(fields: DraftFields) {
  return fields.title.trim().length > 0 && fields.body.trim().length > 0
}

/** Puts [text] into [source] at the cursor, on lines of its own, and says where the cursor goes after it */
export function inserted(source: string, start: number, end: number, text: string) {
  const before = source.slice(0, start)
  const after = source.slice(end)
  const lead = before.length === 0 || before.endsWith('\n\n') ? '' : before.endsWith('\n') ? '\n' : '\n\n'
  const trail = after.startsWith('\n\n') ? '' : after.startsWith('\n') ? '\n' : '\n\n'
  const value = `${before}${lead}${text}${trail}${after}`
  return { value, cursor: before.length + lead.length + text.length }
}
