import { defineNuxtConfig } from 'nuxt/config'

// The front-end, rendered by Nuxt: pages anyone may see on the server, as someone who isn't signed in sees them, and
// then in the browser, which signs the user in and loads what's theirs; the team's pages only in the browser.

// In development pages aren't kept: Nitro keeps them on disk (.nuxt/cache), where they'd outlive a restart of the dev
// server and show what was rendered with older code, or while MetaOS itself was down or older
const DEV = process.env.NODE_ENV === 'development'

// Pages anyone may see: rendered as someone who isn't signed in sees them, so the same for everyone, and kept for a
// minute by Cloudflare, then served while it has them rendered again for up to ten. Only by Cloudflare: Nitro's swr
// serves what it kept however old it is (staleMaxAge only goes in the header) and renders it again behind it, so with
// it under Cloudflare, which asks once a minute or so, a page was the one rendered at the previous ask, minutes before,
// and Cloudflare kept that again (its 304 said nothing newer)
const PUBLIC = DEV ? {} : { headers: { 'cache-control': 'public, s-maxage=60, stale-while-revalidate=600' } }

// The team's pages: about who's asking, so rendered in the browser only, and never kept or indexed
const TEAM = { ssr: false, headers: { 'cache-control': 'no-store', 'x-robots-tag': 'noindex' } }

// A build with SENTRY_AUTH_TOKEN (CI's: an organization token of Sentry's ogrodje) sends its source maps to Sentry, which
// then shows the pages' and the server's errors in the source: the browser's hidden (no file links to them), and both
// deleted once they're sent, so the image serves none. Without it, nothing is sent and no maps are made but the
// server's, as before.
const SENTRY_SOURCE_MAPS = !!process.env.SENTRY_AUTH_TOKEN

export default defineNuxtConfig({
  compatibilityDate: '2026-10-23',
  // The app keeps its own layout: src/App.vue, its views and components, and its routes (src/router.options.ts)
  srcDir: 'src',
  dir: { app: '.' },
  pages: true,
  // Imports stay explicit, as they are in the rest of the code: composables from '#imports', components by their files
  imports: { autoImport: false },
  components: { dirs: [] },
  modules: ['@pinia/nuxt', '@nuxtjs/i18n', '@sentry/nuxt/module'],
  // Sentry (src/sentry.ts; sentry.client.config.ts and sentry.server.config.ts, which it finds here): its project, for
  // the source maps. They're matched to the code by the debug IDs the build puts in it, with no release (an empty
  // name, else it takes the commit's): the image is made once for the same sources and kept for later commits
  // (.github/workflows/deploy.yml), so a commit's release would name the wrong one. Nothing of the build goes to
  // Sentry's own telemetry
  sentry: {
    org: 'ogrodje',
    project: 'metaos',
    telemetry: false,
    release: { name: '' },
    sourcemaps: SENTRY_SOURCE_MAPS ? { delete: true } : { injectDebugIds: false, upload: false },
  },
  sourcemap: { client: SENTRY_SOURCE_MAPS ? 'hidden' : false },
  // The UI in Slovenian, at the root, or English (UK), under /en (OG-58): the address alone says which, as Cloudflare
  // keeps the pages anyone may see by their address, so neither a cookie nor Accept-Language decides what's rendered
  // (detectBrowserLanguage off). A visitor's choice is the browser's, applied once the page is hydrated
  // (plugins/locale.client.ts). The routes are router/index.ts's, in both languages, named as the module names its
  // own; the messages are in src/locales (restructureDir), with src/i18n.config.ts for Slovenian's plurals.
  i18n: {
    restructureDir: 'src',
    langDir: 'locales',
    locales: [
      { code: 'sl', language: 'sl-SI', name: 'Slovenščina', file: 'sl.json' },
      { code: 'en', language: 'en-GB', name: 'English', file: 'en-GB.json' },
    ],
    defaultLocale: 'sl',
    strategy: 'prefix_except_default',
    detectBrowserLanguage: false,
    vueI18n: './i18n.config.ts',
    // Messages are text, which Vue escapes: "can't have < or >" (channel.edit.brackets) isn't HTML. Without this, the
    // dev server's message compiler refused the whole locale file in the browser, which then showed keys
    compilation: { strictMessage: false },
  },
  // Inter, served with the app rather than from Google; Font Awesome's CSS comes with it too, rather than being added
  // at runtime (plugins/fontawesome.ts), so icons don't show unstyled first
  css: ['@fontsource-variable/inter/opsz.css', '~/assets/main.scss', '@fortawesome/fontawesome-svg-core/styles.css'],
  app: {
    head: {
      link: [{ rel: 'icon', type: 'image/png', href: '/favicon.png' }],
      meta: [{ property: 'og:site_name', content: 'Ogrodje MetaOS' }],
    },
  },
  routeRules: {
    '/': PUBLIC,
    '/episodes': PUBLIC,
    '/episodes/**': PUBLIC,
    '/people': PUBLIC,
    '/people/**': PUBLIC,
    '/dogodki': PUBLIC,
    '/dogodki/**': PUBLIC,
    '/usage': PUBLIC,
    '/zasebnost': PUBLIC,
    '/vizija': PUBLIC,
    '/navodila': PUBLIC,
    // A writer's own, not the team's: who's writing is who's asking (Posts.kt)
    '/write': TEAM,
    '/write/**': TEAM,
    '/ideas': TEAM,
    '/transcriptions': TEAM,
    '/clips': TEAM,
    '/youtube': TEAM,
    '/search': TEAM,
    '/sessions/**': TEAM,
    '/organizacije': TEAM,
    '/organizacije/**': TEAM,
    // The same pages in English
    '/en': PUBLIC,
    '/en/episodes': PUBLIC,
    '/en/episodes/**': PUBLIC,
    '/en/people': PUBLIC,
    '/en/people/**': PUBLIC,
    '/en/dogodki': PUBLIC,
    '/en/dogodki/**': PUBLIC,
    '/en/usage': PUBLIC,
    '/en/zasebnost': PUBLIC,
    '/en/vizija': PUBLIC,
    '/en/navodila': PUBLIC,
    '/en/write': TEAM,
    '/en/write/**': TEAM,
    '/en/ideas': TEAM,
    '/en/transcriptions': TEAM,
    '/en/clips': TEAM,
    '/en/youtube': TEAM,
    '/en/search': TEAM,
    '/en/sessions/**': TEAM,
    '/en/organisations': TEAM,
    '/en/organisations/**': TEAM,
    '/sitemap.xml': DEV ? {} : { cache: { swr: true, maxAge: 3600 } },
    // keycloak-js asks Keycloak whether the user is signed in through a hidden iframe of silent-check-sso.html, so
    // MetaOS's pages may be framed - by MetaOS itself only
    '/**': { headers: { 'x-frame-options': 'SAMEORIGIN', 'x-content-type-options': 'nosniff' } },
  },
  // At runtime, from the environment, so one build works everywhere: NUXT_METAOS_URL, NUXT_PUBLIC_ISSUER, ...
  runtimeConfig: {
    // MetaOS's API, which the server renders pages from; in development the browser's requests to it go there too
    // (server/middleware/api.ts). In the cluster, its Service: http://metaos
    metaosUrl: 'http://localhost:8080',
    // Unleash's frontend API and the front-end's token for it, which stays on the server (server/unleash.ts): the
    // feature flags are their defaults without it. compose.yml's makes default:development.metaos-dev-frontend; in the
    // cluster it's unleash-secret's, at http://unleash:4242/api/frontend
    unleashUrl: 'http://localhost:4242/api/frontend',
    unleashToken: '',
    public: {
      // Where users sign in, and as which Keycloak client (stores/auth.ts)
      issuer: 'http://localhost:8180/realms/metaos',
      clientId: 'metaos-ui',
      // Where MCP clients connect, for the Usage page
      mcpUrl: 'http://localhost:8080/mcp',
      // The front-end's public address, for canonical URLs, link previews and the sitemap
      siteUrl: 'http://localhost:5173',
      // Sentry's project metaos (src/sentry.ts), NUXT_PUBLIC_SENTRY_DSN, ...: off without the DSN, as in development.
      // The server reads the same variables itself, as its SDK starts before Nuxt (sentry.server.config.ts)
      sentry: { dsn: '', environment: '', tracesSampleRate: 0.1 },
    },
  },
  // The data a page was rendered with stays in it, rather than in a _payload.json of its own, which Nitro and Cloudflare
  // would keep apart from it: the browser could get a page and data rendered at different times, which don't hydrate
  experimental: { payloadExtraction: false },
  // Nitro keeps what it caches (the sitemap) in memory, by its whole URL, query included, and with swr never lets one
  // go: any made-up ?x= would be one more held for good, until the pod runs out of memory. At most this many, the least
  // used going first (unstorage's lru-cache driver, whose lru-cache comes with unstorage)
  nitro: DEV ? {} : { storage: { cache: { driver: 'lru-cache', max: 300 } } },
  // The dev server answers by the tailnet's names too (e.g. ziv.folk-decibel.ts.net:5173), not only localhost: Vite
  // turns away a Host it doesn't know
  vite: { server: { allowedHosts: ['.folk-decibel.ts.net'] } },
  // On every interface, so by the tailnet's name too. NUXT_HOST=127.0.0.1 keeps it to this machine, e.g. behind
  // `tailscale serve --https=5173 5173` (as on nuc8), which holds the tailnet's address on the same port
  devServer: { port: 5173, host: '0.0.0.0' },
  telemetry: false,
  devtools: { enabled: true },
})
