import type { ArtworkKind } from '@/artwork'
import { type DateLocale, TIME_ZONE, type Translate } from '@/i18n'

// Drafts of an episode's pictures by an image model (Artwork.kt), the team's: generations of them, each with its
// drafts by variant, as the Drafts tab of the episode's pictures shows them (ArtworkDrafts.vue)

export type ArtworkStatus = 'QUEUED' | 'GENERATING' | 'DONE' | 'FAILED' | 'CANCELLED'

export interface ArtworkDraft {
  id: string
  kind: ArtworkKind
  // Which of its generation's variants, whose pictures go together
  variant: number
  // The words on it: a thumbnail's title, the cover's guests
  text: string | null
  width: number
  height: number
  // Links for a few hours, as the bucket is private: to it, and to a JPEG of it 640 px wide
  url: string
  previewUrl: string
  usedAs: ArtworkKind | null
}

export interface ArtworkGeneration {
  id: string
  kinds: ArtworkKind[]
  variants: number
  model: string
  note: string | null
  status: ArtworkStatus
  queued: number | null
  total: number
  made: number
  failed: number
  cost: number | null
  error: string | null
  requestedBy: string | null
  createdAt: string
  finishedAt: string | null
  drafts: ArtworkDraft[]
}

const GENERATION_FIELDS = `id kinds variants model note status queued total made failed cost error requestedBy createdAt finishedAt
  drafts { id kind variant text width height url previewUrl usedAs }`

/** An episode's generations, the latest first */
export const ARTWORK_GENERATIONS = `query ($ref: String!) { episode(ref: $ref) { id artworkGenerations { ${GENERATION_FIELDS} } } }`

export const GENERATE_ARTWORK = `mutation ($ref: String!, $kinds: [EpisodeImage!], $variants: Int, $note: String) {
  generateArtwork(ref: $ref, kinds: $kinds, variants: $variants, note: $note) { ${GENERATION_FIELDS} }
}`

export const CANCEL_ARTWORK = `mutation ($id: ID!) { cancelArtworkGeneration(id: $id) { ${GENERATION_FIELDS} } }`

export const USE_ARTWORK_DRAFT = `mutation ($id: ID!, $kind: EpisodeImage, $replace: Boolean!) {
  useArtworkDraft(id: $id, kind: $kind, replace: $replace) { draft { id usedAs } set { kind image { name } } }
}`

// As a variant's pictures are made: its web picture, then the thumbnails and the cover from it
export const DRAFT_ORDER: ArtworkKind[] = ['WEB', 'THUMBNAIL', 'THUMBNAIL_B', 'THUMBNAIL_C', 'COVER']

// How many of each a page asks for at most: each costs, and takes a while
export const MAX_VARIANTS = 4

export const isOn = (status: ArtworkStatus) => status === 'QUEUED' || status === 'GENERATING'

/** The pictures an episode can have drafted: the web picture, its thumbnails (B and C where it has those titles), the cover */
export function draftableKinds(episode: { titleB: string | null, titleC: string | null }): ArtworkKind[] {
  return DRAFT_ORDER.filter((kind) => (kind === 'THUMBNAIL_B' ? !!episode.titleB?.trim() : kind === 'THUMBNAIL_C' ? !!episode.titleC?.trim() : true))
}

/** A generation's drafts by variant, each in the order they're made, the first variant first */
export function byVariant(drafts: ArtworkDraft[]): { variant: number, drafts: ArtworkDraft[] }[] {
  const variants = [...new Set(drafts.map((it) => it.variant))].sort((a, b) => a - b)
  return variants.map((variant) => ({
    variant,
    drafts: drafts.filter((it) => it.variant === variant).sort((a, b) => DRAFT_ORDER.indexOf(a.kind) - DRAFT_ORDER.indexOf(b.kind)),
  }))
}

/** What a draft can be set as: its own picture first, then the others of its size (a 16:9 one as any thumbnail or the web picture) */
export function usableAs(draft: Pick<ArtworkDraft, 'kind'>): ArtworkKind[] {
  if (draft.kind === 'COVER') return ['COVER']
  return [draft.kind, ...DRAFT_ORDER.filter((kind) => kind !== 'COVER' && kind !== draft.kind)]
}

/** Dollars as OpenRouter charged them, to the cent: $0.67 */
export const dollars = (cost: number) => `$${cost.toFixed(2)}`

/**
 * How a generation is going, in a line: its place in line, how many it made of how many, what it cost, why it failed
 */
export function statusLine(generation: ArtworkGeneration, t: Translate): string {
  const { status, made, total, failed } = generation
  const cost = generation.cost ? ` · ${dollars(generation.cost)}` : ''
  const failures = failed ? ` · ${t('pictures.drafts.status.failures', { n: failed }, failed)}` : ''
  switch (status) {
    case 'QUEUED':
      return generation.queued ? t('pictures.drafts.status.queuedAt', { place: generation.queued }) : t('pictures.drafts.status.queued')
    case 'GENERATING':
      return t('pictures.drafts.status.generating', { made, total }) + failures
    case 'DONE':
      return t('pictures.drafts.status.done', { n: made }, made) + failures + cost
    case 'FAILED':
      return t('pictures.drafts.status.failed') + cost
    case 'CANCELLED':
      return t('pictures.drafts.status.cancelled', { n: made }, made) + cost
  }
}

/** When and by whom it was asked for: 9 Dec 2026, Oto Brglez */
export function askedLine(generation: Pick<ArtworkGeneration, 'createdAt' | 'requestedBy'>, dateLocale: DateLocale): string {
  const date = new Date(generation.createdAt).toLocaleString(dateLocale, { dateStyle: 'medium', timeStyle: 'short', timeZone: TIME_ZONE })
  return generation.requestedBy ? `${date} · ${generation.requestedBy}` : date
}
