import type { RouteRecordRaw } from 'vue-router'
import HomeView from '../views/HomeView.vue'

declare module 'vue-router' {
  interface RouteMeta {
    // The page's name, for the browser's tab, as a message key (locales/*.json, pages.*); pages about one thing name it
    // after that once it's loaded
    title?: string
  }
}

/** The languages, as @nuxtjs/i18n has them (nuxt.config.ts): Slovenian at the root, English under /en */
export const LOCALES = ['sl', 'en'] as const
export type Locale = (typeof LOCALES)[number]
export const DEFAULT_LOCALE: Locale = 'sl'

/**
 * The pages, in Slovenian, at their own paths. Which of them the server renders, and for how long they're kept, is by
 * their paths in nuxt.config.ts: the team's only in the browser.
 */
const pages: RouteRecordRaw[] = [
  {
    path: '/',
    name: 'home',
    meta: { title: 'pages.home' },
    component: HomeView,
  },
  // Every episode by season, but the ideas; for anyone not signed in, the released ones
  {
    path: '/episodes',
    name: 'episodes',
    meta: { title: 'pages.episodes' },
    component: () => import('../views/EpisodesView.vue'),
  },
  // Everyone, with where they're online; for anyone not signed in, those on the released episodes
  {
    path: '/people',
    name: 'people',
    meta: { title: 'pages.people' },
    component: () => import('../views/PeopleView.vue'),
  },
  // A person's page, at their handle (everyone has one, Posts.kt), as an episode's is at its code: their ID, or a handle
  // they had, leads there. Every episode they're on, and a writer's posts first; for anyone not signed in, those on the
  // released episodes and only those episodes
  {
    path: '/people/:id',
    name: 'person',
    meta: { title: 'pages.person' },
    component: () => import('../views/PersonView.vue'),
  },
  // A post, under its writer's page, anyone's once it's published; an old address, by a handle or slug it had, leads to
  // where it is now
  {
    path: '/people/:handle/:slug',
    name: 'post',
    meta: { title: 'pages.post' },
    component: () => import('../views/PostView.vue'),
  },
  // Where writers write: their posts, then each in the editor; in the browser only
  {
    path: '/write',
    name: 'write',
    meta: { title: 'pages.write' },
    component: () => import('../views/WriteView.vue'),
  },
  {
    path: '/write/:id',
    name: 'write-post',
    meta: { title: 'pages.writePost' },
    component: () => import('../views/PostEditView.vue'),
  },
  // Organisations, Ogrodje's supporters and partners and the companies people work at, behind sign-in; at a Slovenian
  // address in Slovenian and an English one in English (LOCAL_PATHS)
  {
    path: '/organizacije',
    name: 'organisations',
    meta: { title: 'pages.organisations' },
    component: () => import('../views/OrganisationsView.vue'),
  },
  {
    path: '/organizacije/:id',
    name: 'organisation',
    meta: { title: 'pages.organisation' },
    component: () => import('../views/OrganisationView.vue'),
  },
  // Slovenia's tech, developer and startup events that haven't ended yet, from Goo, at ogrodje.si's old address of them
  {
    path: '/dogodki',
    name: 'events',
    meta: { title: 'pages.events' },
    component: () => import('../views/EventsView.vue'),
  },
  // An event's own page, anyone's, a past one's too, unless it's hidden
  {
    path: '/dogodki/:id',
    name: 'event',
    meta: { title: 'pages.event' },
    component: () => import('../views/EventView.vue'),
  },
  // Everything a search finds, behind sign-in: where the header's search leads for all of it
  {
    path: '/search',
    name: 'search',
    meta: { title: 'pages.search' },
    component: () => import('../views/SearchView.vue'),
  },
  // The episode ideas, behind sign-in
  {
    path: '/ideas',
    name: 'ideas',
    meta: { title: 'pages.ideas' },
    component: () => import('../views/IdeasView.vue'),
  },
  // Episodes' transcriptions, and the transcripts they made, behind sign-in
  {
    path: '/transcriptions',
    name: 'transcriptions',
    meta: { title: 'pages.transcriptions' },
    component: () => import('../views/TranscriptionsView.vue'),
  },
  // Clips of episodes' videos for social media, and their previews and finals, behind sign-in, while the flag clipper
  // is on (ClipsView.vue says so while it isn't)
  {
    path: '/clips',
    name: 'clips',
    meta: { title: 'pages.clips' },
    component: () => import('../views/ClipsView.vue'),
  },
  // Ogrodje's YouTube channel: its videos, whose they are, and the uploads of episodes' files, behind sign-in
  {
    path: '/youtube',
    name: 'youtube',
    meta: { title: 'pages.youtube' },
    component: () => import('../views/YouTubeView.vue'),
  },
  // An episode's page, by its code, or its ID while it has none: for anyone not signed in, a released one's, without
  // what's the team's; a session's page, behind sign-in
  {
    path: '/episodes/:ref',
    name: 'episode',
    meta: { title: 'pages.episode' },
    component: () => import('../views/EpisodeView.vue'),
  },
  {
    path: '/sessions/:id',
    name: 'session',
    meta: { title: 'pages.session' },
    component: () => import('../views/SessionView.vue'),
  },
  {
    path: '/usage',
    name: 'usage',
    meta: { title: 'pages.usage' },
    // Its own chunk, loaded when the page is first visited
    component: () => import('../views/UsageView.vue'),
  },
  // The privacy policy, in Slovenian and English, at ogrodje.si's old address of it, which Google's sign-in consent
  // screen links to
  {
    path: '/zasebnost',
    name: 'privacy',
    meta: { title: 'pages.privacy' },
    component: () => import('../views/PrivacyView.vue'),
  },
  // Vision and mission, linked from the footer: its copy is Slovenian under /en too
  {
    path: '/vizija',
    name: 'vision',
    meta: { title: 'pages.vision' },
    component: () => import('../views/VisionView.vue'),
  },
  // Instructions and preparation for guests: its copy is Slovenian under /en too
  {
    path: '/navodila',
    name: 'instructions',
    meta: { title: 'pages.instructions' },
    component: () => import('../views/NavodilaView.vue'),
  },
  // Anything else: there's no such page, which says where to go instead
  {
    path: '/:path(.*)*',
    name: 'not-found',
    meta: { title: 'pages.notFound' },
    component: () => import('../views/NotFoundView.vue'),
  },
]

/**
 * The pages whose address is another word in another language than Slovenian, by their names: there under /en too.
 * Links to them go by their names (organisationPath), as `path` only puts a path under /en.
 */
const LOCAL_PATHS: Record<string, Partial<Record<Locale, string>>> = {
  organisations: { en: '/organisations' },
  organisation: { en: '/organisations/:id' },
}

/**
 * Every page in each language, which Nuxt's router has instead of its own from files (router.options.ts): Slovenian at
 * its path, English under /en, named as @nuxtjs/i18n names them (`episode___sl`, `episode___en`), so its helpers
 * (useLocalePath, useSwitchLocalePath) and its locale from the route work as with pages it made itself. The address
 * alone says the language, as Cloudflare keeps pages by their address.
 */
export const routes: RouteRecordRaw[] = LOCALES.flatMap((locale) =>
  pages.map((page): RouteRecordRaw => ({
    ...page,
    name: `${String(page.name)}___${locale}`,
    path: locale === DEFAULT_LOCALE ? page.path : localPath(page, locale),
  }) as RouteRecordRaw),
)

function localPath(page: RouteRecordRaw, locale: Locale) {
  const path = LOCAL_PATHS[String(page.name)]?.[locale] ?? page.path
  return `/${locale}${path === '/' ? '' : path}`
}
