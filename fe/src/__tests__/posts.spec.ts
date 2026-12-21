import { describe, expect, it } from 'vitest'
import { t } from './i18n'
import { rssFeed } from '@/feed'
import { imageAllowed, renderArticle } from '@/markdown'
import { isPersonId, personPath } from '@/people'
import { changedFields, draftFields, inserted, feedPath, postDate, publishable, readingMinutes, slugOf, statusText } from '@/posts'

describe('slugOf', () => {
  it('makes an address as MetaOS does: lowercase, no diacritics, words by dashes', () => {
    expect(slugOf('Čemu služi Kotlin v praksi?')).toBe('cemu-sluzi-kotlin-v-praksi')
    expect(slugOf('Đurđica & Žan: 2026!')).toBe('durdica-zan-2026')
    expect(slugOf('   ')).toBe('')
  })
})

describe('changedFields', () => {
  const saved = { title: 'A', summary: '', body: 'x', language: 'sl' }

  it('sends only what changed, an emptied one to clear it', () => {
    expect(changedFields(saved, { ...saved })).toEqual({})
    expect(changedFields(saved, { ...saved, body: 'y', summary: 'S' })).toEqual({ body: 'y', summary: 'S' })
    expect(changedFields({ ...saved, summary: 'S' }, saved)).toEqual({ summary: '' })
  })

  it('takes a draft over what is published, as its author writes it', () => {
    const post = { title: 'Out', summary: null, body: 'out', language: 'sl' }
    expect(draftFields({ ...post, draft: null }).title).toBe('Out')
    expect(draftFields({ ...post, draft: { title: 'In', summary: 'S', body: 'in', cover: null, language: 'en', version: 2, savedAt: '' } }))
      .toEqual({ title: 'In', summary: 'S', body: 'in', language: 'en' })
  })

  it('publishes only with a title and text', () => {
    expect(publishable({ ...saved, body: '  ' })).toBe(false)
    expect(publishable(saved)).toBe(true)
  })
})

describe('inserted', () => {
  it('puts a picture on lines of its own where the cursor was', () => {
    expect(inserted('Ena.\nDva.', 4, 4, '![a](u)')).toEqual({ value: 'Ena.\n\n![a](u)\n\n\nDva.'.replace('\n\n\n', '\n\n'), cursor: 13 })
    expect(inserted('', 0, 0, '![a](u)')).toEqual({ value: '![a](u)\n\n', cursor: 7 })
    expect(inserted('Ena.\n\n', 6, 6, '![a](u)').value).toBe('Ena.\n\n![a](u)\n\n')
  })
})

describe('a post as it is told', () => {
  it('says what it is to its author', () => {
    const post = { status: 'PUBLISHED' as const, draft: null, hidden: false, archived: false }
    expect(statusText(post, t)).toBe('Published')
    expect(statusText({ ...post, draft: {} }, t)).toBe('Changes not published')
    expect(statusText({ ...post, archived: true }, t)).toBe('Archived')
    expect(statusText({ ...post, hidden: true }, t)).toBe('Hidden by the team')
    expect(statusText({ ...post, status: 'DRAFT' }, t)).toBe('Draft')
  })

  it('is dated by when it was first published', () => {
    expect(postDate({ firstPublishedAt: '2026-12-01', publishedAt: '2026-12-20', updatedAt: '2026-12-21' })).toBe('2026-12-01')
    expect(postDate({ firstPublishedAt: null, publishedAt: null, updatedAt: '2026-12-21' })).toBe('2026-12-21')
  })

  it('takes at least a minute to read, its code and pictures left out', () => {
    expect(readingMinutes('kratko')).toBe(1)
    expect(readingMinutes(Array(600).fill('beseda').join(' '))).toBe(3)
    expect(readingMinutes(`ena\n\`\`\`\n${Array(600).fill('x').join(' ')}\n\`\`\``)).toBe(1)
  })
})

describe('renderArticle', () => {
  it('keeps a paragraph to blank lines, as Markdown is written for posts', () => {
    expect(renderArticle('ena\ndva')).toBe('<p>ena\ndva</p>\n')
  })

  it('loads Ogrodje\'s pictures as they are scrolled to, and makes others links', () => {
    expect(renderArticle('![a](https://media.ogrodje.si/i.png)')).toContain('loading="lazy"')
    expect(renderArticle('![a](https://evil.example/i.png)')).toContain('<a href="https://evil.example/i.png"')
  })

  it('loads development\'s public bucket, and no one else\'s there', () => {
    expect(imageAllowed('https://storage.googleapis.com/ogrodje-metaos-public-dev/images/x/640.jpg')).toBe(true)
    expect(imageAllowed('https://storage.googleapis.com/someone-else/x.jpg')).toBe(false)
    expect(imageAllowed('https://storage.googleapis.com/ogrodje-metaos-public-dev/../someone-else/x.jpg')).toBe(false)
  })
})

describe('rssFeed', () => {
  it('has each post whole, escaped, dated as RSS dates', () => {
    const feed = rssFeed({
      title: 'Ana & co · Ogrodje', link: 'https://ogrodje.si/people/ana', self: 'https://ogrodje.si/people/ana/feed.xml', description: 'Piše',
      items: [{ title: 'A <b>', link: 'https://ogrodje.si/people/ana/a', date: '2026-12-21T10:00:00Z', summary: null, html: '<p>x]]>y</p>', language: 'sl' }],
    })
    expect(feed).toContain('<title>Ana &amp; co · Ogrodje</title>')
    expect(feed).toContain('<title>A &lt;b&gt;</title>')
    expect(feed).toContain('<pubDate>Mon, 21 Dec 2026 10:00:00 GMT</pubDate>')
    expect(feed).toContain('<content:encoded><![CDATA[<p>x]]]]><![CDATA[>y</p>]]></content:encoded>')
    expect(feed).not.toContain('<description></description>')
  })
})

describe('addresses', () => {
  const id = '88562f64-4a7b-4286-bd10-a6c6a51074fb'

  it('has everyone at their handle under /people, as episodes are at their codes, and their ID leads there', () => {
    expect(personPath({ id, handle: 'otobrglez' })).toBe('/people/otobrglez')
    expect(personPath({ id })).toBe(`/people/${id}`)
    expect(feedPath('otobrglez')).toBe('/people/otobrglez/feed.xml')
  })

  it('tells an ID from a handle, which is never as long', () => {
    expect(isPersonId(id)).toBe(true)
    expect(isPersonId(id.toUpperCase())).toBe(true)
    expect(isPersonId('otobrglez')).toBe(false)
    expect(isPersonId('a0000000-0000-4000-8000-00000000000')).toBe(false)
  })
})
