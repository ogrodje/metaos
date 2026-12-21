import { createError, defineEventHandler, setHeader } from 'h3'
import { useRuntimeConfig } from 'nitropack/runtime'
import { episodePath } from '~/episodes'
import { eventPath } from '~/events'
import { personPath } from '~/people'

// Where search engines find the pages anyone may see: the lists, every released episode and everyone on them, the
// writers' current posts and the writers, and the upcoming events, as MetaOS's API gives them to someone who isn't signed in, each in both languages, Slovenian at its
// address and English under /en, which each names as the other's (hreflang, OG-58). Kept for an hour (nuxt.config.ts).

interface Listed {
  episodes: { id: string, code: string | null, airedDate: string | null }[]
  people: { id: string, handle: string | null }[]
  events: { id: string }[]
  // Writers' posts, and so the writers, at their handles (OG-143)
  posts: { path: string | null, archived: boolean, editedAt: string | null, firstPublishedAt: string | null, author: { id: string, handle: string | null } | null }[]
}

const LISTS = ['/', '/episodes', '/people', '/dogodki', '/usage', '/zasebnost', '/vizija', '/navodila']

// A page's address in each language: Slovenian's is its own, English's under /en
const LANGUAGES = [
  { hreflang: 'sl-SI', path: (path: string) => path },
  { hreflang: 'en-GB', path: (path: string) => (path === '/' ? '/en' : `/en${path}`) },
]

// Addresses are ours, but an & would still break the XML
function escape(text: string) {
  return text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
}

export default defineEventHandler(async (event) => {
  const { metaosUrl, public: { siteUrl } } = useRuntimeConfig(event)
  const response = await fetch(`${metaosUrl}/graphql`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
    body: JSON.stringify({
      query: '{ episodes { id code airedDate } people { id handle } events { id } posts(limit: 100) { path archived editedAt firstPublishedAt author { id handle } } }',
    }),
    signal: AbortSignal.timeout(10_000),
  })
  const { data, errors } = response.ok ? await response.json() as { data?: Listed, errors?: unknown[] } : {}
  if (!data || errors?.length) throw createError({ statusCode: 502, statusMessage: "MetaOS didn't list its pages" })

  const urls = [
    ...LISTS.map((path) => ({ path, modified: null })),
    ...data.episodes.map((episode) => ({ path: episodePath(episode), modified: episode.airedDate })),
    ...[...new Map([...data.people, ...data.posts.flatMap((post) => (post.author ? [post.author] : []))]
      .map((person) => [person.id, person])).values()].map((person) => ({ path: personPath(person), modified: null })),
    // Not an archived one, which stays at its address but is no longer current
    ...data.posts.flatMap((post) => (post.path && !post.archived
      ? [{ path: post.path, modified: (post.editedAt ?? post.firstPublishedAt)?.slice(0, 10) ?? null }] : [])),
    ...data.events.map((event) => ({ path: eventPath(event), modified: null })),
  ]
  setHeader(event, 'content-type', 'application/xml; charset=utf-8')
  return [
    '<?xml version="1.0" encoding="UTF-8"?>',
    '<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9" xmlns:xhtml="http://www.w3.org/1999/xhtml">',
    ...urls.flatMap(({ path, modified }) => {
      const alternates = LANGUAGES.map((language) =>
        `<xhtml:link rel="alternate" hreflang="${language.hreflang}" href="${escape(siteUrl + language.path(path))}"/>`).join('')
      return LANGUAGES.map((language) =>
        `<url><loc>${escape(siteUrl + language.path(path))}</loc>${modified ? `<lastmod>${modified}</lastmod>` : ''}${alternates}</url>`)
    }),
    '</urlset>',
  ].join('\n')
})
