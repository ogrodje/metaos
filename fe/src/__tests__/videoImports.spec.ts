import { describe, expect, it } from 'vitest'
import {
  type ClipSource, fetchLine, fetchOn, type MediaImport, progressLines, sourceLine, type SourceTranscription, transcriptionLine,
  type VideoSource, working,
} from '@/videoImports'
import { t, tSl } from './i18n'

const fetch = (status: MediaImport['status'], more: Partial<MediaImport> = {}): MediaImport =>
  ({ id: 'f', source: 'PATREON', name: 'S05E09.mp4', status, queued: null, percent: null, error: null, ...more })

const transcription = (status: SourceTranscription['status'], more: Partial<SourceTranscription> = {}): SourceTranscription =>
  ({ id: 't', provider: 'soniox', status, queued: null, percent: null, error: null, ...more })

const source = (more: Partial<ClipSource> = {}): ClipSource =>
  ({ ready: false, preparing: false, missing: null, video: null, transcript: null, fetch: null, transcription: null, ...more })

describe('sources', () => {
  const dropbox: VideoSource = {
    kind: 'DROPBOX', ref: 'dropbox:1:id:2', name: 'S05E09.mp4', where: 'Artwork/Season 5/S05E09', size: 2_400_000_000, full: true,
    session: false, why: "its name has the episode's code", best: true,
  }

  it('says where a source is, how big, and whether it looks like the whole episode', () => {
    expect(sourceLine(dropbox, t, 'en-GB')).toBe('Dropbox · Artwork/Season 5/S05E09 · 2.4 GB · the whole episode')
    expect(sourceLine({ ...dropbox, session: true, full: false, size: null }, tSl, 'sl-SI'))
      .toBe('Dropbox · Artwork/Season 5/S05E09 · v mapi snemanja · ni cela epizoda')
  })

  it("doesn't repeat a Patreon post's address", () => {
    expect(sourceLine({ ...dropbox, kind: 'PATREON', where: 'https://www.patreon.com/posts/s05e09-1', size: null }, t, 'en-GB'))
      .toBe('Patreon · the whole episode')
  })

  it("says a video in Google's export is YouTube's, without its address", () => {
    const exported: VideoSource = { ...dropbox, kind: 'YOUTUBE_EXPORT', ref: 'youtube-export:aaaaaaaaaa1', where: 'https://youtu.be/aaaaaaaaaa1' }
    expect(sourceLine(exported, t, 'en-GB')).toBe("YouTube (Google's export) · 2.4 GB · the whole episode")
    expect(sourceLine(exported, tSl, 'sl-SI')).toBe('YouTube (Googlov izvoz) · 2,4 GB · cela epizoda')
    expect(fetchLine(fetch('FETCHING', { source: 'YOUTUBE_EXPORT', percent: 20 }), t)).toBe("Fetching the video from YouTube (Google's export): 20%")
  })

  it('counts the videos found in four forms in Slovenian', () => {
    expect([1, 2, 3, 5].map((n) => tSl('videoFetch.found', { n }, n))).toEqual([
      'Najden je 1 video', 'Najdena sta 2 videa', 'Najdeni so 3 videi', 'Najdenih je 5 videov',
    ])
  })
})

describe('progress', () => {
  it('says how fetching goes, from its place in line to the file it made', () => {
    expect(fetchLine(fetch('QUEUED', { queued: 2 }), t)).toBe('Fetching from Patreon: 2 in line')
    expect(fetchLine(fetch('QUEUED'), t)).toBe('Fetching from Patreon: waiting for its turn')
    expect(fetchLine(fetch('FETCHING', { percent: 40 }), t)).toBe('Fetching the video from Patreon: 40%')
    expect(fetchLine(fetch('FETCHING', { percent: 40 }), tSl)).toBe('Pridobivanje videa iz vira Patreon: 40 %')
    expect(fetchLine(fetch('PROBING'), t)).toBe('Reading S05E09.mp4…')
    expect(fetchLine(fetch('DONE'), t)).toBe('Fetched S05E09.mp4 from Patreon')
    expect(fetchLine(fetch('FAILED', { error: 'Patreon no longer has the file (410)' }), t))
      .toBe("Fetching it from Patreon didn't work: Patreon no longer has the file (410)")
  })

  it('says how transcribing goes', () => {
    expect(transcriptionLine(transcription('QUEUED', { queued: 1 }), tSl)).toBe('Prepisovanje: 1. v vrsti')
    expect(transcriptionLine(transcription('RECOGNIZING', { percent: 30 }), t)).toBe('Transcribing the video: 30%')
    expect(transcriptionLine(transcription('STARTING'), t)).toBe('Transcribing the video…')
  })

  it('shows what is on, and what ended without making it ready', () => {
    expect(progressLines(source({ fetch: fetch('FETCHING', { percent: 10 }) }), t)).toEqual(['Fetching the video from Patreon: 10%'])
    expect(progressLines(source({ fetch: fetch('FAILED', { error: 'Gone' }) }), t)).toEqual(["Fetching it from Patreon didn't work: Gone"])
    // Fetched: what's left is the transcript
    expect(progressLines(source({ video: { id: 'm', name: 'S05E09.mp4' }, fetch: fetch('DONE'), transcription: transcription('RECOGNIZING') }), t))
      .toEqual(['Transcribing the video…'])
    expect(progressLines(source({ ready: true, video: { id: 'm', name: 'S05E09.mp4' }, transcript: { id: 't' }, fetch: fetch('DONE') }), t))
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
