import { describe, expect, it } from 'vitest'
import {
  type ArtworkDraft, type ArtworkGeneration, askedLine, byVariant, dollars, draftableKinds, isOn, statusLine, usableAs,
} from '@/artworkDrafts'
import { t, tSl } from './i18n'

const draft = (id: string, kind: ArtworkDraft['kind'], variant: number): ArtworkDraft => ({
  id, kind, variant, text: null, width: kind === 'COVER' ? 3000 : 1920, height: kind === 'COVER' ? 3000 : 1080,
  url: `https://storage.example.com/${id}.png`, previewUrl: `https://storage.example.com/${id}-preview.jpg`, usedAs: null,
})

const generation = (change: Partial<ArtworkGeneration> = {}): ArtworkGeneration => ({
  id: 'g', kinds: ['WEB', 'THUMBNAIL', 'COVER'], variants: 2, model: 'google/gemini-nano-banana-3', note: null, status: 'DONE',
  queued: null, total: 6, made: 6, failed: 0, cost: 0.6712, error: null, requestedBy: 'Oto Brglez',
  createdAt: '2026-12-09T20:32:40Z', finishedAt: '2026-12-09T20:33:40Z', drafts: [], ...change,
})

describe('drafts of an episode\'s pictures', () => {
  it('drafts the web picture, the thumbnails it has titles for, and the cover', () => {
    expect(draftableKinds({ titleB: null, titleC: null })).toEqual(['WEB', 'THUMBNAIL', 'COVER'])
    expect(draftableKinds({ titleB: 'B', titleC: ' ' })).toEqual(['WEB', 'THUMBNAIL', 'THUMBNAIL_B', 'COVER'])
    expect(draftableKinds({ titleB: 'B', titleC: 'C' })).toEqual(['WEB', 'THUMBNAIL', 'THUMBNAIL_B', 'THUMBNAIL_C', 'COVER'])
  })

  it('groups a generation\'s drafts by variant, each as they\'re made: the web picture, the thumbnails, then the cover', () => {
    const drafts = [draft('c2', 'COVER', 2), draft('a1', 'THUMBNAIL', 1), draft('w2', 'WEB', 2), draft('c1', 'COVER', 1), draft('w1', 'WEB', 1)]
    expect(byVariant(drafts).map((row) => [row.variant, row.drafts.map((it) => it.id)])).toEqual([
      [1, ['w1', 'a1', 'c1']],
      [2, ['w2', 'c2']],
    ])
    expect(byVariant([])).toEqual([])
  })

  it('uses a 16:9 draft as any thumbnail or the web picture, its own first, and a cover only as the cover', () => {
    expect(usableAs({ kind: 'THUMBNAIL_B' })).toEqual(['THUMBNAIL_B', 'WEB', 'THUMBNAIL', 'THUMBNAIL_C'])
    expect(usableAs({ kind: 'WEB' })).toEqual(['WEB', 'THUMBNAIL', 'THUMBNAIL_B', 'THUMBNAIL_C'])
    expect(usableAs({ kind: 'COVER' })).toEqual(['COVER'])
  })

  it('says how a generation is going, in a line', () => {
    expect(statusLine(generation({ status: 'QUEUED', made: 0 }), t)).toBe('Waiting for its turn')
    expect(statusLine(generation({ status: 'QUEUED', made: 0, queued: 2 }), t)).toBe('Waiting for its turn, number 2 in line')
    expect(statusLine(generation({ status: 'GENERATING', made: 3 }), t)).toBe('Drafting: 3 of 6')
    expect(statusLine(generation({ status: 'GENERATING', made: 3, failed: 1 }), t)).toBe('Drafting: 3 of 6 · 1 failed')
    expect(statusLine(generation(), t)).toBe('6 drafts · $0.67')
    expect(statusLine(generation({ made: 1, cost: null }), t)).toBe('1 draft')
    expect(statusLine(generation({ status: 'FAILED', made: 0, cost: null }), t)).toBe('Failed')
    expect(statusLine(generation({ status: 'CANCELLED', made: 2, cost: 0.17 }), t)).toBe('Cancelled · 2 drafts · $0.17')
    // In Slovenian, by its four forms
    expect(statusLine(generation({ made: 2, cost: null }), tSl)).toBe('2 osnutka')
    expect(statusLine(generation({ made: 3, cost: null }), tSl)).toBe('3 osnutki')
    expect(statusLine(generation({ made: 6, cost: null }), tSl)).toBe('6 osnutkov')
  })

  it('says when and by whom one was asked for, in Ljubljana', () => {
    expect(askedLine(generation(), 'en-GB')).toBe('9 Dec 2026, 21:32 · Oto Brglez')
    expect(askedLine(generation({ requestedBy: null }), 'en-GB')).toBe('9 Dec 2026, 21:32')
  })

  it('knows which are on, and says dollars to the cent', () => {
    expect(['QUEUED', 'GENERATING', 'DONE', 'FAILED', 'CANCELLED'].filter((it) => isOn(it as ArtworkGeneration['status']))).toEqual(['QUEUED', 'GENERATING'])
    expect(dollars(0.6712)).toBe('$0.67')
  })
})
