import { createError, defineEventHandler, getRouterParam, sendRedirect, setHeader } from 'h3'
import { useRuntimeConfig } from 'nitropack/runtime'
import { renderArticle } from '~/markdown'
import { feedPath, postDate, writerPath } from '~/posts'
import { rssFeed } from '~/feed'

// A writer's posts as RSS (OG-143, Posts.kt), for feed readers: their current posts, the latest 20, whole, as MetaOS's
// API gives them to someone who isn't signed in; not the archived ones. A handle they had leads to the one they have;
// someone who neither writes nor wrote has none (everyone has a handle, not everyone a feed).
// Cloudflare keeps it a quarter of an hour, as the calendar.

interface Writer {
  name: string
  handle: string | null
  writer: boolean
  bio: string | null
  posts: {
    title: string
    summary: string | null
    body: string
    path: string | null
    language: string
    firstPublishedAt: string | null
    publishedAt: string | null
    updatedAt: string | null
    archived: boolean
  }[]
}

export default defineEventHandler(async (event) => {
  const handle = getRouterParam(event, 'handle') ?? ''
  const { metaosUrl, public: { siteUrl } } = useRuntimeConfig(event)
  const response = await fetch(`${metaosUrl}/graphql`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
    body: JSON.stringify({
      query: `query ($handle: String!) { personByHandle(handle: $handle) {
        name handle writer bio posts { title summary body path language firstPublishedAt publishedAt updatedAt archived }
      } }`,
      variables: { handle },
    }),
    signal: AbortSignal.timeout(10_000),
  })
  const { data, errors } = response.ok ? await response.json() as { data?: { personByHandle: Writer | null }, errors?: unknown[] } : {}
  if (!data || errors?.length) throw createError({ statusCode: 502, statusMessage: "MetaOS didn't list the posts" })
  const writer = data.personByHandle
  if (!writer?.handle || (!writer.writer && !writer.posts.length)) throw createError({ statusCode: 404, statusMessage: 'No such writer' })
  if (writer.handle !== handle) return sendRedirect(event, feedPath(writer.handle), 301)

  setHeader(event, 'content-type', 'application/rss+xml; charset=utf-8')
  if (!import.meta.dev) setHeader(event, 'cache-control', 'public, s-maxage=900, stale-while-revalidate=3600')
  return rssFeed({
    title: `${writer.name} · Ogrodje`,
    link: siteUrl + writerPath(writer.handle),
    self: siteUrl + feedPath(writer.handle),
    description: writer.bio ?? `${writer.name} na Ogrodju`,
    items: writer.posts.filter((post) => !post.archived && post.path).slice(0, 20).map((post) => ({
      title: post.title,
      link: siteUrl + post.path,
      date: postDate(post),
      summary: post.summary,
      html: renderArticle(post.body),
      language: post.language,
    })),
  })
})
