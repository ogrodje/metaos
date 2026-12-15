import { describe, expect, it } from 'vitest'
import {
  checksLine, checkText, type Clip, type ClipCheck, type ClipSuggestionRun, clipLine, coverOf, episodeClipsLine, filterClips,
  finalLine, fixesText, focusOptions, formatRange, inStatus, isOn, isRunOn, isSuggestion, issues, keepSigned, onYouTube,
  parseFixes, parseRange, parseTime, playable, runsShown, runText, signedUntil, sortedChecks, specInput, split,
  splitSuggested, statusText, stickerOf, suggestionLine, videoFiles,
} from '@/clips'
import type { YouTubeVideo } from '@/youtube'
import { t, tSl } from './i18n'

function clip(status: Clip['status'], more: Partial<Clip> = {}): Clip {
  return {
    id: `${status}-${more.createdAt ?? ''}`,
    episode: { id: 'e', code: 'S05E08', title: 'Poletna vročica', youtubeVideos: [], youtubeUploads: [] },
    mediaId: 'm', mediaName: 'S05E08.mp4', transcriptId: 't', title: 'S05E08 Zakaj Kotlin', status, quality: 'PREVIEW',
    queued: null, percent: null, error: null,
    spec: {
      pieces: [{ start: 750, end: 785 }], tight: 0.45, style: 'BOLD', formats: ['VERTICAL', 'SQUARE'], headline: 'Zakaj Kotlin',
      sticker: { text: 'Vroče', word: 'kotlin' }, focus: null,
      who: [{ from: 760, to: 770, person: { id: 'p', name: 'Ana' }, speaker: null }], fixes: [{ word: 'gams', replacement: 'GaMS' }],
      endCard: true,
    },
    duration: null, previews: [], finals: [], checks: [], suggestion: null, createdBy: 'Oto', createdAt: '2026-12-04T10:00:00Z',
    updatedAt: '2026-12-04T10:00:00Z', ...more,
  }
}

const check = (severity: ClipCheck['severity'], at: number | null, more: Partial<ClipCheck> = {}): ClipCheck =>
  ({ format: null, kind: 'face', severity, at, message: `at ${at}`, ...more })

describe('ranges', () => {
  it('are times as typed: seconds, m:ss or h:mm:ss, with a fraction', () => {
    expect(parseTime('750')).toBe(750)
    expect(parseTime('12:30')).toBe(750)
    expect(parseTime(' 1:02:05 ')).toBe(3725)
    expect(parseTime('12:30.5')).toBe(750.5)
    expect(['12:61', '1:2:3:4', '', 'abc', '-5', '12:'].map(parseTime)).toEqual([null, null, null, null, null, null])
  })

  it('are pieces from–to, one or several, however the dash and the space between them is typed', () => {
    expect(parseRange('12:30-13:05', t)).toEqual({ pieces: [{ start: 750, end: 785 }], error: null })
    expect(parseRange('12:30 – 13:05, 14:10-14:40', t).pieces).toEqual([{ start: 750, end: 785 }, { start: 850, end: 880 }])
    expect(parseRange('1:02:05-1:02:40; 1:03:00-1:03:10', t).pieces).toEqual([{ start: 3725, end: 3760 }, { start: 3780, end: 3790 }])
    expect(parseRange('12:30-13:05 14:10-14:40', t).pieces).toHaveLength(2)
  })

  it("say what's wrong with them, in the page's language", () => {
    expect(parseRange('  ', t).error).toBe('Type the range, e.g. 12:30-13:05')
    expect(parseRange('12:30', t).error).toBe('“12:30” isn\'t a range: write it as 12:30-13:05')
    expect(parseRange('13:05-12:30', t).error).toBe('“13:05-12:30” ends before it starts')
    expect(parseRange('14:10-14:40, 12:30-13:05', t).error).toBe("The pieces go in order, one after another, and don't overlap")
    expect(parseRange('12:30-13:05, 13:00-13:10', t).error).toBe("The pieces go in order, one after another, and don't overlap")
    expect(parseRange('10:00-13:05', t).error).toBe("That's 3:05 in all; a clip is 3:00 at most")
    expect(parseRange('10:00-13:00', t).error).toBeNull()
    expect(parseRange('59:00-59:30', t, 3550).error).toBe('“59:00-59:30” goes past the video\'s end, 59:10')
    expect(parseRange('13:05-12:30', tSl).error).toBe('»13:05-12:30« se konča, preden se začne')
  })

  it('are written as they are typed, so they read back the same', () => {
    const pieces = [{ start: 750, end: 785 }, { start: 3725, end: 3760 }]
    expect(formatRange(pieces)).toBe('12:30–13:05, 1:02:05–1:02:40')
    expect(parseRange(formatRange(pieces), t).pieces).toEqual(pieces)
  })
})

describe('clips', () => {
  it('are on while waiting their turn or being rendered', () => {
    expect(['QUEUED', 'RENDERING'].every((s) => isOn({ status: s as Clip['status'] }))).toBe(true)
    expect(['SUGGESTED', 'DRAFT', 'READY', 'FAILED', 'CANCELLED'].some((s) => isOn({ status: s as Clip['status'] }))).toBe(false)
  })

  it('say where they are: in line, how far a preview or a final is, ready or failed', () => {
    const status = (it: Clip) => statusText(it, t, 'en-GB')
    expect(status(clip('QUEUED', { queued: 1 }))).toBe('Next in line')
    expect(status(clip('QUEUED', { queued: 3 }))).toBe('3rd in line')
    expect(status(clip('QUEUED'))).toBe('Waiting its turn')
    expect(status(clip('RENDERING', { percent: 40 }))).toBe('Rendering the preview · 40%')
    expect(status(clip('RENDERING', { quality: 'FINAL' }))).toBe('Rendering the final')
    expect(status(clip('READY'))).toBe('Preview ready')
    expect(status(clip('READY', { quality: 'FINAL' }))).toBe('Final ready')
    expect(status(clip('FAILED', { quality: 'FINAL' }))).toBe('The final failed')
    expect(status(clip('DRAFT', { quality: null }))).toBe('Draft')
    expect(statusText(clip('QUEUED', { queued: 2 }), tSl, 'sl-SI')).toBe('2. v vrsti')
    expect(statusText(clip('RENDERING', { percent: 40, quality: 'FINAL' }), tSl, 'sl-SI')).toBe('Izdelava končne različice · 40 %')
  })

  it('say how long they are, as rendered or else as their pieces, their style and formats', () => {
    expect(clipLine(clip('DRAFT'), t)).toBe('0:35 · Bold · Vertical 9:16, Square 1:1')
    expect(clipLine(clip('READY', { duration: 31.6 }), t)).toBe('0:32 · Bold · Vertical 9:16, Square 1:1')
    expect(clipLine(clip('READY', { spec: { ...clip('READY').spec, style: 'CHILL', formats: ['SQUARE'] } }), tSl))
      .toBe('0:35 · Umirjen · Kvadratna 1:1')
  })

  it('list those on, rendering first, then first in line first, and the rest the latest first', () => {
    const { on, rest } = split([
      clip('READY', { createdAt: '2026-12-04T09:00:00Z' }),
      clip('QUEUED', { queued: 2, createdAt: '2026-12-04T10:01:00Z' }),
      clip('RENDERING', { createdAt: '2026-12-04T10:05:00Z' }),
      clip('QUEUED', { queued: 1, createdAt: '2026-12-04T10:02:00Z' }),
      clip('FAILED', { createdAt: '2026-12-04T09:40:00Z' }),
    ])
    expect(on.map((each) => [each.status, each.queued])).toEqual([['RENDERING', null], ['QUEUED', 1], ['QUEUED', 2]])
    expect(rest.map((each) => each.status)).toEqual(['FAILED', 'READY'])
  })

  it('are found by status, style and what they are, whatever the case and diacritics', () => {
    const clips = [
      clip('READY'),
      clip('FAILED', { spec: { ...clip('READY').spec, style: 'CHILL', headline: 'Čas za Rust' }, title: 'Rust' }),
      clip('QUEUED', { episode: null, mediaName: 'S04E01.mp4', title: 'S04E01' }),
    ]
    const found = (filters: Partial<Parameters<typeof filterClips>[1]>) =>
      filterClips(clips, { status: 'all', style: 'all', find: '', ...filters }).map((each) => each.status)
    expect(found({ status: 'on' })).toEqual(['QUEUED'])
    expect(found({ status: 'failed' })).toEqual(['FAILED'])
    expect(found({ style: 'bold' })).toEqual(['READY', 'QUEUED'])
    expect(found({ find: 'cas rust' })).toEqual(['FAILED'])
    expect(found({ find: 'vrocica' })).toEqual(['READY', 'FAILED'])
    expect(found({ find: 's04e01' })).toEqual(['QUEUED'])
  })
})

describe('checks', () => {
  const checks = [check('NOTE', 3), check('ISSUE', 31, { format: 'VERTICAL', message: 'A face is under the headline' }), check('ISSUE', 12), check('ISSUE', null)]

  it('say nothing before a clip is rendered, then whether it is clean, or how many issues and notes', () => {
    const preview = { format: 'VERTICAL' as const, width: 540, height: 960, size: 4e6, url: 'u', gridUrl: null, coverUrl: null }
    expect(checksLine({ checks, previews: [] }, t)).toBeNull()
    expect(checksLine({ checks: [], previews: [preview] }, t)).toBe('No issues')
    expect(checksLine({ checks, previews: [preview] }, t)).toBe('3 issues · 1 note')
    expect(checksLine({ checks: [check('NOTE', 1)], previews: [preview] }, t)).toBe('No issues · 1 note')
    expect(checksLine({ checks, previews: [preview] }, tSl)).toBe('3 težave · 1 opomba')
  })

  it('list the issues by when in the clip they are, those with no time last; and the notes after them', () => {
    expect(issues(checks).map((each) => each.at)).toEqual([12, 31, null])
    expect(sortedChecks(checks).map((each) => [each.severity, each.at])).toEqual([['ISSUE', 12], ['ISSUE', 31], ['ISSUE', null], ['NOTE', 3]])
    expect(checkText(checks[1]!, t)).toBe('0:31 · Vertical 9:16 · A face is under the headline')
    expect(checkText(check('ISSUE', null, { message: 'Frozen' }), t)).toBe('Frozen')
  })
})

describe('previews', () => {
  const preview = (format: 'VERTICAL' | 'SQUARE', url: string | null, coverUrl: string | null = null) =>
    ({ format, width: 540, height: format === 'VERTICAL' ? 960 : 540, size: 4e6, url, gridUrl: null, coverUrl })

  it("play in the formats' order, those with a video only, and the first one's cover is the clip's", () => {
    const it = clip('READY', { previews: [preview('SQUARE', 's', 'square.jpg'), preview('VERTICAL', 'v', 'vertical.jpg')] })
    expect(playable(it).map((each) => each.format)).toEqual(['VERTICAL', 'SQUARE'])
    expect(coverOf(it)).toBe('vertical.jpg')
    expect(coverOf(clip('READY', { previews: [preview('VERTICAL', null, 'only.jpg')] }))).toBe('only.jpg')
    expect(coverOf(clip('DRAFT'))).toBeNull()
  })

  const signed = (path: string, at: string, expires = 3600) =>
    `https://storage.googleapis.com/ogrodje-metaos-dev/${path}?X-Goog-Algorithm=GOOG4-RSA-SHA256&X-Goog-Date=${at}&X-Goog-Expires=${expires}&X-Goog-Signature=${at}`

  it('say until when their links work', () => {
    expect(signedUntil(signed('a.mp4', '20261204T100000Z'))).toBe(Date.parse('2026-12-04T11:00:00Z'))
    expect(signedUntil('https://example.com/a.mp4')).toBeNull()
    expect(signedUntil('not a link')).toBeNull()
  })

  it('keep the links they had to the same files while they work a while yet, so a video playing goes on', () => {
    const at = Date.parse('2026-12-04T10:20:00Z')
    const before = [clip('READY', { previews: [preview('VERTICAL', signed('r1/v.mp4', '20261204T100000Z'), signed('r1/c.jpg', '20261204T100000Z'))] })]
    const again = [clip('READY', { previews: [preview('VERTICAL', signed('r1/v.mp4', '20261204T101900Z'), signed('r1/c.jpg', '20261204T101900Z'))] })]
    expect(keepSigned(before, again, at)[0]!.previews[0]).toEqual(before[0]!.previews[0])
    // A new render's are new files
    const rendered = [clip('READY', { previews: [preview('VERTICAL', signed('r2/v.mp4', '20261204T101900Z'))] })]
    expect(keepSigned(before, rendered, at)[0]!.previews[0]!.url).toBe(rendered[0]!.previews[0]!.url)
    // Nearly run out: the new ones
    expect(keepSigned(before, again, Date.parse('2026-12-04T10:55:00Z'))[0]!.previews[0]!.url).toBe(again[0]!.previews[0]!.url)
    expect(keepSigned(undefined, again, at)).toBe(again)
  })
})

describe('finals', () => {
  const video = (mediaId: string): YouTubeVideo =>
    ({ id: `v-${mediaId}`, videoId: 'x', title: 'Clip', privacy: 'PRIVATE', uploadStatus: null, url: 'u', studioUrl: 's', mediaId })
  const final = { id: 'f1', kind: 'CLIP' as const, name: 'S05E08-vertical.mp4', size: 18_400_000, uploadedAt: '2026-12-04T11:00:00Z',
    clipFormat: 'VERTICAL' as const, info: { duration: 31.6, width: 1080, height: 1920 } }

  it('say what they are, in a line', () => {
    expect(finalLine(final, t, 'en-GB')).toBe('Vertical 9:16 · 1080 × 1920 · 0:32 · 18 MB')
  })

  it("count on YouTube when a video was sent from one, and an episode's clips say so in a line", () => {
    const sent = clip('READY', { finals: [final], episode: { ...clip('READY').episode!, youtubeVideos: [video('f1')] } })
    const notSent = clip('READY', { finals: [final] })
    expect(onYouTube(sent)).toBe(true)
    expect(onYouTube(notSent)).toBe(false)
    expect(episodeClipsLine([], t)).toBe('None yet')
    expect(episodeClipsLine([sent, notSent, clip('RENDERING')], t)).toBe('3 clips · 1 on YouTube · 1 rendering')
    expect(episodeClipsLine([sent, notSent], tSl)).toBe('2 klipa · 1 na YouTubu')
    expect(episodeClipsLine([notSent, notSent, notSent, notSent, notSent], tSl)).toBe('5 klipov')
  })
})

describe('editing', () => {
  it('reads spelling fixes a line each, and writes them back so', () => {
    expect(parseFixes('gams = GaMS\n\n  jvm -> JVM \nkotlin→Kotlin', t))
      .toEqual({ fixes: [{ word: 'gams', replacement: 'GaMS' }, { word: 'jvm', replacement: 'JVM' }, { word: 'kotlin', replacement: 'Kotlin' }], error: null })
    expect(parseFixes('gams GaMS', t).error).toBe('“gams GaMS” isn\'t a spelling fix: write it as heard = as written')
    expect(fixesText([{ word: 'gams', replacement: 'GaMS' }, { word: 'jvm', replacement: 'JVM' }])).toBe('gams = GaMS\njvm = JVM')
  })

  it("sends a clip's spec as MetaOS takes it, with what changed, and a sticker only in BOLD", () => {
    const { spec } = clip('READY')
    expect(specInput(spec)).toEqual({
      pieces: [{ start: 750, end: 785 }], tight: 0.45, style: 'BOLD', formats: ['VERTICAL', 'SQUARE'], headline: 'Zakaj Kotlin',
      sticker: { text: 'Vroče', word: 'kotlin' }, focus: null, who: [{ from: 760, to: 770, person: 'p', speaker: null }],
      fixes: [{ word: 'gams', replacement: 'GaMS' }], endCard: true,
    })
    expect(specInput(spec, { style: 'CHILL', headline: null })).toMatchObject({ style: 'CHILL', headline: null, sticker: null })
    expect(stickerOf('  ', 'kotlin')).toBeNull()
    expect(stickerOf(' Vroče ', ' ')).toEqual({ text: 'Vroče', word: null })
  })

  it("offers whoever speaks, then the clip's speakers by name, and keeps someone set otherwise", () => {
    const words = [{ speaker: '2' }, { speaker: '1' }, { speaker: null }, { speaker: '2' }]
    const speakers = [{ label: '1', name: 'Oto Brglez' }, { label: '2', name: null }]
    expect(focusOptions(words, speakers, null, t)).toEqual([
      { value: '', title: 'Whoever speaks' }, { value: '1', title: 'Oto Brglez' }, { value: '2', title: 'Speaker 2' },
    ])
    expect(focusOptions([], [], 'person-id', t).map((option) => option.title)).toEqual(['Whoever speaks', 'As it was set'])
  })

  it('makes clips of video files, the full video first, not of audio or other clips', () => {
    const file = (id: string, kind: string) => ({ id, name: id, kind: kind as 'CLIP', info: { duration: null, width: null, height: null } })
    expect(videoFiles([file('b', 'BONUS_VIDEO'), file('a', 'FULL_AUDIO'), file('c', 'CLIP'), file('v', 'FULL_VIDEO')]).map((f) => f.id))
      .toEqual(['v', 'b'])
  })
})

describe('suggestions', () => {
  const suggestion = (runId: string, rank: number, more: Partial<NonNullable<Clip['suggestion']>> = {}) =>
    ({ runId, rank, reason: 'Ker je smešno.', score: 90 - rank, accepted: false, acceptedAt: null, ...more })
  const suggested = (runId: string, rank: number, createdAt: string, status: Clip['status'] = 'READY') =>
    clip(status, { id: `${runId}-${rank}`, createdAt, suggestion: suggestion(runId, rank) })

  it("are an agent's until a person accepts them, whatever their preview's status", () => {
    expect(isSuggestion(suggested('r', 1, '2026-12-04T10:00:00Z', 'QUEUED'))).toBe(true)
    expect(isSuggestion(clip('DRAFT', { suggestion: suggestion('r', 1, { accepted: true, acceptedAt: '2026-12-04T11:00:00Z' }) }))).toBe(false)
    expect(isSuggestion(clip('DRAFT'))).toBe(false)
    expect(inStatus(suggested('r', 1, '2026-12-04T10:00:00Z', 'READY'), 'suggested')).toBe(true)
    expect(inStatus(clip('SUGGESTED'), 'suggested')).toBe(false)
  })

  it("come apart from the clips, the latest run's first, each run's by rank", () => {
    const made = clip('DRAFT', { id: 'made' })
    const { suggested: found, rest } = splitSuggested([
      suggested('old', 2, '2026-12-03T10:00:01Z'), made, suggested('new', 2, '2026-12-04T10:00:01Z'),
      suggested('old', 1, '2026-12-03T10:00:00Z'), suggested('new', 1, '2026-12-04T10:00:00Z'),
    ])
    expect(found.map((each) => each.id)).toEqual(['new-1', 'new-2', 'old-1', 'old-2'])
    expect(rest.map((each) => each.id)).toEqual(['made'])
  })

  it('say their pick and score', () => {
    expect(suggestionLine({ rank: 1, score: 92 }, t)).toBe('Pick 1 · 92/100')
    expect(suggestionLine({ rank: 3, score: null }, tSl)).toBe('Izbira 3')
  })

  it("count apart in an episode's line", () => {
    expect(episodeClipsLine([clip('DRAFT'), suggested('r', 1, '2026-12-04T10:00:00Z'), suggested('r', 2, '2026-12-04T10:00:00Z')], t))
      .toBe('1 clip · 2 suggestions')
    expect(episodeClipsLine([suggested('r', 1, '2026-12-04T10:00:00Z')], tSl)).toBe('1 predlog')
  })
})

describe('runs that find moments', () => {
  const run = (status: ClipSuggestionRun['status'], createdAt: string, more: Partial<ClipSuggestionRun> = {}): ClipSuggestionRun => ({
    id: `${status}-${createdAt}`, episode: { id: 'e', code: 'S05E08', title: 'Poletna vročica' }, mediaId: 'm', mediaName: 'S05E08.mp4',
    status, queued: null, count: 5, notes: null, found: null, error: null, requestedBy: 'Oto', createdAt, finishedAt: null, ...more,
  })

  it('say where they are', () => {
    expect(runText(run('QUEUED', 'a', { queued: 1 }), t, 'en-GB')).toBe('Next in line')
    expect(runText(run('QUEUED', 'a', { queued: 3 }), t, 'en-GB')).toBe('3rd in line')
    expect(runText(run('QUEUED', 'a'), t, 'en-GB')).toBe('Waiting for an agent')
    expect(runText(run('PREPARING', 'a'), t, 'en-GB')).toBe('Fetching the video and transcribing it first')
    expect(runText(run('PREPARING', 'a'), tSl, 'sl-SI')).toBe('Najprej pridobivam video in ga prepisujem')
    expect(runText(run('RUNNING', 'a'), tSl, 'sl-SI')).toBe('Iščem trenutke …')
    expect(runText(run('DONE', 'a', { found: 5 }), t, 'en-GB')).toBe('Found 5 moments')
    expect(runText(run('DONE', 'a', { found: 2 }), tSl, 'sl-SI')).toBe('2 najdena trenutka')
    expect(runText(run('DONE', 'a', { found: 0 }), t, 'en-GB')).toBe('No moments that hold up')
    expect(runText(run('FAILED', 'a'), t, 'en-GB')).toBe("Couldn't find moments")
  })

  it("are shown while they're on, and the latest once more when it found nothing, to say why", () => {
    const on = run('RUNNING', '2026-12-04T10:00:00Z')
    const failed = run('FAILED', '2026-12-04T09:00:00Z', { error: 'The model is down' })
    const done = run('DONE', '2026-12-04T08:00:00Z', { found: 5 })
    expect(isRunOn(on)).toBe(true)
    expect(isRunOn(done)).toBe(false)
    expect(runsShown([done, failed, on])).toEqual([on, failed])
    expect(runsShown([failed, done])).toEqual([failed])
    // Done with moments, they're its suggestions; an older failure's over
    expect(runsShown([run('DONE', '2026-12-04T11:00:00Z', { found: 3 }), failed])).toEqual([])
    expect(runsShown([run('DONE', '2026-12-04T11:00:00Z', { found: 0 }), failed])).toHaveLength(1)
    expect(runsShown([run('CANCELLED', '2026-12-04T11:00:00Z'), failed])).toEqual([])
  })
})
