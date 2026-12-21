// RSS 2.0, written by hand as the calendar is (calendar.ts), for writers' feeds (server/routes/people/[handle]/feed.xml.ts)

export interface FeedItem {
  title: string
  link: string
  // When it was first published, ISO 8601
  date: string | null
  summary: string | null
  // Its text, rendered
  html: string
  language: string
}

export interface Feed {
  title: string
  // The writer's page
  link: string
  // The feed's own address
  self: string
  description: string
  items: FeedItem[]
}

function escape(text: string) {
  return text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;')
}

// HTML in CDATA, where only "]]>" would end it early
function cdata(html: string) {
  return `<![CDATA[${html.replace(/]]>/g, ']]]]><![CDATA[>')}]]>`
}

/** The feed as RSS 2.0, with each post whole in content:encoded */
export function rssFeed(feed: Feed) {
  const items = feed.items.map((item) => [
    '<item>',
    `<title>${escape(item.title)}</title>`,
    `<link>${escape(item.link)}</link>`,
    `<guid isPermaLink="true">${escape(item.link)}</guid>`,
    item.date ? `<pubDate>${new Date(item.date).toUTCString()}</pubDate>` : '',
    item.summary ? `<description>${escape(item.summary)}</description>` : '',
    `<content:encoded>${cdata(item.html)}</content:encoded>`,
    '</item>',
  ].filter(Boolean).join(''))
  return [
    '<?xml version="1.0" encoding="UTF-8"?>',
    '<rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom" xmlns:content="http://purl.org/rss/1.0/modules/content/">',
    '<channel>',
    `<title>${escape(feed.title)}</title>`,
    `<link>${escape(feed.link)}</link>`,
    `<atom:link href="${escape(feed.self)}" rel="self" type="application/rss+xml"/>`,
    `<description>${escape(feed.description)}</description>`,
    feed.items[0]?.date ? `<lastBuildDate>${new Date(feed.items[0].date).toUTCString()}</lastBuildDate>` : '',
    ...items,
    '</channel>',
    '</rss>',
  ].filter(Boolean).join('\n')
}
