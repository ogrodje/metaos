import { describe, expect, it } from 'vitest'
import { type ExportFetch, exportBlocked, exportFetches, exportLine, usable, type YouTubeExport, type YouTubeExportState } from '@/youtubeExport'
import { t, tSl } from './i18n'

const exported = (more: Partial<YouTubeExport> = {}): YouTubeExport => ({
  id: 'e', status: 'READY', parts: 2, partsIndexed: 2, videos: 78, matched: 76, episodes: 74, error: null, note: null, usable: true,
  expired: false, requestedBy: 'ana', createdAt: '2026-12-04T09:00:00Z', exportedAt: '2026-12-04T10:30:00Z', finishedAt: '2026-12-04T10:40:00Z',
  ...more,
})

const state = (more: Partial<YouTubeExportState> = {}): YouTubeExportState => ({
  connected: true, exporting: false, latest: exported(), nextAt: '2026-12-05T09:00:00Z', missing: { fetching: [], skipped: [], started: false },
  ...more,
})

const fetch = (id: string, status: ExportFetch['status'], source: ExportFetch['source'] = 'YOUTUBE_EXPORT'): ExportFetch => ({
  id, source, name: `${id}.mp4`, status, exportAt: null, queued: null, percent: null, error: null, createdAt: '2026-12-04T11:00:00Z', episode: null,
})

describe('the export', () => {
  it('says how it is, from asked for to read', () => {
    expect(exportLine(state({ latest: null }), t, 'en-GB')).toBe("The channel's videos haven't been exported yet.")
    expect(exportLine(state({ latest: null, connected: false }), t, 'en-GB')).toContain('no token')
    expect(exportLine(state({ latest: exported({ status: 'PREPARING' }) }), t, 'en-GB')).toBe('Google is making the export, asked for on 4 December at 10:00; it takes minutes to hours')
    expect(exportLine(state({ latest: exported({ status: 'INDEXING', partsIndexed: 1 }) }), t, 'en-GB'))
      .toBe('Reading where the videos are in the export: part 2 of 2')
    expect(exportLine(state({ latest: exported({ status: 'FAILED', error: 'Google says the export failed' }) }), t, 'en-GB'))
      .toBe("The export didn't work: Google says the export failed")
    expect(exportLine(state(), t, 'en-GB')).toBe('Exported on 4 December 2026: 78 videos · 76 recognised · for 74 episodes')
    expect(exportLine(state({ latest: exported({ videos: 1, matched: 1, episodes: 1 }) }), t, 'en-GB'))
      .toBe('Exported on 4 December 2026: 1 video · 1 recognised · for 1 episode')
  })

  it('counts in four forms in Slovenian', () => {
    expect([1, 2, 3, 5].map((n) => exportLine(state({ latest: exported({ videos: n, matched: n, episodes: n }) }), tSl, 'sl-SI'))).toEqual([
      'Izvoženo 4. december 2026: 1 video · 1 prepoznan · za 1 epizodo',
      'Izvoženo 4. december 2026: 2 videa · 2 prepoznana · za 2 epizodi',
      'Izvoženo 4. december 2026: 3 videi · 3 prepoznani · za 3 epizode',
      'Izvoženo 4. december 2026: 5 videov · 5 prepoznanih · za 5 epizod',
    ])
    expect([1, 2, 3, 5].map((n) => tSl('youtubeExport.fetchMissing', { n }, n))).toEqual([
      'Pridobi 1 manjkajoči video', 'Pridobi 2 manjkajoča videa', 'Pridobi 3 manjkajoče videe', 'Pridobi 5 manjkajočih videov',
    ])
  })

  it('says why another export has to wait: one is on, or Google allows one a day', () => {
    const now = new Date('2026-12-04T12:00:00Z')
    expect(exportBlocked(state(), t, 'en-GB', now)).toBe('Google allows one a day: the next from 5 December at 10:00')
    expect(exportBlocked(state(), t, 'en-GB', new Date('2026-12-05T09:00:01Z'))).toBeNull()
    expect(exportBlocked(state({ exporting: true }), t, 'en-GB', now)).toBe('An export is on.')
    expect(exportBlocked(state({ connected: false }), t, 'en-GB', now)).toContain('no token')
    expect(exportBlocked(state({ latest: null, nextAt: null }), t, 'en-GB', now)).toBeNull()
  })

  it('is fetched from only while it is read and its links work', () => {
    expect(usable(state())).toBe(true)
    expect(usable(state({ latest: exported({ usable: false, expired: true }) }))).toBe(false)
    expect(usable(state({ latest: exported({ status: 'INDEXING' }) }))).toBe(false)
    expect(usable(state({ latest: null }))).toBe(false)
  })

  it("lists the fetches from the export, those on first, then the latest that ended", () => {
    const all = [fetch('a', 'DONE'), fetch('b', 'FETCHING'), fetch('c', 'QUEUED', 'PATREON'), fetch('d', 'FAILED'), fetch('e', 'QUEUED')]
    expect(exportFetches(all).map((one) => one.id)).toEqual(['b', 'e', 'a', 'd'])
    expect(exportFetches(all, 1).map((one) => one.id)).toEqual(['b', 'e', 'a'])
  })
})
