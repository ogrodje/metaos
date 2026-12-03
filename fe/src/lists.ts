// What the list pages (Episodes, Ideas, People) filter and group by: as pure functions, apart from the pages, so they
// can be tested, and the pages filter in the browser on what they've loaded already

import { candidates, type Episode, type EpisodeStatus, guests, type Role, roleName } from '@/episodes'
import type { DateLocale, Translate } from '@/i18n'
import type { Person, Team } from '@/people'
import { searchWords } from '@/search'

/** Whether [text] has every word of [query] in it, at a word's start or inside one, whatever the case or diacritics */
export function matches(text: string, query: string) {
  const wanted = searchWords(query)
  if (!wanted.length) return true
  const words = searchWords(text)
  return wanted.every((word) => words.some((w) => w.includes(word)))
}

/** What an episode is found by in a list: its code, titles, show and people */
export function episodeText(episode: Pick<Episode, 'code' | 'title' | 'show' | 'people'>) {
  return [episode.code, episode.title, episode.show, ...episode.people.map((person) => person.name)].filter(Boolean).join(' ')
}

/** The season in an episode's code, e.g. 5 for S05E08; 99 is the bonus season; null without a code */
export function seasonOf(episode: Pick<Episode, 'code'>): number | null {
  const season = episode.code?.match(/^S(\d+)E/i)?.[1]
  return season ? Number(season) : null
}

/** A season as a heading, e.g. Season 5; Bonus for S99 */
export function seasonTitle(season: number | null, t: Translate) {
  if (season === null) return t('lists.seasonTitle.none')
  return season === 99 ? t('lists.seasonTitle.bonus') : t('lists.seasonTitle.season', { n: season })
}

/** The stages an episode goes through while it's in the works, in their order */
export const IN_THE_WORKS: EpisodeStatus[] = ['PLANNED', 'SCHEDULED', 'RECORDED', 'IN_PRODUCTION', 'READY', 'EARLY_ACCESS']

/** Where an episode is put aside, out of the way of those being made */
export const SET_ASIDE: EpisodeStatus[] = ['ON_HOLD', 'CANCELLED']

/**
 * The episodes a cancelled session cancels with it, as they weren't recorded yet, and those that say it happened, so it
 * isn't cancelled (Sessions.kt)
 */
export const NOT_RECORDED: EpisodeStatus[] = ['IDEA', 'PLANNED', 'SCHEDULED', 'ON_HOLD']
export const RECORDED: EpisodeStatus[] = ['RECORDED', 'IN_PRODUCTION', 'READY', 'EARLY_ACCESS', 'PUBLISHED']

/** The stages the Episodes page shows one of (?status=), e.g. from the home page's: every one but an idea's */
export const STAGES: EpisodeStatus[] = [...IN_THE_WORKS, 'PUBLISHED', ...SET_ASIDE]

/** What's in the works by stage, in the order they go through them, then what's put aside; stages without any left out */
export function byStage<E extends Pick<Episode, 'status'>>(episodes: E[]): { status: EpisodeStatus, episodes: E[] }[] {
  return [...IN_THE_WORKS, ...SET_ASIDE]
    .map((status) => ({ status, episodes: episodes.filter((episode) => episode.status === status) }))
    .filter((stage) => stage.episodes.length)
}

/** How far along an idea is: in a recording session, with a confirmed guest, with candidates only, or with no one yet */
export type Readiness = 'session' | 'guest' | 'candidates' | 'none'

export function readiness(idea: Pick<Episode, 'session' | 'recordingDate' | 'people'>): Readiness {
  if (idea.session || idea.recordingDate) return 'session'
  if (guests(idea).length) return 'guest'
  if (candidates(idea).length) return 'candidates'
  return 'none'
}

/** How far along ideas can be, the furthest first */
export const READINESS: Readiness[] = ['session', 'guest', 'candidates', 'none']

/** How far along an idea is, as a heading, e.g. With a guest (locales: lists.readiness) */
export function readinessTitle(readiness: Readiness, t: Translate) {
  return t(`lists.readiness.${readiness}`)
}

// What makes someone the team's on the People page, until profiles say so themselves
const TEAM_ROLES: Role[] = ['HOST', 'CO_HOST', 'PRODUCER', 'CONSULTANT', 'DESIGNER']

/** Who someone is on the People page: on the team, a guest, or only a candidate so far (whom only the team sees) */
export type Kind = 'team' | 'guest' | 'candidate'

/** Who someone is: on the team as the team says (FOUNDER, ACTIVE or PAST), not on it (NONE), else by their roles */
export function kindOf(person: Pick<Person, 'episodes'> & { team?: Team | null }): Kind {
  const roles = new Set(person.episodes.flatMap((episode) => episode.roles))
  if (person.team === 'FOUNDER' || person.team === 'ACTIVE' || person.team === 'PAST') return 'team'
  if (person.team !== 'NONE' && TEAM_ROLES.some((role) => roles.has(role))) return 'team'
  if (roles.size && [...roles].every((role) => role === 'CANDIDATE')) return 'candidate'
  return 'guest'
}

// The team's order on the People page: its founder, those on it now (as the team says, or by their roles), then those
// who aren't at the moment
const TEAM_ORDER: Record<Team, number> = { FOUNDER: 0, ACTIVE: 1, NONE: 1, PAST: 2 }

/** Whether someone on the team isn't on it at the moment, as the team says, whom the People page lists last and smaller */
export const isPast = (person: { team?: Team | null }) => person.team === 'PAST'

/**
 * The team as the People page lists it: its founder first, then those on it now, then those who aren't at the moment,
 * each by how many episodes they've been on, the most first
 */
export function teamOrder<P extends Pick<Person, 'episodes'> & { team?: Team | null }>(team: P[]): P[] {
  return [...team].sort((a, b) =>
    TEAM_ORDER[a.team ?? 'ACTIVE'] - TEAM_ORDER[b.team ?? 'ACTIVE'] || b.episodes.length - a.episodes.length)
}

/** The letter a person is listed under, past a "dr.", e.g. B for dr. Borka Jerman Blažič */
export function letterOf(name: string) {
  return name.replace(/^dr\.\s+/i, '').charAt(0).toLocaleUpperCase('sl')
}

/** The Slovenian alphabet, for the People page's index */
export const ALPHABET = 'ABCČDEFGHIJKLMNOPRSŠTUVZŽ'.split('')

/** How many episodes someone's been on as each role, the most first, e.g. host 46, co-host 5 */
export function roleCounts(person: Pick<Person, 'episodes'>): { role: Role, count: number }[] {
  const counts = new Map<Role, number>()
  for (const { roles } of person.episodes) for (const role of roles) counts.set(role, (counts.get(role) ?? 0) + 1)
  return [...counts].map(([role, count]) => ({ role, count })).sort((a, b) => b.count - a.count)
}

/**
 * What someone on the team does, and on how many episodes, for their card on the People page, e.g. 37 episodes as
 * co-host, host and consultant: every episode they're on but as a candidate, and their roles on the team, the most first;
 * said with [t], the count in [dateLocale]'s numbers
 */
export function teamSummary(person: Pick<Person, 'episodes'>, t: Translate, dateLocale?: DateLocale) {
  const roles = roleCounts(person).map(({ role }) => role).filter((role) => TEAM_ROLES.includes(role)).map((role) => roleName(role, t))
  const what = roles.length > 1 ? t('lists.teamSummary.and', { list: roles.slice(0, -1).join(', '), last: roles.at(-1) }) : roles[0]
  const count = person.episodes.filter(({ roles }) => roles.some((role) => role !== 'CANDIDATE')).length
  const episodes = t('lists.teamSummary.episodes', { n: dateLocale ? count.toLocaleString(dateLocale) : count }, count)
  return what ? t('lists.teamSummary.as', { episodes, roles: what }) : episodes
}
