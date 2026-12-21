// People as MetaOS's GraphQL API has them (src/main/resources/graphql/schema.graphqls)

import type { Account } from '@/accounts'
import { type Episode, type Role, roleName } from '@/episodes'
import type { Translate } from '@/i18n'
import { type Image, IMAGE_FIELDS } from '@/images'

/** An episode a person is on, with their roles in it */
export interface PersonEpisode {
  episode: Pick<Episode, 'id' | 'code' | 'title'>
  roles: Role[]
}

/** Whether someone is on Ogrodje's team, in the order the People page lists it: its founder, those on it now, those
 * who were and aren't at the moment, or not on it, whatever their roles */
export type Team = 'FOUNDER' | 'ACTIVE' | 'PAST' | 'NONE'

export interface Person {
  id: string
  name: string
  // Their address, /people/<handle> (everyone has one, Posts.kt), when a query asks for it
  handle?: string | null
  // A line about who they are, e.g. their role and company
  bio: string | null
  homepageUrl: string | null
  linkedinUrl: string | null
  twitterUrl: string | null
  instagramUrl: string | null
  facebookUrl: string | null
  githubUrl: string | null
  avatar: Image | null
  // Whether they're on Ogrodje's team, as the team says; null when their roles tell (kindOf in lists.ts)
  team: Team | null
  // The latest first; for anyone not signed in only the released ones
  episodes: PersonEpisode[]
  // The accounts they sign in with, when a query asks for them (not PERSON_FIELDS); none without a signed-in user
  accounts?: Account[]
}

/** Whether a person's address is by their ID rather than their handle, which is never as long */
export function isPersonId(value: string) {
  return /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(value)
}

/** A person's page: at their handle, which everyone has (Posts.kt), else by their ID, which leads there */
export function personPath(person: Pick<Person, 'id'> & { handle?: string | null }) {
  return `/people/${person.handle ?? person.id}`
}

/** The fields of a Person, for a query */
export const PERSON_FIELDS = `
  id name handle bio homepageUrl linkedinUrl twitterUrl instagramUrl facebookUrl githubUrl avatar { ${IMAGE_FIELDS} } team
  episodes { episode { id code title } roles }
`

const networks = {
  Website: 'homepageUrl',
  LinkedIn: 'linkedinUrl',
  X: 'twitterUrl',
  Instagram: 'instagramUrl',
  Facebook: 'facebookUrl',
  GitHub: 'githubUrl',
} as const

export type Network = keyof typeof networks

/** What socialLinks reads: a person's links, or an organisation's, which has no GitHub */
export type OnlineLinks = Omit<Pick<Person, (typeof networks)[Network]>, 'githubUrl'> & Partial<Pick<Person, 'githubUrl'>>

/** Where a person is online: their website, then their social profiles */
export function socialLinks(person: OnlineLinks) {
  return (Object.keys(networks) as Network[]).flatMap((network) => {
    const url = person[networks[network]]
    return url ? [{ network, url }] : []
  })
}

// In the order an episode's people are listed
const roles: Role[] = ['HOST', 'CO_HOST', 'GUEST', 'PRODUCER', 'CONSULTANT', 'DESIGNER', 'CANDIDATE']

/** What a person has been on any of their episodes, hosts first, e.g. Host, co-host, guest */
export function rolesOf(person: Pick<Person, 'episodes'>, t: Translate) {
  const theirs = new Set(person.episodes.flatMap((episode) => episode.roles))
  const names = roles.filter((role) => theirs.has(role)).map((role) => roleName(role, t)).join(', ')
  return names.charAt(0).toUpperCase() + names.slice(1)
}
