import { describe, expect, it } from 'vitest'
import {
  type ClipSource, fetchLine, fetchOn, type MediaImport, progressLines, sourceLine, type SourceTranscription, transcriptionLine,
  type VideoSource, withLinks, working,
} from '@/videoImports'
import { t, tSl } from './i18n'

const fetch = (status: MediaImport['status'], more: Partial<MediaImport> = {}): MediaImport =>
  ({ id: 'f', source: 'DROPBOX', name: 'S05E09.mp4', status, exportAt: null, queued: null, percent: null, error: null, ...more })

const transcription = (status: SourceTranscription['status'], more: Partial<SourceTranscription> = {}): SourceTranscription =>
  ({ id: 't', provider: 'soniox', status, queued: null, percent: null, error: null, ...more })

const source = (more: Partial<ClipSource> = {}): ClipSource =>
  ({ ready: false, preparing: false, missing: null, video: null, transcript: null, fetch: null, transcription: null, ...more })

describe('sources', () => {
  const dropbox: VideoSource = {
    kind: 'DROPBOX', ref: 'dropbox:1:id:2', name: 'S05E09.mp4', where: 'Artwork/Season 5/S05E09', size: 2_400_000_000, full: true,
    session: false, why: "its name has the episode's code", best: true, needsExport: false,
  }

  it('says where a source is, how big, and whether it looks like the whole episode', () => {
    expect(sourceLine(dropbox, t, 'en-GB')).toBe('Dropbox · Artwork/Season 5/S05E09 · 2.4 GB · the whole episode')
    expect(sourceLine({ ...dropbox, session: true, full: false, size: null }, tSl, 'sl-SI'))
      .toBe('Dropbox · Artwork/Season 5/S05E09 · v mapi snemanja · ni cela epizoda')
  })

  it("doesn't repeat a Patreon post's address, of a fetch from before", () => {
    expect(sourceLine({ ...dropbox, kind: 'PATREON', where: 'https://www.patreon.com/posts/s05e09-1', size: null }, t, 'en-GB'))
      .toBe('Patreon · the whole episode')
  })

  it("says a video in Google's export is YouTube's, without its address", () => {
    const exported: VideoSource = { ...dropbox, kind: 'YOUTUBE_EXPORT', ref: 'youtube-export:aaaaaaaaaa1', where: 'https://youtu.be/aaaaaaaaaa1' }
    expect(sourceLine(exported, t, 'en-GB')).toBe("YouTube (Google's export) · 2.4 GB · the whole episode")
    expect(sourceLine(exported, tSl, 'sl-SI')).toBe('YouTube (Googlov izvoz) · 2,4 GB · cela epizoda')
    expect(fetchLine(fetch('FETCHING', { source: 'YOUTUBE_EXPORT', percent: 20 }), t, 'en-GB')).toBe("Fetching the video from YouTube (Google's export): 20%")
  })

  it('says a video on YouTube that no export has yet is exported first, its size not known till then', () => {
    const toExport: VideoSource = {
      ...dropbox, kind: 'YOUTUBE_EXPORT', ref: 'youtube-export:aaaaaaaaaa1', name: 'S05E09: Vres gams.mp4', size: null, needsExport: true,
    }
    expect(sourceLine(toExport, t, 'en-GB')).toBe("YouTube (Google's export) · not exported yet · the whole episode")
    expect(sourceLine(toExport, tSl, 'sl-SI')).toBe('YouTube (Googlov izvoz) · še ni izvožen · cela epizoda')
  })

  it('counts the videos found in four forms in Slovenian', () => {
    expect([1, 2, 3, 5].map((n) => tSl('videoFetch.found', { n }, n))).toEqual([
      'Najden je 1 video', 'Najdena sta 2 videa', 'Najdeni so 3 videi', 'Najdenih je 5 videov',
    ])
  })
})

describe('links', () => {
  it("shows a video's page in YouTube Studio as a link, without the punctuation after it", () => {
    expect(withLinks('YouTube: download "Ep" in YouTube Studio, https://studio.youtube.com/video/abc_1-x/edit (⋮, Download).')).toEqual([
      { text: 'YouTube: download "Ep" in YouTube Studio, ' },
      { text: 'studio.youtube.com/video/abc_1-x/edit', href: 'https://studio.youtube.com/video/abc_1-x/edit' },
      { text: ' (⋮, Download).' },
    ])
    expect(withLinks('see https://example.com/a.')).toEqual([{ text: 'see ' }, { text: 'example.com/a', href: 'https://example.com/a' }, { text: '.' }])
    expect(withLinks('no links here')).toEqual([{ text: 'no links here' }])
  })
})

describe('progress', () => {
  it('says how fetching goes, from its place in line to the file it made', () => {
    expect(fetchLine(fetch('QUEUED', { queued: 2 }), t, 'en-GB')).toBe('Fetching from Dropbox: 2 in line')
    expect(fetchLine(fetch('QUEUED'), t, 'en-GB')).toBe('Fetching from Dropbox: waiting for its turn')
    expect(fetchLine(fetch('FETCHING', { percent: 40 }), t, 'en-GB')).toBe('Fetching the video from Dropbox: 40%')
    expect(fetchLine(fetch('FETCHING', { percent: 40 }), tSl, 'sl-SI')).toBe('Pridobivanje videa iz vira Dropbox: 40 %')
    expect(fetchLine(fetch('PROBING'), t, 'en-GB')).toBe('Reading S05E09.mp4…')
    expect(fetchLine(fetch('DONE'), t, 'en-GB')).toBe('Fetched S05E09.mp4 from Dropbox')
    expect(fetchLine(fetch('FAILED', { error: 'The file is gone from Dropbox' }), t, 'en-GB'))
      .toBe("Fetching it from Dropbox didn't work: The file is gone from Dropbox")
  })

  it("says it waits for Google's export, and till when Google allows the next, in Ljubljana's time", () => {
    const exporting = fetch('EXPORTING', { source: 'YOUTUBE_EXPORT' })
    expect(fetchLine(exporting, t, 'en-GB')).toBe("Waiting for Google's export of the YouTube channel, which takes minutes to hours")
    expect(fetchLine({ ...exporting, exportAt: '2026-12-17T09:22:00Z' }, t, 'en-GB'))
      .toBe("Waiting for Google's export of the YouTube channel: Google allows one a day, and MetaOS asks for the next on 17 December at 10:22")
    expect(fetchLine({ ...exporting, exportAt: '2026-12-17T09:22:00Z' }, tSl, 'sl-SI'))
      .toBe('Čaka na Googlov izvoz kanala na YouTubu: Google dovoli en izvoz na dan, naslednji je mogoč od 17. december ob 10:22, ko ga MetaOS zahteva')
    expect(fetchOn(exporting)).toBe(true)
  })

  it('says how transcribing goes', () => {
    expect(transcriptionLine(transcription('QUEUED', { queued: 1 }), tSl)).toBe('Prepisovanje: 1. v vrsti')
    expect(transcriptionLine(transcription('RECOGNIZING', { percent: 30 }), t)).toBe('Transcribing the video: 30%')
    expect(transcriptionLine(transcription('STARTING'), t)).toBe('Transcribing the video…')
  })

  it('shows what is on, and what ended without making it ready', () => {
    expect(progressLines(source({ fetch: fetch('FETCHING', { percent: 10 }) }), t, 'en-GB')).toEqual(['Fetching the video from Dropbox: 10%'])
    expect(progressLines(source({ fetch: fetch('FAILED', { error: 'Gone' }) }), t, 'en-GB')).toEqual(["Fetching it from Dropbox didn't work: Gone"])
    // Fetched: what's left is the transcript
    expect(progressLines(source({ video: { id: 'm', name: 'S05E09.mp4' }, fetch: fetch('DONE'), transcription: transcription('RECOGNIZING') }), t, 'en-GB'))
      .toEqual(['Transcribing the video…'])
    expect(progressLines(source({ ready: true, video: { id: 'm', name: 'S05E09.mp4' }, transcript: { id: 't' }, fetch: fetch('DONE') }), t, 'en-GB'))
      .toEqual([])
  })

  it('knows when MetaOS is working on it', () => {
    expect(fetchOn(fetch('PROBING'))).toBe(true)
    expect(fetchOn(fetch('FAILED'))).toBe(false)
    expect(working(source({ preparing: true }))).toBe(true)
    expect(working(source({ transcription: transcription('QUEUED') }))).toBe(true)
    expect(working(source({ ready: true, preparing: true }))).toBe(false)
    expect(working(source({ fetch: fetch('CANCELLED') }))).toBe(false)
  })
})
