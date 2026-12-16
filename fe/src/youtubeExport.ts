import { type DateLocale, TIME_ZONE, type Translate } from '@/i18n'
import { fetchOn, type MediaImport } from '@/videoImports'

// Google's export of the channel's videos, their original files, which episodes' full videos are fetched from (the
// YouTube page's panel, YouTubeExportPanel.vue; YouTubeExports.kt): how the latest export is, when the next may be
// asked for, and fetching every released episode's missing video from it. With no Nuxt in it, as the unit tests load it.

export type YouTubeExportStatus = 'STARTING' | 'PREPARING' | 'INDEXING' | 'READY' | 'FAILED'

/** An export, as Google made it and MetaOS read it; never its links */
export interface YouTubeExport {
  id: string
  status: YouTubeExportStatus
  parts: number | null
  partsIndexed: number | null
  videos: number | null
  matched: number | null
  episodes: number | null
  error: string | null
  note: string | null
  usable: boolean
  expired: boolean
  requestedBy: string | null
  createdAt: string
  exportedAt: string | null
  finishedAt: string | null
}

/** An episode whose missing full video would be fetched from the export, or one that's left, and why */
export interface MissingVideo {
  code: string
  title: string
  name?: string
  why: string
  fetch?: MediaImport | null
}

export interface MissingVideos {
  fetching: MissingVideo[]
  skipped: MissingVideo[]
  started: boolean
}

/** Whether MetaOS may export the channel's videos, the latest export, and when the next may be asked for */
export interface YouTubeExportState {
  connected: boolean
  exporting: boolean
  latest: YouTubeExport | null
  nextAt: string | null
  missing: MissingVideos
}

/** A fetch of an episode's video, with its episode, as the panel lists those from the export */
export interface ExportFetch extends MediaImport {
  episode: { id: string, code: string | null, title: string } | null
  createdAt: string
}

const EXPORT_FIELDS = 'connected exporting nextAt latest { id status parts partsIndexed videos matched episodes error note usable expired '
  + 'requestedBy createdAt exportedAt finishedAt } missing { started fetching { code title name why } skipped { code title why } }'

/** The latest export, what fetching from it would do, and the fetches of episodes' videos */
export const EXPORT = `{ youtubeExport { ${EXPORT_FIELDS} } `
  + 'mediaImports(limit: 100) { id source name status exportAt queued percent error createdAt episode { id code title } } }'

export const EXPORT_VIDEOS = `mutation { exportYouTubeVideos { ${EXPORT_FIELDS} } }`

export const FETCH_MISSING = 'mutation { fetchMissingEpisodeVideos { started fetching { code title name why fetch { id status } } skipped { code title why } } }'

const time = (at: string, dateLocale: DateLocale) =>
  new Date(at).toLocaleString(dateLocale, { day: 'numeric', month: 'long', hour: '2-digit', minute: '2-digit', timeZone: TIME_ZONE })

const day = (at: string, dateLocale: DateLocale) =>
  new Date(at).toLocaleDateString(dateLocale, { day: 'numeric', month: 'long', year: 'numeric', timeZone: TIME_ZONE })

/** How the export is, in words: what Google and MetaOS are doing, or what it has and whether it can still be fetched from */
export function exportLine(state: YouTubeExportState, t: Translate, dateLocale: DateLocale): string {
  const latest = state.latest
  if (!latest) return t(state.connected ? 'youtubeExport.none' : 'youtubeExport.notConnected')
  switch (latest.status) {
    case 'STARTING':
    case 'PREPARING':
      return t('youtubeExport.preparing', { at: time(latest.createdAt, dateLocale) })
    case 'INDEXING':
      return latest.parts ? t('youtubeExport.indexingParts', { n: (latest.partsIndexed ?? 0) + 1, parts: latest.parts }) : t('youtubeExport.indexing')
    case 'FAILED':
      return t('youtubeExport.failed', { error: latest.error ?? '' })
    case 'READY': {
      const videos = latest.videos ?? 0
      const counts = [
        t('youtubeExport.videos', { n: videos }, videos),
        t('youtubeExport.matched', { n: latest.matched ?? 0 }, latest.matched ?? 0),
        t('youtubeExport.episodes', { n: latest.episodes ?? 0 }, latest.episodes ?? 0),
      ].join(' · ')
      return `${t('youtubeExport.ready', { day: day(latest.exportedAt ?? latest.createdAt, dateLocale) })}: ${counts}`
    }
  }
}

/** Why another export can't be asked for yet, if it can't: one is on, or Google allows one a day */
export function exportBlocked(state: YouTubeExportState, t: Translate, dateLocale: DateLocale, now = new Date()): string | null {
  if (!state.connected) return t('youtubeExport.notConnected')
  if (state.exporting) return t('youtubeExport.on')
  if (state.nextAt && new Date(state.nextAt) > now) return t('youtubeExport.nextAt', { at: time(state.nextAt, dateLocale) })
  return null
}

/** Whether episodes' videos can be fetched from the latest export */
export const usable = (state: YouTubeExportState | undefined) => !!state?.latest && state.latest.status === 'READY' && state.latest.usable

/** The fetches from the export to show: those on, then the latest that ended, at most [ended] of them */
export function exportFetches(all: ExportFetch[], ended = 5): ExportFetch[] {
  const fromExport = all.filter((fetch) => fetch.source === 'YOUTUBE_EXPORT')
  return [...fromExport.filter(fetchOn), ...fromExport.filter((fetch) => !fetchOn(fetch)).slice(0, ended)]
}
