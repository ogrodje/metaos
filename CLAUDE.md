# MetaOS

MetaOS is a autonomous, agentic framework for managing and operating media organisations.

MetaOS was designed for scaling, optimising and helping grow the [Ogrodje] organisation.

For live event corrections and importer changes, follow [the event workflow](scrapers/AGENTS.md).
Verify live fixes first, update Linear and request independent verification for importer changes.

## Development && Infrastructure notes

- This project uses Nix and devenv for dependency isolation and reproducability.
- **Secrets are in Google's Secret Manager, declared in [`secretspec.toml`](secretspec.toml)** (until 2026-12 they were
  in 1Password, whose service accounts shared 1,000 requests a day). Its names, never their values, which are in
  project `ogrodje-metaos`: [`infra/gcp/secrets.tf`](infra/gcp/secrets.tf) makes a secret there for each one in
  secretspec.toml, in `europe-west3`, and says who reads which, by secretspec.toml's scopes: operators all of them and
  they write, developers and agents (nuc8, Elysium's Canvases) scope `dev`, CI its scopes from its environments only
  (Workload Identity, no key). Who's an operator or a developer is the secret `METAOS_TEAM`, never this public
  repository. You sign in once with `just secrets-login` (gcloud's application default credentials); an agents' machine
  has a key of `metaos-agent-secrets` (`just secrets-key`) in `METAOS_SECRETS_CREDENTIALS`, and `METAOS_SECRETS_SCOPE=dev`.
  devenv.nix's `enterShell` loads them as the shell starts, at runtime, so they never reach Nix's evaluation or
  `/nix/store`, and keeps them for 12 hours, shared by the machine's shells (`$XDG_RUNTIME_DIR`, else `$TMPDIR`); after
  `secretspec set`, `METAOS_SECRETS_REFRESH=1 direnv reload`. `.envrc` (not committed) keeps only what isn't secret,
  e.g. bucket names and URLs; where these notes say a secret is "in `.envrc`" or "in 1Password", it's in secretspec.toml
  now. A new secret: declare it there (in the scope of whoever else reads it), `just infra gcp apply`, then
  `secretspec set NAME`.
- The project is written in Kotlin and uses Spring Boot at its core.
- Services and infrastructure is deployed via Kubernetes
- **MCP tools and the Usage page stay in sync.** Whenever an MCP tool (`@McpTool`) is added, renamed, removed or
  changes what it does, update the front-end's Usage page in the same change: the tool's entry in
  [`fe/src/tools.ts`](fe/src/tools.ts) (name and group), and its one-line description in both languages, in
  `fe/src/locales/sl.json` and `en-GB.json` (`tools.descriptions.<name>`). `UsageToolsTest` fails on a missing or
  extra name, and `usage.spec.ts` on a missing description, but neither can tell when a description no longer fits.
- **Every MCP tool has a title and all four hints.** Its `McpTool.McpAnnotations` gives its title (also the tool's own)
  and says whether it only reads, destroys what's there, can be repeated and reaches the open world. Spring AI's
  defaults are the cautious ones, and are sent when left out. `ToolHintsTest` says what each means here and checks every
  tool's by its name, so a new tool that doesn't fit its rules changes them too.
- **Every change to the MCP tools changes their version, and old tools keep working.** Assistants keep the tools they
  were given, whatever version MetaOS says it has, until they're refreshed: Claude's apps until the user refreshes the
  connector, ChatGPT's workspaces until an admin does. So the tools have a version (`spring.ai.mcp.server.version` in
  [`mcp.properties`](src/main/resources/mcp.properties), semver), which `McpToolsTest` works out from their snapshot as
  `tools/list` has them ([`mcp-tools.json`](src/test/resources/mcp-tools.json)): a tool, parameter or value that's gone,
  a new parameter that's required or another type is major; a new tool, optional parameter or value minor; a title,
  description or hint a patch. After a change to the tools, `just mcp-tools` writes the snapshot and the version, also
  the Usage page's (`TOOLS_VERSION`), to commit with it; CI fails without them, and Claude Code is reminded after each
  edit of a file with tools (a hook in [`.claude/settings.json`](.claude/settings.json)). It refuses a major change unless it's
  `just mcp-tools --breaking`: rather, a new parameter is optional, and for 14 days a renamed tool or parameter keeps
  its old name too (a tool whose description starts "Deprecated: use `<new>`."), and a removed tool answers what to use
  instead; then they go, `--breaking`. A call that doesn't fit its tool says the assistant may have older tools, and
  where the Usage page says how to refresh them (`StaleToolInputs` in `McpVersion.kt`, `/usage#refresh`).
- **Infrastructure is Terraform's.** Keycloak's realm, Google Cloud, MetaOS's part of Cloudflare and the
  tailnet's policy file are code in [`infra/`](infra/README.md), planned and applied with Terraform, never changed in a
  console or by a script: a change made there, the next apply undoes. A change to them is a change to `infra/` (its
  README says how, per stack, and how development and production differ); a new one goes there too, `import`ed if
  it's there already. CI plans a change to `keycloak/prod` or `cloudflare` on its pull request and applies
  it once merged (`terraform.yml`); `gcp` and `tailscale` are applied by hand. This repository is public: the tailnet's
  policy file is private, so never committed (`infra/tailscale/policy.hujson`, `.gitignore`) and never applied by CI,
  and anything else like it goes the same way.
- **The architecture diagram stays in sync.** [`architecture.png`](architecture.png), at the root and in README.md's
  Architecture Overview, is drawn in [`architecture.svg`](architecture.svg). Whenever the architecture or an
  integration changes, update `architecture.svg` in the same change and render the PNG again with `just architecture`
  (headless Chrome), then look at it. That's when MetaOS starts or stops talking to a service (Google, Koofr, Dropbox,
  ...) or uses one for something else (e.g. Gmail or Cloud Storage, drawn dashed as unused, getting a feature), when an
  endpoint or a kind of client comes or goes, when sign-in or tokens work differently, or when what's deployed and
  where changes (a new deployment, database or monitoring). Also update the README's paragraph under the diagram when
  it no longer fits.

### Front-end

The web front-end lives in [`fe/`](fe): Vue 3 with TypeScript, rendered by [Nuxt] (Vite builds it, Nitro serves it),
with Pinia for state and Vue Router. Nuxt keeps the app's own layout (`srcDir: 'src'` in
[`fe/nuxt.config.ts`](fe/nuxt.config.ts)): `App.vue`, its views and components, its routes in `fe/src/router/index.ts`
(through `router.options.ts`, not a `pages/` directory), and explicit imports, without Nuxt's auto-imports:
composables come from `#imports`, `NuxtPage` from `#components`. Node and Yarn (Berry) come from devenv
(`languages.javascript` in `devenv.nix`). Yarn installs into `node_modules` (`nodeLinker: node-modules` in
`fe/.yarnrc.yml`), as Vite doesn't support Plug'n'Play: under it pinia couldn't find its `@vue/devtools-api` peer
dependency.

```bash
cd fe
yarn            # install, and nuxt prepare (its types, in .nuxt)
yarn dev        # Nuxt's dev server, rendering on the server too, with hot reload, http://localhost:5173
yarn build      # type-check (nuxt typecheck) and build into fe/.output
yarn preview    # run the build, http://localhost:3000
yarn test       # the tests in src/**/__tests__, with vitest (also ./gradlew feTest), which CI runs
```

- The devenv shell runs `yarn install` in `fe/` when `yarn.lock` has changed, and `devenv up` runs `yarn dev`.
  [`fe/server/middleware/api.ts`](fe/server/middleware/api.ts) passes `/graphql`, `/events`, `/koofr`, `/dropbox`
  and `/discord` on to MetaOS (`NUXT_METAOS_URL`, by default `:8080`), so in development too the browser sees one origin; in the
  cluster the Ingress sends them to MetaOS before they get there.
- **The UI is in Slovenian, and in English (UK) to switch to** (OG-58, [`@nuxtjs/i18n`](https://i18n.nuxtjs.org)).
  Routes, the API, MCP and code stay in English; content (titles, summaries, names) stays as it is, until it has fields
  per language. The address says the language: Slovenian at a page's own path, English under `/en` (`/en/episodes`),
  never a cookie or `Accept-Language`, as Cloudflare keeps pages by their address. `router/index.ts` lists every page
  once and gives each language its route, named as the module names its own (`episode___sl`, `episode___en`), so
  `useLocalePath` and `useSwitchLocalePath` work; `nuxt.config.ts`'s `routeRules` have each page's `/en` address too.
  - A component takes `t`, `dateLocale` (`sl-SI` or `en-GB`) and `path` from `useLocale()` (`fe/src/useLocale.ts`):
    text is `t('ns.key')`, every internal link `path('/episodes')`, every date or number in `dateLocale`. A module
    that makes text or dates (`episodes.ts`, `activity.ts`, ...) takes `t` and `dateLocale` as arguments
    (`fe/src/i18n.ts`, their types, with no Nuxt in it), as the unit tests load it without Nuxt; its tests pass an
    English translator (`__tests__/i18n.ts`'s `t`, or `tSl`).
  - The messages are in [`fe/src/locales`](fe/src/locales): `sl.json` and `en-GB.json`, the same keys in both, by
    area (`episode.*`, `lists.*`, ...). `locales.spec.ts` fails on a key missing in either, or one the code asks for
    that neither has. Slovenian has four plural forms (`"{n} epizoda | {n} epizodi | {n} epizode | {n} epizod"`,
    `slovenianPlural` in `i18n.ts`), English two; a count is `t(key, { n }, n)`. Slovenian's sentences address the user
    formally (*Poskusite znova čez trenutek*), its buttons are in the singular imperative (*Shrani*, *Poskusi znova*),
    an episode's code is its *koda*, and it avoids a gender where it would need one (MetaOS doesn't know it).
  - The language switch (`LanguageSwitch.vue`) is in the footer and the user menu: links to the same page in the other
    language. The choice is kept in the browser (`metaos.locale`, `localeChoice.ts`) and applied once the page is
    hydrated (`plugins/locale.client.ts`), so a Slovenian address still renders in Slovenian for Cloudflare. Every
    page names its other language's address (`hreflang`, `App.vue`) and says its own (`<html lang>`), and the sitemap
    has both.
- The front-end is a service of its own, `metaos-web` ([`docker/web.Dockerfile`](docker/web.Dockerfile),
  [`k8s/base/deployment-web.yaml`](k8s/base/deployment-web.yaml)): `./gradlew feBuild` (with `feInstall`, the
  devenv's Node and Yarn; CI runs `yarn build` itself) builds it into `fe/.output`, which Node runs. MetaOS itself serves no pages, only its API.
- Its runtime config (`nuxt.config.ts`) says where users sign in (`NUXT_PUBLIC_ISSUER`, the Keycloak issuer) and as
  which client, where MCP clients connect (`NUXT_PUBLIC_MCP_URL`), the site's public address (`NUXT_PUBLIC_SITE_URL`)
  and where its server finds MetaOS (`NUXT_METAOS_URL`), so one build works in every environment.
- The pages anyone may see (Home, Episodes, People, an episode's, a person's and an event's page, Events, Usage, Privacy) render on the server, as
  someone who isn't signed in sees them: the server asks the API without a token (`graphql.ts`), so every visitor gets
  the same page, which Cloudflare keeps for a minute and serves stale for ten while it's rendered again
  (`routeRules`'s `Cache-Control`; not in development). Not Nitro too: its swr serves what it kept however old, and
  renders it again behind it, so under Cloudflare a page was the one rendered at Cloudflare's previous ask. A page's data comes in it (`useFirstLoad` in [`fe/src/ssr.ts`](fe/src/ssr.ts), over `useAsyncData`;
  not in a `_payload.json` of its own, which a cache could keep apart from its page), and the browser hydrates it
  rather than loading it again. Going to a page in the browser, it loads there, as the signed-in user.
- keycloak-js starts once the page is hydrated ([`fe/src/plugins/auth.client.ts`](fe/src/plugins/auth.client.ts)), and
  a page loads again once the user is known to be on the team (`auth.team`: the realm role `metaos-user` is in their
  token), when what's the team's comes on top. Until then a page has to render in the browser as it did on the server:
  what depends on who's signed in waits for `auth.ready`, `auth.team`, `auth.member` or `auth.likelyTeam`, which are false there;
  dates are in the page's language and in Ogrodje's time zone (`dateLocale`, `TIME_ZONE`), whatever the browser's; and
  `navigator`, `location`, `document` and storage are read in `onMounted` or handlers only. Nothing may write
  module-level state on the server, which every request shares (`pageName` in `title.ts` is the browser's only).
- The team's pages, `/sessions/**`, `/search`, `/transcriptions`, `/clips`, `/youtube` and `/organizacije/**`, and the
  members' `/ideas`, render in the browser only (`ssr: false`), with `no-store` and `noindex`. Members who aren't staff
  see what everyone does on the team's, with a note on those pages (Members, below).
- A page from a cache that's over 30 s old loads its data again once it's shown
  ([`fe/src/plugins/rendered.ts`](fe/src/plugins/rendered.ts)), as live updates do after a break, since they didn't
  hear what changed meanwhile.
- For search engines and link previews, most of which don't run JavaScript, each page has its title, description,
  picture and canonical address in the server's page (`usePageTitle`, and `usePageMeta` in
  [`fe/src/seo.ts`](fe/src/seo.ts)), and an episode's and a person's page their schema.org data (`PodcastEpisode`,
  `Person`). [`fe/server/routes`](fe/server/routes) has `/sitemap.xml`, with every page anyone may see, and
  `/robots.txt`, which keeps crawlers off the team's pages and the API; and `/healthz`, for the probes. A not-found
  page answers 404 (`NotFound.vue`).
- The privacy policy, `/zasebnost` (ogrodje.si's address of it, which Google's sign-in consent screen links to;
  `PrivacyView.vue`), is in Slovenian, then English, as the old site's was, linked from the footer. It says what MetaOS
  does with people's data: who gets some of it (Cloudflare, Google, Sentry, Discord), what's kept in the browser,
  members' accounts and how long they're kept. A change to any of that, e.g. a new service or a new thing in
  `localStorage`, changes it too, in both languages, with the date it's effective from.
- Vision and mission, `/vizija` (OG-89; `VisionView.vue`), is Ogrodje's vision, mission, four foundations and rules of
  independence, linked first in the footer. Its copy is Ogrodje's own, in Slovenian, written in the view as the privacy
  policy's is (from the "Vizija in strategija 2027" draft), so it stays Slovenian under `/en/vizija` too, with a line
  in English that says so; only its title, footer link and description are in the messages. A change to the copy is a
  change to the view.
- Guest instructions, `/navodila` (OG-100; `NavodilaView.vue`), are what a guest should know before a recording, titled
  "Navodila za goste". Its copy is Ogrodje's own, in Slovenian, written in the view as the vision's is, so it stays
  Slovenian under `/en/navodila` too, with a line in English that says so; only its title and description are in the
  messages. It's linked from the footer, after Vizija (`app.instructions`).
- The API and MCP usage page (`/usage`) shows how to install the MCP server, and how each assistant gets its tools
  again once they've changed (`#refresh`, with their version), and lists its tools by hand, from
  [`fe/src/tools.ts`](fe/src/tools.ts) and their descriptions in the messages, which have to follow every change to
  the tools (see above), marking those members use too (`member`, `MEMBER_TOOLS`, which `UsageToolsTest` compares). It also shows how to
  use the GraphQL API with curl, with or without a token (a signed-in user copies theirs); its examples have to keep
  working as the schema changes.
- Data comes from the GraphQL API at `/graphql` ([`schema.graphqls`](src/main/resources/graphql/schema.graphqls),
  [`GraphQL.kt`](src/main/kotlin/si/ogrodje/metaos/GraphQL.kt)), through `fe/src/graphql.ts`. It's open to anyone, as
  some of it is public (`releasedEpisodes`, and `episode` and `person` for a released episode and the people on it); a
  bearer token says who is asking (`me`). What isn't public needs `metaos:read` and an approved user (realm role
  `metaos-user`, `Security.kt`): whole queries with `@PreAuthorize`, and fields that public episodes and sessions also
  have (history, comments, docs, addresses, ...) come back empty for anyone else. Changes (`Mutation`: comments of
  Discussions, linking Accounts, an episode's pictures, video and audio and links, creating and changing sessions,
  transcribing and cancelling, removing transcripts) need `metaos:write` and an approved user
  (`@approval.writes`).
- An episode's links (`Platform` in [`Episodes.kt`](src/main/kotlin/si/ogrodje/metaos/Episodes.kt)) are where it can
  be watched or listened to: YouTube, Spotify, Apple Podcasts, and four on Patreon, each set or cleared on its own
  (`set_episode_link`, `setEpisodeLink`): the full episode as video (`PATREON`, `patreonUrl`, the only one there was
  at first) or audio only (`PATREON_AUDIO`), and its bonus as video (`PATREON_BONUS`) or audio only
  (`PATREON_BONUS_AUDIO`). All four are optional and public; `EARLY_ACCESS` needs any one of them. The front-end shows only `patreonUrl` yet.
- The header ([`App.vue`](fe/src/App.vue)) is one row: the logo, the pages as tabs, and at the right Search and you
  (`UserMenu.vue`: your initials, which open your name, your page, your sign-ins (see Accounts) and Sign out; or
  Sign in, which asks Discord or Google); on narrower screens the tabs go to a row of their own under them. The tabs
  are in the order they're used (`pages`), and scroll sideways when they don't fit: Home, Episodes, Ideas (members'),
  People, Organisations (the team's), Events, Transcriptions, Clips and YouTube (the team's all three; Clips while the
  flag `clipper` is on). A new section, e.g. Partners or Analytics, is another tab there. A tab is
  underlined on its own pages too, Episodes on an episode's. "API and MCP usage" isn't a tab: the footer links to it,
  as do the sign-in prompts, and to the privacy policy. The user menu is a button that shows and hides its links, not an ARIA menu.
- Every page is named in the browser's tab and the server's page (`meta.title` in `fe/src/router/index.ts`, and
  `usePageTitle` from `fe/src/title.ts`, with `useHead`, for one about a thing, e.g. an episode's code and title) and
  has an `h1`, hidden where its tab names it. Going to another page moves focus to it and says its name in a live
  region (`App.vue`); a skip link leads past the header. Anything else is a not-found page (`NotFound.vue`, also an episode, session or person that isn't
  there), with where to go instead.
- A list loads behind rows like its own (`LoadingRows.vue`), so the page doesn't jump, and what didn't load says why
  with Try again (`LoadError.vue`); `graphql.ts` words errors so they say what to do, e.g. that it's for staff, as message keys (`UserError`) that `errorMessage(error, t)` says in the page's language. Dates are in the page's language (`dateLocale`), whatever the browser's.
- Home is what's being made for the team, and the latest releases for everyone (as a grid of `EpisodeCard`s, two rows
  of four, with "Join the professionals" under them, `JoinOgrodje.vue`, OG-109: two doors, as signing in and
  joining Ogrodje's Discord server are two things, neither of which does the other, built the same (its mark, name and
  sentence, four things to do there, its way in under a rule): membership on ogrodje.si, what a member does and the
  sign-ins, or for a member the same as links; and the chat on Discord, its channels by name, which opens its server,
  `DISCORD_INVITE` in `links.ts`, as the footer's and Events' do), and at its end, for everyone, Ogrodje's supporters and
  partners, large (`SupporterLogos.vue`'s `large`; see Organisations). Signed in, two columns: first what needs attention
  ([`fe/src/attention.ts`](fe/src/attention.ts): recording dates that passed, recordings in the next two weeks with no
  confirmed guest or doc, episodes recorded 60 days ago that aren't out, and episodes released 3 days ago that aren't on
  YouTube or Patreon), then the upcoming recordings and what's
  in production, a card a session with how far away it is (`SessionCard.vue`); at the side how many episodes are at
  each stage (`StageBar.vue`, a line each, which leads to Ideas or to Episodes with only that stage, `?status=`), the
  latest releases and what the team did lately (`RecentActivity.vue`), from `recentChanges`: the audit trail's latest
  changes, as `History.kt` tells them, each with what it's a change to, one person's close together as one entry
  (`recentActivity` in `activity.ts`), e.g. Created 28 episodes; the latest six, then Show all.
- The list pages (Episodes, Ideas, People, Transcriptions) are alike: a `PageHeader` (the name, how many, a line about
  what's listed, and what else the page does as a button at its end, e.g. Transcribe an episode), a `FilterBar`, then a
  section a group, its heading with how many (`.heading`), and rows under rules that line up from row to row, as the
  Episodes page's (`EpisodeRow`: the code in a column of its own, the title, a line about it, dates and links at the
  right); nothing in boxes. The `FilterBar` is a box that finds as you type, with `fold`, and `ChipGroup`s, or a
  `SelectFilter` where there'd be too many chips. They keep their filters and view in the address (`useQueryState`,
  `fe/src/query.ts`), so a link keeps them and the server renders them. While filtered, the header says how many are
  shown, e.g. 12 of 74, which screen readers hear; when nothing's left, `NoMatch.vue` says what was looked for, with
  Clear filters (`useClearQuery`). What they filter and group by is in [`fe/src/lists.ts`](fe/src/lists.ts), with tests,
  and happens in the browser on what's loaded.
- The look is one design system, written down in [`DESIGN.md`](DESIGN.md) (and `.impeccable/design.json`, for the
  Impeccable skill): neutral greys, Inter and the logo's pink, as the brand is in the episodes' pictures, not the
  interface. Its tokens are in [`base.scss`](fe/src/assets/base.scss): the greys, the type scale (`--text-*`, seven
  sizes), the radii (`--radius-*`) and the shadows of what floats; and its shared classes, `.button` (`.primary`,
  `.danger`, `.quiet`, `.small`), `.text-button` and `.input`. A component takes its values from them rather than
  writing its own, and a value they don't have is a new token, with what it's for, and a change to DESIGN.md.
- Pictures follow one set of rules ([`_pictures.scss`](fe/src/assets/_pictures.scss)): people round (`PersonAvatar`),
  things (episodes' pictures, artwork, photos) rounded, 6 px up to 56 px across and 8 px above, with a hairline edge
  inside; sizes from one scale (24, 32, 40, 56, 72, 96 px, and the grids' widths); a picture that isn't there is the
  same grey, with a card's code on it; dashed only where the team uploads one (Media, `ArtworkUpload`).
- Every page is in one frame, 1200 px wide (`--content-width`), the header's and the footer's too, so they don't jump
  between pages; running text keeps a measure of its own (`MarkdownText.vue`'s 680 px). The width goes to side panels,
  grids and tables.
- Episode titles lead to their pages, `/episodes/<code or ID>`, and for the team session labels to `/sessions/<ID>`:
  a workspace (`.workspace` in `page.scss`), as a person's page is too: what it is in its lead (its name, and its
  picture), the rest under it, and the facts in a panel at the right, beside them from the top (`FactPanel.vue`,
  `FactGroup.vue`, `Fact.vue`: dates, session, where to listen, and what needs attention by Home's rules,
  `episodeConcerns`), after the lead in the page, so under the name and above the rest on phones. Once the page's title
  has scrolled away, the panel, which stays in view, says what it's about: its cover, code and title (`PanelTitle.vue`,
  `useScrolledPast`), also a way back to the top; a session's says its date and name, and its main column has its
  episodes, photos and activity (`ActivityFeed.vue`, see Discussions).
- An episode's page ([`EpisodeView.vue`](fe/src/views/EpisodeView.vue)) is the episode as anyone sees it, with what's
  the team's on top of it, quietly: its title, and its thumbnail large (the team switches it to B and C, which it's A/B
  tested with); then who's on it (`PersonLine.vue`) and where to listen (the team copies each link with the quiet icon right of its
  button, `ListenLinks`' `copyable`), its summaries, folded when long
  (`FoldedText.vue`), and for anyone not signed in, a line to sign in. The panel at the right, which stays in view
  however tall it is (`FactPanel`'s `tall`, `useStickySide` in `scroll.ts`: without a scrollbar of its own, it scrolls
  along with the page till its end is in view and sticks there, and back up the same with its top), has the facts (when
  it aired, what it's spoken in, ...) and, for anyone not on the team, where on the page to go; on phones it comes after
  the thumbnail. The team gets, first in the panel, what needs attention and the episode's activity
  (`ActivityPanel.vue`, see Discussions), and under the facts "See it as the public does", which shows a released
  episode's page without what's theirs until they go back. At the end of the main column, Behind the episode
  (`BehindEpisode.vue`) is the team's: its transcript, pictures, and video and audio, each folded to a line that says
  what there is and what's missing (`pictureParts`, `mediaParts`, `transcriptsLine`), loaded once opened, and opened by
  a link to it (`#transcript`, `#pictures`, `#media`). Each comes once there's something to it: the pictures once it's
  recorded, has some or has titles to test, the video and audio once it's recorded, the transcript once there's a file;
  so an idea or a scheduled episode has none of it. While it's in the works, a part that misses something starts open,
  as that's the work left; released, all are folded. Then where it went out, once it's out (Distribution, `#distribution`). Last come its files (docs, Koofr and Dropbox folders, `#files`),
  not folded, as their links are what they're for. Its pictures (`EpisodePictures.vue`) are its titles with the
  thumbnails they're A/B tested with, its cover and web picture, its artwork marked with what each file is used as, and
  its photos. A released episode's page is anyone's; any other episode is the team's, and not found for anyone else, as
  one that isn't there. Chapters come once they're an episode's own (an agent writes them as a comment so far).
- A recording session has a name (e.g. AWS Community Day Adria 2026), apart from its location (the venue) and address;
  [`V29__session_names.sql`](src/main/resources/db/migration/V29__session_names.sql) named each one after its
  location to begin with. Without a name it goes by its location, else by its date, wherever it's labelled
  (`sessionName` and `sessionTitle` in `fe/src/episodes.ts`, the names `History.kt` gives sessions). Its page's
  heading is its name, with Recording session, its date and, where the name doesn't say it, its location under it, as
  an episode's code, show and stage are under its title (`.title .meta`, never above it); the team renames it
  there (`RenameSession.vue`), through the `updateSession` mutation (`SessionsGraphQL.kt`, with `metaos:write`, as
  `update_session` does over MCP; both through `Sessions` in `Sessions.kt`). `createSession` creates one, as
  `create_session` does; no page uses it yet.
- A session that won't happen is cancelled, not deleted
  ([`V45__session_cancellations.sql`](src/main/resources/db/migration/V45__session_cancellations.sql): `cancelled_at`,
  `cancel_reason`), so it stays where it was, with its episodes, docs and discussion, known to be off and why
  (`cancel_session`, `cancelSession`, and on its page Cancel session, `CancelSession.vue`). Its episodes that weren't
  recorded yet (IDEA, PLANNED, SCHEDULED, ON_HOLD) are cancelled with it, as an episode is (`CANCELLED`, which is
  still the Episodes page's, folded with those on hold); one to record another day is moved to another session first,
  as a cancelled session takes no episodes. One an episode was recorded in happened, so isn't cancelled. Reinstating
  it (`reinstate_session`, `reinstateSession`, Reinstate) takes both columns back, and its episodes that cancelling it
  cancelled back to the status they had, from the audit log, as restoring a session reattaches its episodes, unless
  their status or session changed since. Wherever a session is labelled it says it's cancelled (`sessionLabel`), and
  an episode still to be recorded in one, set back since, needs attention (`attention.sessionCancelled`).
- The Episodes page lists what's in the works (the team's) by stage, in the order episodes go through them (`byStage`
  in `lists.ts`), each with its recording session under its title, by its name, else its date, leading to its page
  (`EpisodeRow`, not under its session's own heading), with those on hold or cancelled folded at the end, then the
  released episodes by season, as a list (`EpisodeRow`, with its cover, square, or else its thumbnail: `listPicture`)
  or a grid of `EpisodeCard`s (`?view=grid`), by show and season; seasons older than the two latest show their first
  row until opened. `?status=` shows one stage, as Home's stages do, as a chip that turns it off (`FilterChip.vue`).
- Episode ideas (`IDEA`) have a page of their own, `/ideas`, from the `ideas` query, which needs a member's
  `metaos:read` (`MEMBER_READS`), as does its link in the header; the `episodes` query, and so the Episodes page, leaves them out. It lists them as the Episodes
  page lists what's in the works (`IdeaRow.vue`: its votes at its start, see Votes, the title, who it's with, who
  recommended it and when it was added in a line, its tiny summary, then when it's recorded and its files), a section a
  group, by how far along each is (`readiness`: in a session, with a guest, with candidates, no one yet), by who
  recommended it, or not at all, the newest or the most wanted first (`?group=votes`), and filtered by show and
  recommender (by their whole names, in a select, as two may share a first name; the team's only, as who recommended
  one is). It loads for members and staff, who vote there.
- The Events page, `/dogodki` (ogrodje.si's address of it, which links keep; `/events` is the live updates'), lists
  Slovenia's tech, developer and startup events as ogrodje.si's Dogodki page did, for anyone, in Slovenian, as the
  events are: Ogrodje's picks first, the soonest three, as cards (`EventPick.vue`: when it is, in the accent, Today
  and Tomorrow said, its title, who it's by and where), then by how soon they are (`byBucket`: Today, with what's on
  already, This week, Next week, the next two months, then Later; those past next week folded to their first five
  until opened or filtered), with links to each part under the filters (on phones a row that scrolls sideways). An
  event is a line of columns there (`EventRow`'s `part`, `rowWhen`): when it is first, as short as its part allows
  (a time today, a weekday in the two weeks, its date further off, its days when it's on for several), then its title,
  which opens its page (below), and an icon that opens where it's announced in a new tab, when it is (`eventTime` in [`fe/src/events.ts`](fe/src/events.ts):
  its times only where its source says it has them, in Ljubljana's time, where ogrodje.si took every time for summer
  time's), its organisation as a badge in its colours with its logo (a colour from its name where it has none; for the team, a link to its page), and
  where it is (its place and address, or either, else its organisation's venue; `placeLine`), which opens Google Maps but
  for one online (`mapUrl`; `EventRow.vue`, `MeetupBadge.vue`); promoted ones, Ogrodje's picks, stand out in the accent.
  Its heading's line says how many organisations' events it gathers (`eventOrganisers`); under them, that MetaOS gathers
  them from the organisers' public pages, and that Ogrodje doesn't organise them nor vouch for them. They're MetaOS's own (Events, below),
  through the `events` query: those that haven't ended, or started when they have no end, and aren't hidden. Under
  its heading, a `FilterBar` (OG-71): a box that finds by title, organiser and place, and a `SelectFilter` of the
  regions that have events, each with how many, then online and abroad (`regionOptions`, `inRegion`), and, where there are any, chips for all or Ogrodje's picks
  alone (`shownOptions`), all in the address (`?region=gorenjska`, `?show=promoted`, `?q=`), as the other lists'; an event with no region shows only under All regions. The team
  also gets the hidden ones, dimmed, and on each its region (`RegionSelect.vue`: Automatic, what its place or its
  organisation tells, or one chosen), Hide, Pick and Edit (Edit only for its own), Add event and Refresh; an
  organisation's form has its region too.
- The events are a calendar to subscribe to too, `/dogodki.ics` (iCalendar, [`fe/src/calendar.ts`](fe/src/calendar.ts),
  written by hand; `fe/server/routes/dogodki.ics.ts`, as the sitemap is): the upcoming events that aren't hidden, as
  the API gives them to someone who isn't signed in, filtered as the page is (`?region=gorenjska&show=promoted`; a
  region there isn't is a 400), in Slovenian only. Cloudflare keeps it a quarter of an hour (its own `Cache-Control`,
  not in development); apps are asked to read it every hour, and Google Calendar does when it likes. An event is its
  ID (`UID`, `<id>@ogrodje.si`), its times as instants in UTC, its place, its organiser, description and where it's
  announced, and its page. One without a start time is its days in Ljubljana, whole, to its end's day, as the page
  says them (`eventTimes`): ends are written several ways (the team's own at 23:59 of the last day, Katapult's at
  midnight as it starts, the iCal scraper's 00:01 to 23:59), and all are that day; only a scraper's `onlyDays` end, the
  day after the last, is a day too long, on the page too. An end without a time isn't made up: left out on the same
  day, and days later the event is its days. Add to calendar in the page's heading asks in which calendar
  (`CalendarMenu.vue`, a button that shows and hides its links, as the user menu), as no one link does it for all:
  Google Calendar's and Outlook on the web's own addresses that ask there to add it (`googleCalendarUrl`, and
  `outlookCalendarUrl`, Microsoft 365's and Outlook.com's apart, as each signs in only its own accounts), the app on
  the device (`webcal://`, Apple's or Outlook), or its address, copied; all with the page's region and picks, and the
  page names it (`<link rel="alternate" type="text/calendar">`). With `?event=<ID>` it's that event alone, a past one
  too but not a hidden one, as a file an app adds rather than subscribes to (`attachment`; no filters with it, and one
  that isn't there is a 404).
- An event's page, `/dogodki/<ID>` (`EventView.vue`, OG-68), is anyone's, a past one's too, but a hidden one's,
  which is the team's and not found for anyone else, as one that isn't there: a workspace, its title with its
  organisation's badge, Featured and Past in its lead; in its panel when it is (its weekday and date in Ljubljana, and
  its times where it has them, `eventSchedule`), where (a map for a place, online as text, and the organisation's
  usual venue said as such), a link to the organiser's page of it, the organiser (its logo, name, description
  and where it's online; its name leads to its website, for the team to its page), and More from this organiser (`moreFromOrganiser`:
  up to three of its organisation's other events that aren't hidden, those still to come the soonest first, then the
  past ones, the latest first, each with its date and whether it's past); its description in the main column, its
  paragraphs as written (`paragraphs`). Under where it's announced, Add to calendar adds it alone, unless it's over or
  hidden (`CalendarMenu.vue` with `eventLinks`): Google Calendar's, Outlook on the web's two and Yahoo's own pages that
  make an event of what their address says (`googleEventUrl`, `outlookEventUrl`, `yahooEventUrl`: when it is as the
  calendar has it, `eventSpan`, and the start of its description), or its file (`/dogodki.ics?event=<ID>`). The sitemap has the upcoming ones'. For link previews (OG-128) it has its title, a description (when, who by, where, then its
  own), its organisation's logo as `og:image` (the X card is large only for a wide one, `PageMeta.card`) and schema.org's
  `Event` (`eventData`). The Events page itself stays the upcoming
  ones.
- The People page, `/people`, lists everyone by name (Slovenian order, past a "dr."), from the `people` query: who they
  are, and links to their website and social profiles (`PersonCard.vue`). The team first, under rules as the rest, with
  their pictures large, their bios, and how many episodes they're on as what (`teamSummary`, e.g. 37 episodes as
  co-host, host and consultant; `kindOf` in `lists.ts`: anyone credited as host, co-host, producer, consultant or
  designer), then the guests in three columns under their letters, each with their latest episode's title and how many
  they're on, with an A–Z index (on phones a row of letters that stays at the top), then, folded, the candidates. Anyone
  not signed in gets only those on the released episodes, with only those episodes; candidates are the team's.
- People's names (on the People page and an episode's page, and who recommended an idea) lead to their pages,
  `/people/<handle>` (Blogs; `/people/<ID>` leads there), from the `person` and `personByHandle` queries: a workspace like an episode's, with how many episodes they're on as what
  in its panel, each also a filter (`?role=HOST`), and where they're online; what's coming up (the team's), their
  released episodes by season, as rows or cards, and the episodes they recommended. Anyone not signed in
  gets the page of someone on a released episode, as the People page lists them, with only those episodes.
- Search is the team's: signed in, the header has a Search button (`SearchPalette.vue`; also ⌘K, Ctrl+K and `/`),
  which opens a few of each kind over the page, and its See all the search page, `/search?q=`, with all of them by
  kind; the address keeps what's searched. A palette row starts with a 32 px picture (OG-110): an episode's cover or
  thumbnail, a person's avatar, an organisation's logo (an event's too, its organisation's), a calendar icon for a session. Both ask the `search` query, as does the `search` MCP tool:
  [`Search.kt`](src/main/kotlin/si/ogrodje/metaos/Search.kt) finds episodes, ideas too, people, recording sessions,
  organisations (archived ones too, by name, description and venue) and events (those still to come and those that
  ended in the last month, `EVENTS_SEARCHED_BACK`, hidden ones too, by title, organisation, place, date and
  description; the soonest first, which open where they're announced).
  An episode code, however it's typed (`s5e8`, `S5 E8`, `5x08`), or an ID is that episode alone, which ↵ opens; a
  season (`S04`) lists it. Otherwise every word has to start a word, or be in one, in an episode's titles, people,
  show, summaries (not the AI one) or session, a person's name or bio, or a session's name, place, address or date, an organisation's or an event's; case
  and diacritics don't matter (`fold`, also in `fe/src/search.ts`, which marks the words found). Each word counts the
  weight of the field it's best in (`SearchField`), and a row says why it was found when it doesn't show it.
- Users sign in with keycloak-js (`fe/src/stores/auth.ts`), straight to Discord or Google (`idpHint`). Once the page
  is hydrated it checks for a Keycloak session in a hidden iframe of `fe/public/silent-check-sso.html`, which is why
  MetaOS's pages may be framed by MetaOS itself (`X-Frame-Options: SAMEORIGIN`, in `routeRules`). Whether the user was
  on the team last time is kept in `localStorage`, as a hint only, read once the page is hydrated: while Keycloak is
  asked, the header keeps the team's tabs and pages their places, and the check waits longer before taking them for a
  guest. After 3 s a note under the header says it's checking (`checkingSlowly`), and when it gives up, that it
  couldn't confirm the sign-in, with Try again (`unconfirmed`), so the guest's page doesn't look like a sign-out.

### Members

Anyone signed in with a verified email is a member (OG-109, [`MEMBERS.md`](MEMBERS.md) says what each gets and why,
[`Members.kt`](src/main/kotlin/si/ogrodje/metaos/Members.kt), [`Profiles.kt`](src/main/kotlin/si/ogrodje/metaos/Profiles.kt)):
they see what's in the works and the ideas, vote on them, and keep their own profile; they change nothing else, and see
nothing that's the team's own.

- MCP: `/mcp` lets members in (`memberFor`), to `MEMBER_TOOLS` only: an advisor on `@McpTool` methods refuses any other
  to anyone signed in who isn't staff (`memberTools`; Iva's Discord calls too), and `MemberToolsFilter` takes the others
  out of a member's `tools/list`. Each member tool leaves out what's the team's when a member asks (`teamView()`: staff,
  or MetaOS itself with no one signed in). A new member tool is in `MEMBER_TOOLS`, `fe/src/tools.ts` (`member`),
  MEMBERS.md and `MembersTest`; a tool that's added isn't members' unless it says so.
- GraphQL: `MEMBER_READS` and `MEMBER_WRITES` (`@approval.memberReads`, `memberWrites`) where members may, e.g.
  `ideas` and `voteOnIdea`; `memberReads()` for what they get more of, e.g. `episodes` and `episode` in the works, and
  people on them (never candidates). The team's fields stay `signedIn()`'s, staff's.
- Their profile is the person they are (`Accounts.signedInPerson`, by their linked account or verified email): their
  bio and links (`updateProfile`) and their picture (`imageUpload`, `setPersonAvatar`, `removePersonAvatar`), through
  `Profiles.editable` (staff anyone's). Their name and email stay the team's. On their page, This is your profile, Edit
  profile (`ProfileEdit.vue`) and the picture's Upload and Remove (`PictureEdit.vue`).
- A member who isn't staff starts at most 20 picture uploads an hour (`metaos.images.member-uploads-per-hour`, counted in
  `image_uploads`, so across pods); staff any number.
- `MembersTest` has the rules over MCP and GraphQL; development and previews have `member` / `member`.

### Organisations

Organisations ([`Organisations.kt`](src/main/kotlin/si/ogrodje/metaos/Organisations.kt),
[`V35__organisations.sql`](src/main/resources/db/migration/V35__organisations.sql)) are Ogrodje's supporters and
partners, the companies people work at, and those whose events are on the Events page, Goo's meetups, merged into
them (OG-64): the start of its CRM. Finance is to build on them.

- An organisation has a name (unique, case-insensitive), a description, links (website, LinkedIn, X, Instagram,
  Facebook), a logo (`set_organisation_logo`, as an avatar is, Images), and its tier, as ogrodje.si's footer had them:
  `SUPPORTER` (Podporniki), `PARTNER` (Partnerji) or `NONE`. It's listed (`supports`, the `supporters` query) while its
  tier isn't `NONE`, from `support_started_at` (or always, without one) to `support_ended_at` (or for good), days in
  Ljubljana, both included. Its finance details, VAT ID, company ID, address and the person to contact there, are the
  team's. Soft-deleted, as people are (`list_deleted`, `restore_organisation`). Archived (`archived_at`, `archived`):
  listed apart, not among the supporters, and its events no longer gathered; nothing of it deleted.
- Where it announces its events (V36): its website, `meetup_url`, `eventbrite_url`, `ical_url` (http, https or
  webcal), `luma_url` and `kompot_url`, which the scrapers read (Events), and `discord_url`; its badge's colours on the
  Events page (`main_color`, the text's, and `background_color`, `#rrggbb`), and whether its events are gathered
  (`collects_events`: Goo's meetups, and one made with an event link but its website; not the rest). `goo_id` is the
  Hygraph meetup it was imported from, once, from Goo (OG-64; the import's gone since, OG-66).
- Its region (V39, `Region` in [`Regions.kt`](src/main/kotlin/si/ogrodje/metaos/Regions.kt), Events): where its events
  usually are, which one with no region of its own goes by. Told from its venue, each time that changes, never from
  its registered address, which is finance's; or the team's (`region_manual`), which a change to its venue leaves,
  until it's cleared. Merged, the kept one takes a region the team gave the other, where it has none.
- Its venue (V37: `venue_name`, `venue_address`, public, unlike its registered `address`): where its events usually
  are, which an event that doesn't say where it is goes by (`Event.place`: one with no address whose place is none, the
  organisation's name or the venue's, as some sources give them; one online keeps what it says), as GraphQL's
  `Event.place` and MCP's `place` have it, with `fromOrganisation`. Where it has none, MetaOS gives it the one most of its
  events say (`usualVenue`: one place, by its address, else its name, as many sources put the whole address there; at
  least two events and three in five, leaving out online ones), after each scrape.
- People work at them (`person_organisations`: a title, free text, and from when till when, days; again after they
  left, not twice at once), and they support episodes (`episode_organisations`, once each). Unlinking deletes those
  rows; the audit log keeps them, and `restore_link` brings them back. `History.kt` tells them on the episode's,
  person's and organisation's histories (`ChangeKind.ORGANISATION`), and Home's recent activity names organisations.
- One that's there twice (a partner and the Goo meetup it also was, a company under two names) is merged, by agents
  over MCP, with no page for it ([`OrganisationMerges.kt`](src/main/kotlin/si/ogrodje/metaos/OrganisationMerges.kt)):
  `list_duplicate_organisations` suggests pairs (the same name, one's name in the other's, the same website or another
  link), and `merge_organisations` (`dryRun` first) keeps one, with its name, and gives it what it hasn't got of the
  other's fields, then its people's work, supported episodes and events, moved rather than made again (those it has
  already are dropped: the same person there then with the same title, episode, or scraper's ID, whose pick and
  hiding it keeps), and soft-deletes the other. Where both have a field, the kept one's stays, and the answer lists it.
  The history tells what moved, on both, the person's and the episode's ("Moved Ana's work here from ..."); restoring
  the other brings it back empty.
- [`OrganisationsMCP`](src/main/kotlin/si/ogrodje/metaos/OrganisationsMCP.kt) and
  [`OrganisationsGraphQL`](src/main/kotlin/si/ogrodje/metaos/OrganisationsGraphQL.kt) have the same rules, in
  `Organisations`. Public: `supporters` (name, tier, website, logo) and `Episode.supportedBy`; with an organisation's
  released episodes only. The rest is the team's: `organisations`, `organisation`, `Person.organisations`,
  `Organisation.people`, the support dates and finance details, and every mutation (`metaos:write`).
- V35 seeded ogrodje.si's eight, by fixed IDs, and `OrganisationLogos` gives them their logos once the public bucket
  is there, from ogrodje.si's files in `resources/organisations` (Kaldi's SVG as a PNG): only to one nobody has
  changed, as its history has none, so a logo someone took off doesn't come back (`metaos.organisations.seed-logos`,
  off in tests).
- On the front-end ([`fe/src/organisations.ts`](fe/src/organisations.ts)): the supporters and partners at the end of
  Home, under their heading, the tiers in two columns with a rule between them (one under the other on phones), and
  in a line in the footer of every other page (`SupporterLogos.vue`, rendered on the server), each leading to its
  website. Logos only, in greyscale until hovered or focused, a word mark (twice as wide as tall) lower; the name is
  the logo's alt text and tooltip, and one without a logo is its name. Organisations'
  pages are the team's, in the browser only: `/organizacije` in Slovenian and `/en/organisations` in English, the one
  page with another word in each language (`LOCAL_PATHS` in `router/index.ts`), so links to them go by route name
  (`organisationPath`, `path({ name })`); the list by tier (`OrganisationsView.vue`), and an organisation's workspace
  (`OrganisationView.vue`): its logo and name, who works and worked there, the episodes it supported, and in its panel
  its support, links and finance details, and its events (Events): each link's last scrape, Refresh events, and its events with Add event. The team creates
  (`OrganisationForm.vue`), edits, archives and deletes them there. A released episode's page says Supported by its organisations
  (`SupportedBy.vue`: to their websites, for the team to their pages), and a person's panel where they work (the
  team's).

### Events

Slovenia's tech, developer and startup events, which MetaOS gathers from the organisations' links, as Goo
(github.com/ogrodje/goo) did, whose meetups are now organisations and whose scrapers are now MetaOS's
([`Events.kt`](src/main/kotlin/si/ogrodje/metaos/Events.kt), [`EventsSync.kt`](src/main/kotlin/si/ogrodje/metaos/EventsSync.kt),
[`V36__events.sql`](src/main/resources/db/migration/V36__events.sql), OG-64).

- An event is an organisation's, from a scraper (`source`, e.g. `MEETUP`, and its ID there, `external_id`, Goo's own,
  once an organisation) or the team's own (`MANUAL`): its title, description, link, start and end (instants, with a
  time of day only where `has_start_time` and `has_end_time` say), and where it is. The team hides one (`hidden_at`,
  not listed for anyone else) or picks it (`promoted_at`), which a scraper's keeps when it's found again; a scraper's
  changes only so, the team's own wholly. It has its audit trigger, so it's in the live updates; the organisation's
  history and Home's tell the team's changes (`ChangeKind.EVENT`), not the scrapers' (`metaos-workflows`).
- An event has a region (OG-71, [`Regions.kt`](src/main/kotlin/si/ogrodje/metaos/Regions.kt),
  [`V39__regions.sql`](src/main/resources/db/migration/V39__regions.sql)), which the Events page filters by: one of
  Slovenia's 12 statistical regions, as they are since 2015 and Wikipedia lists them (`Region`, by their Slovenian
  names), `ONLINE` or `ABROAD`. Postgres tells it from where the event says it is, `region_of(place, address)`, with
  `places`, a table of patterns by rank: abroad first (a few countries and cities, as Austria's postcodes have four
  digits too), then Pošta Slovenije's 478 postcodes, each with its post's region, then names (the municipalities, but
  those that are words too, e.g. Grad and Tabor, posts of more than a word, and towns as they're said, v Novi Gorici),
  as whole words, whatever the case and diacritics (`fold_sl`), the longest first, then a region's own name
  (Savinjske regije), last, as streets have them (Koroška cesta, in Maribor); a name that's online, with no address,
  is `ONLINE`. A postcode in a place is optional: where there is one it decides. MetaOS asks when an event's place
  changes (`Regions.of`, in `Events.keep` only for those that changed) and keeps the answer (`events.region`); the
  team gives any event one instead, a scraper's too (`region_manual`), which its scraper leaves, until it's cleared.
  One with none of its own, as it doesn't say where it is or says what tells nothing (Računalniški muzej), goes by its
  organisation's (`Event.region()`); with neither, it has none, and is listed only when no region is chosen. The
  migration's data says where it's from; a post's region is its municipality's, so a new post or municipality is a
  new row there. Its backfill wasn't audited, as nobody changed those rows.
- The scrapers ([`scrapers/`](scrapers/README.md)) are a service of their own, Goo's parsers in Kotlin, one pod with
  Playwright's browser beside it, which works on Temporal's task queue `scrapers` (`ScraperActivities`: MetaOS has the
  same interface by the same name, so changing one is changing both). `EventsSyncWorkflow` asks them for each link of
  every organisation that gathers events (not archived, `collects_events`), at once, keeps what they found
  (`Events.keep`: writes only what changed, nothing that ended over a year ago, `EVENTS_KEPT_FOR`; an event a
  scraper knew only the days of this time, `onlyDays`, e.g. as Tehnološki park Ljubljana's page didn't answer, keeps
  the times it has on those days, OG-75) and how each link
  went (`event_scrapes`, without an audit trigger: when, by which scraper, how many, or why it failed). A scraper whose
  IDs come from its events' URLs writes them one way (`normalised`: no `www.`, no slash at the end), and reads its site
  from one address, whichever of its addresses the link has: FRI's events were twice, from `https://www.fri.uni-lj.si/`
  and `https://fri.uni-lj.si` (OG-67, `FRIParser.homepage`, `V38__fri_duplicate_events.sql`). Every hour
  (`EventsSyncs`, `events-sync-<hour>`, so two pods start it once), and when the team asks, for all or one
  organisation (`refreshEvents`, `refresh_events`, the Refresh buttons; once at a time). Without Temporal, nothing's
  gathered, and Refresh says so (previews).
- An organisation's link is anyone's, so the scrapers fetch only public addresses (OG-97, `HttpWeb` in `Web.kt`): the
  host of every request resolves to public addresses alone, each redirect's too (at most 5, followed by hand), and a body
  over 10 MB is refused, not cut short; `webcal://` is `https://`. A parser takes a host by its name or its subdomains
  (`URI.onSite`), never by a substring, and reads only detail links on its own site. The pod's egress NetworkPolicy
  (`deployment-scrapers.yaml`) lets it reach DNS, Temporal and ports 80 and 443 on public addresses, nothing else.
- Goo's meetups and upcoming events were imported once (OG-64), and the import is gone since (OG-66): the
  organisations and events are MetaOS's own, and nothing reads Hygraph or Goo for them. The weekly Discord post runs in MetaOS (OG-65, see DEPLOY.md).
- MCP: `list_events` (also by `region`, and by `from` and `to`, written as `create_event` takes times: those on at some
  point between them, a day as its whole, so `from` and `to` the same day list that day's, ongoing ones included), `create_event`, `update_event`, `refresh_events` (`EventsMCP`), and the
  organisations' tools take the new fields, `region` too. GraphQL: `events(hidden)`, `event` (a past one too, for its page), `Event.moreFromOrganiser`,
  `eventsRefresh`, `Organisation.events` and `eventScrapes`, and `createEvent`, `updateEvent`, `refreshEvents`
  (`EventsGraphQL`), and `Event.region` and `Organisation.region`, with `regionManual`; the `events` query takes no
  region, as the page filters what it loaded. Public: the upcoming events that aren't hidden, and any one that isn't by its ID, with their
  organisations' names, logos and colours (`meetup`); the rest is the team's.
- `EventsTest` has the rules, `EventsSyncTest` the workflow in Temporal's test server against a stand-in scraper; the
  scrapers' own tests read saved pages.

### Authentication (Keycloak)

The MCP endpoint (`/mcp`) is an OAuth2 resource server. [Keycloak] from `compose.yml` is the identity provider /
authorization server, with realm `metaos`, which Terraform makes and keeps as it says
([`infra/keycloak`](infra/keycloak/README.md)), in development as in production. Keycloak persists into the
`keycloak` database of the `postgres` service (same credentials as the app, from `.envrc`); the one-shot
`keycloak-db-init` service creates that database when it is missing.

```bash
docker compose up -d keycloak   # http://localhost:8180 (admin console: admin / admin), with the master realm only
just keycloak adopt dev         # realm metaos, the first time (infra/keycloak/README.md)
just keycloak apply dev         # and after each change to infra/keycloak/realm; the first time with
                                # TF_VAR_google_client_secret=$GOOGLE_IDP_CLIENT_SECRET, for Sign in with Google
```

- MCP clients (Claude Code, MCP Inspector, ...) discover Keycloak via `/.well-known/oauth-protected-resource/mcp`,
  register themselves with Dynamic Client Registration and log the user in. The realm's Trusted Hosts policy takes
  redirect URIs on `localhost`, `claude.ai`, `claude.com`, `chatgpt.com` and Elysium's `agent.ogrodje.dev` only
  (`trusted_hosts`; never `*.ogrodje.dev`, whose previews run any branch's code), and they may add no mapper that
  writes a claim from the user's own fields (`registration.tf`).
- Members and staff: anyone who signs in with Discord or Google is a member (realm role `metaos-member`, one of the
  realm's default roles, so every user has it; `MEMBER_ROLE`), once Keycloak has verified their email: Google's it
  trusts, Discord users follow a link Keycloak mails them (`verify_email`, with SMTP: every Keycloak's, development's
  too, goes through `iva@ogrodje.si`, OG-61) before the sign-in goes through. A member sees what's in the works and votes on ideas, keeps their own profile and
  uses a few MCP tools ([`MEMBERS.md`](MEMBERS.md), Members below; `me`'s `member`). Staff, "approved
  users" in the code, are those an admin grants `metaos-user` (`APPROVED_ROLE`), which includes `metaos-member`: they
  get the team's data, changes and MCP (`me`'s `staff`; `auth.team` on the front-end, `auth.member` for members).
- Tokens need the `mcp:tools` scope; it also puts the MCP URL into `aud`, which the server checks. They also need a
  member's role and verified email (`memberFor`), and for all but the members' tools the realm role `metaos-user`,
  staff's (`APPROVED_ROLE` in `Security.kt`, also on `/graphql`'s team data and changes and the thumbnails): Keycloak
  can issue the scope to more than staff, e.g. a client registered through DCR for its own service account. The scope
  maps both roles, as a DCR client without full scope puts in a token only the roles its scopes map (`scopes.tf`). Test JWTs carry it with `claim("realm_access", APPROVED)`, and a member's
  roles with `MEMBER` (`TestTokens.kt`).
- The front-end signs users in as `metaos-ui`, a public client with PKCE. Its tokens carry `metaos:account`
  (`API_ACCOUNT_SCOPE`, which only lets the token into `/graphql`, e.g. for `me`), `metaos:read` and `metaos:write`
  (`API_READ_SCOPE`, `API_WRITE_SCOPE`: reading the team's data and changing it, e.g. comments); each puts the
  `/graphql` URL into `aud` (and doesn't get them into `/mcp`). They're the client's own scopes, not realm defaults, as
  MCP clients registering themselves could ask for any realm default. **A member's token has all three:** Keycloak
  gives every user a client's default scopes, whatever the scopes' role mappings (`infra/keycloak/realm/scopes.tf`),
  as a real member's token showed. So the scope never decides alone: `approvedFor` (`Security.kt`) wants
  `metaos-user` too, for `/mcp`, the team's data, every change and the thumbnails, and the tests sign members in with
  every scope (`AccountsGraphQLTest`'s `member`).
- Dev login: `dev` / `dev`.
- Every Keycloak sends its email (e.g. the links to verify an address) through Ogrodje's mail server as
  `iva@ogrodje.si`, which forwards to the bot's Gmail (OG-61): production's and development's alike, so a dev
  Keycloak's mail is real mail, from "Iva (dev)". Server, port, address and password are secretspec.toml's
  `KEYCLOAK_SMTP_*`, in both vaults; `just keycloak apply dev|prod` and CI pass them to Terraform. With it, the realm
  has users verify their email (`verify_email`). A realm Terraform adopted has Keycloak's mask, `**********`, as its
  SMTP password in the state, and then never sends the real one: `just keycloak smtp-password prod` does (OG-62,
  `infra/keycloak/README.md`, Secrets).
- A sign-in lasts 7 days without use and 30 days at most (`sso_session_idle_timeout`, `sso_session_max_lifespan`),
  and refresh tokens as long. Access tokens
  last 5 minutes; keycloak-js keeps them in memory and refreshes them before each request (`fe/src/stores/auth.ts`),
  and only signs the page out when Keycloak refuses the refresh token, not when it can't be reached.
- Sign-ins through Discord and Google are remembered, as with Remember me on Keycloak's login form, which they never
  see: 30 days without use and 90 at most (`remember_me` and its two timeouts in `realm.tf`).
  Otherwise Keycloak's sign-in cookie, `KEYCLOAK_IDENTITY`, went when the browser quit, and with it the front-end's
  only way back to the session, so users signed in again. MetaOS's own Keycloak provider does it
  ([`keycloak/remember-me`](keycloak/remember-me), Java, which `docker/keycloak.Dockerfile` compiles against the
  Keycloak it goes in; compose runs its `dev` stage), the last step of each identity provider's post-login flow
  (`identity_providers.tf`). A Keycloak without it, e.g. compose's before `docker compose up -d --build keycloak`,
  refuses the step.
- `METAOS_MCP_URL` (default `http://localhost:8080/mcp`) and `METAOS_API_URL` (default
  `http://localhost:8080/graphql`) must be the public URLs of `/mcp` and `/graphql`; they are used by both Keycloak
  (token audience) and the app (audience check); Keycloak has them from `infra/keycloak/<env>/main.tf`, which has to
  change with them. `METAOS_UI_URL` (default `http://localhost:5173`) is where the front-end is, for `metaos-ui`'s
  redirect URIs. `KEYCLOAK_ISSUER_URI` points the app at another realm.
- A change to the realm is a change to `infra/keycloak/realm`, planned and applied, never one made in the admin
  console, which the next apply would undo; only users and who has `metaos-user` are the console's. To start over in
  development (wipes all Keycloak data, including registered MCP clients):

  ```bash
  docker compose stop keycloak
  docker compose exec postgres sh -c 'dropdb -U "$POSTGRES_USER" keycloak'
  rm infra/keycloak/dev/terraform.tfstate*
  docker compose up -d keycloak && just keycloak adopt dev
  TF_VAR_google_client_secret=$GOOGLE_IDP_CLIENT_SECRET just keycloak apply dev
  ```

### Accounts

MetaOS knows who's signed in by their account: one per Keycloak user it has seen, by the token's `sub`, linked to the
person it is ([`Accounts.kt`](src/main/kotlin/si/ogrodje/metaos/Accounts.kt),
[`V25__accounts.sql`](src/main/resources/db/migration/V25__accounts.sql)). Keycloak links a user's sign-ins (Google,
Discord, ...) to one user, so they're one account; a person may have several, e.g. the `dev` user and a Google one.

- `AccountsFilter` writes a member's account down (staff's too) as their token says it (username, name, email), once the token
  says something new or a few minutes on, so most requests write nothing; each pod keeps what it last wrote.
- An account is linked by its verified email: when it signs in, or when a person gets that email (`create_person`,
  `set_person_email`), unless someone unlinked it. Users can't change their email in Keycloak, only admins
  (`infra/keycloak/realm/user_profile.tf`), and an admin turns on "Email verified" only for an address known to be
  theirs (`infra/keycloak/README.md`, Approving a user). Or by hand, only by `otobrglez@gmail.com` (`ACCOUNT_LINKER`,
  hardcoded; `CurrentUser.canLinkAccounts`): `link_account` and `unlink_account` (MCP), `linkAccount` and
  `unlinkAccount` (GraphQL); one linked to someone else has to be unlinked first. Links stay when emails change, and
  each link and unlink is in the person's history.
- `Accounts.signedInPerson()` is who "you" are (`whoami`, `me`, `my_episodes`, who recommended a new episode): your
  account's person, or, while it isn't linked and wasn't unlinked, the person with your verified email.
- Comments and the history name people through their accounts (`Accounts.people`, by `sub`) when they're shown, so
  linking an account names what it did before too.
- On the front-end: a person's page lists their sign-ins (`PersonSignIns.vue`) and the People page the accounts not
  linked to anyone (`UnlinkedAccounts.vue`, with `PersonPicker.vue`); only `canLinkAccounts` gets Link, Unlink and
  This is me. Your menu lists the realm's identity providers from Keycloak's Account API
  (`<issuer>/account/linked-accounts`, which `metaos-ui`'s tokens may call: they carry the `account` audience and
  `manage-account-links`), and links another one to your Keycloak user with keycloak-js
  `login({ action: 'idp_link:<alias>' })`, Keycloak's application-initiated action (the legacy `/broker/.../link` is off
  since 26.7.2); it falls back to the Account Console's Linked accounts.

### Audit trail

Postgres triggers ([`V6__audit_log.sql`](src/main/resources/db/migration/V6__audit_log.sql)) write every insert, update
and delete on the domain tables to `audit_log`, with the old and new row as JSON. `AuditingTransactionManager` tags each
read-write transaction with the signed-in user (`sub`, `preferred_username`), their OAuth client (`azp`) and the MCP tool
that started it; writes made any other way (psql, migrations) are logged without them. `AuditLog` reads it, for the
`get_history` and `list_recent_changes` MCP tools, for the history on the front-end's episode and session pages
(`History.kt`, which says each change in words, and what it's a change to, `ChangeKind`, so the front-end can group
changes without reading their words), for the latest changes on the home page (`recentChanges`, which leaves out
the sign-ins `AccountsFilter` keeps up to date), and for the MCP tool each comment was written with (Discussions).

A new table needs its own `<table>_audit` trigger, `AuditLog.history` needs to know about new link columns, and
`History.kt` how to say what a change to it means.

### Live updates

The front-end's pages show changes as they happen, without being reloaded. Each change the audit trail records also
goes out on Postgres's channel `metaos_changes`, as its table's name
([`V22__change_notifications.sql`](src/main/resources/db/migration/V22__change_notifications.sql)): when the transaction
commits, once a table, to every connection listening, so to every pod. [`Changes.kt`](src/main/kotlin/si/ogrodje/metaos/Changes.kt)
listens on a connection of its own, outside the pool, and passes it on to the browsers connected to its pod, as
Server-Sent Events at `/events`.

- `/events` is public and says no more than a table's name (`change`), or `resync` once it listens again after its
  connection to Postgres broke, as it may have missed some. Pages load their data again through `/graphql`, with their
  own token.
- It sends a comment every 25 s (`metaos.changes.heartbeat`), as Cloudflare hangs up after 100 s of silence, and ends
  its streams when the app stops, which graceful shutdown would otherwise wait out; the browsers connect to another pod.
  `metaos_changes_listening` and `metaos_changes_streams` say how it's doing.
- [`fe/src/changes.ts`](fe/src/changes.ts) keeps one `EventSource` for the app, and connects again when that gives up,
  e.g. on a 502 while MetaOS restarts. A page passes `useLiveRefresh` a quiet load: one that keeps what's shown until
  the new data is there (`keepUnchanged`, which keeps what didn't change as it was, so components keep their state),
  and leaves it be when it fails. It loads once for a burst of changes, and after the stream connected again; a hidden
  page loads when it's shown again, if anything changed or it was hidden for a minute (Koofr, Dropbox and Drive don't
  tell MetaOS what changed).
- Each tab's stream holds one of the browser's six connections to a host over HTTP/1.1, which `yarn dev` serves: with
  six or so MetaOS tabs open in development, the next tab's requests, its sign-in check too, wait for one to close.
  Production's HTTP/2 doesn't run out.
- A new table with an audit trigger is in it by itself. A new page that shows MetaOS's data should use
  `useLiveRefresh`, and, when anyone may see it, load what it shows first with `useFirstLoad` (Front-end).

### Discussions

Episodes (ideas too) and recording sessions have a discussion each, as on GitHub: comments in Markdown, oldest first,
by whoever was signed in, on MetaOS's pages or over MCP. They're the team's: writing one takes an approved user, and
`Episode.comments` and `Session.comments` are empty for anyone else, on released episodes too.

- A comment ([`V24__comments.sql`](src/main/resources/db/migration/V24__comments.sql)) is on one episode or one
  session, by ID, so it stays when they're deleted and comes back with them. It keeps its author's Keycloak user ID
  (`sub`), and goes by the name of the person their account is (see Accounts) when it's shown, else by their username
  then. At most 20,000 characters (`MAX_COMMENT_LENGTH`, also in `fe/src/comments.ts`).
- [`Comments.kt`](src/main/kotlin/si/ogrodje/metaos/Comments.kt) has the rules, for MCP and GraphQL alike: an approved
  user writes as themselves, on an episode or session that isn't deleted, and only the author edits (`edited_at`) or
  deletes. Deleting is soft (`deleted_at`): the comment leaves the discussion, and the history keeps that it was there.
- MCP: `list_episode_comments`, `list_session_comments`, `comment_on_episode`, `comment_on_session`, `edit_comment`
  and `delete_comment` (`CommentsMCP`). GraphQL: `commentOnEpisode`, `commentOnSession`, `editComment` and
  `deleteComment` (`CommentsGraphQL`), its first mutations, which need an approved user's token with `metaos:write`
  (`@approval.writes`).
- `comments` has its own audit trigger, so every comment, edit and delete is in the audit trail, and so in the live
  updates with no code of their own. `AuditLog.history` takes in an episode's or session's comments, which `History.kt`
  tells as "Commented" (with the start of its text), "Edited a comment" and "Deleted a comment". A comment's `tool`,
  shown as e.g. "MCP · comment_on_episode", is the MCP tool its insert in `audit_log` was made by
  (`AuditLog.creatingTools`); none on MetaOS's pages.
- On the episode and session pages, the discussion and the history are one Activity feed (`ActivityFeed.vue`), by
  day, oldest first, filtered to everything, the comments or the changes: the comments (`CommentCard.vue`), with Edit
  and Delete on your own, the changes, and a box for a new comment (`CommentEditor.vue`), with Write and Preview tabs
  like GitHub's. [`fe/src/activity.ts`](fe/src/activity.ts) merges them: one person's changes within 15 minutes of
  each other are one entry, each field from what it was to what it became (a status with each step), and a folder
  linked, unlinked and linked again linked once; writing and editing a comment that's shown are left out, as its card
  says so, deleting one isn't. The preview renders with `MarkdownText.vue`, as posted comments do; ⌘↵ sends. A
  comment's "commented <date>" links to it, its page's address with `#comment-<id>`: opened, the feed shows
  everything, scrolls to it once its comments are there, and outlines it.
- An episode's page has its activity in its side panel instead (`ActivityPanel.vue`), so it stays in view: a box to
  comment, closed to a line until it's pressed, then the latest five entries, the newest first, and Show all, every
  entry, filtered as the feed is. Each is a line or so, so the panel stays short: a comment's first lines in a box,
  which opens it whole (`CommentCard`, with Edit and Delete on your own, and Fold), as does a link to it, which the page
  scrolls to, the panel along with it; a change's headline, which opens what it changed, field by field.
  What others did since the viewer last opened the page is marked new (`isNew` in `activity.ts`), by when that was,
  which each browser keeps for each episode in `localStorage` (`metaos.seen.episode.<ID>`), so nothing's new the first
  time; one's own comments and changes never are.

### Votes

Members and the team vote ideas up or down, to say which they want recorded next (OG-99, OG-109,
[`Votes.kt`](src/main/kotlin/si/ogrodje/metaos/Votes.kt), [`V44__idea_votes.sql`](src/main/resources/db/migration/V44__idea_votes.sql)):
any member, staff too, as themselves (`requireMember`).

- One vote per user and idea, up (1) or down (-1), kept by the token's Keycloak user ID (`sub`), never an argument, and
  named through their account when shown, as comments' authors are. Voting again changes it, `NONE` takes it back (the
  row is deleted; the audit trail keeps it). It's one upsert, so two votes at once by the same user leave one row.
- Only an `IDEA` takes votes or changes to them, as its row says inside the vote's transaction (`FOR SHARE`, so it
  can't move on or be deleted in between: a status change waits for the vote, or the vote for it, and then sees it).
  Once it's planned (or on hold, cancelled, ...), its votes stay as they were, and its page shows the score it had.
- `Episode.votes` (score, up, down, `mine`, and the voters by name, ups first) is members' and the team's, batched for
  lists: empty for anyone not signed in, on released episodes too; the voters are the team's only, so members get none
  (`teamView`). GraphQL: `voteOnIdea` (`MEMBER_WRITES` and `MEMBER_READS`; `VotesGraphQL`). MCP: `vote_on_idea` (UP, DOWN or NONE), its shortcuts `upvote_idea` and `downvote_idea`, which cast that vote and change
  nothing if it's cast already, and `list_idea_votes` (`VotesMCP`); each is its own transaction, so the history names the one used.
- `idea_votes` has its own audit trigger, so votes are in the idea's history ("Voted up", "Changed a vote to down",
  "Took back a vote down", `ChangeKind.VOTE`), in Home's recent activity, and in the live updates.
- On the front-end ([`fe/src/votes.ts`](fe/src/votes.ts), `VoteControl.vue`): ▲ score ▼ at the start of each of the
  Ideas page's rows, whose Group by has Most wanted (`?group=votes`, `byVotes`); in an idea's panel, Votes, with Up and
  Down, the score and who voted, and once it's moved on the score it had. The score names the voters on hover. The arrows are 13.2px, and ease in on hover, pop when pressed
  and when the vote lands, and the score bumps when it changes; none of it moves with `prefers-reduced-motion`.
  `VotesTest` has the rules, the races too; `VotesGraphQLTest` who sees and casts them.

### Blogs

Writers' posts, at their own addresses on ogrodje.si (OG-143, [`Posts.kt`](src/main/kotlin/si/ogrodje/metaos/Posts.kt),
[`V57__blogs.sql`](src/main/resources/db/migration/V57__blogs.sql)). Staff write, and turn writing on for a member, one
by one (`people.writer`; `set_person_writer`, `setPersonWriter`, and Writing in their person's panel); a writer
publishes at once, and staff hide what shouldn't be there
(`hide_post`, with a reason its author sees). Writing is a person's, so a member gets it once the team has their person
(Members). MEMBERS.md has who gets what.

- Everyone's page is `/people/<handle>`, as an episode's is at its code: `people.handle`, lower-case letters, digits
  and dashes, 3 to 30, not one of the site's own words (`RESERVED_HANDLES`), which everyone has, made from their name
  by Postgres as they're added, however they are (`handle_for` and its trigger, V57, which also gave everyone there
  theirs; Hibernate reads it back, `@Generated`), the first that's free (`ana-novak`, `ana-novak-2`, never one someone
  had). `/people/<ID>` and a handle they had (`person_handles`) lead to it with a 301 (`personPath`, `isPersonId`); a
  query that names a person asks for their `handle`, so links go straight there. A writer's posts are under it,
  `/people/<handle>/<slug>`, and a slug a post had (`post_slugs`) leads to it too. `set_my_handle` changes one's own (a
  writer's), `set_person_handle` anyone's (staff's).
- A post (`posts`) is Markdown, with a title, a summary, a cover and its language (Slovenian or English). What its
  author writes is a draft (`post_drafts`, with a version, so a save that wasn't made on the latest is refused, not lost), which only they see,
  until it's published: published is what everyone sees, the draft its changes until they publish them again or discard
  them. Its slug comes from its title once it's first published, unless they give one. Unpublished, it stays theirs;
  archived (`archived_at`), it stays at its address, marked as no longer current, folded on their page, out of the feed
  and the sitemap, and takes no new votes; unpublishing takes it out of the archive. Deleted, soft.
- Pictures go in as any picture does (Pictures, `add_post_image`, `addPostImage`): published in the public bucket, as
  Markdown to put in the text or as its cover. Its page renders the text with `renderArticle` (`markdown.ts`): links and
  pictures as comments' are, pictures only from MetaOS's buckets.
- Members vote on published posts as on ideas (`post_votes`, Votes): not their own, not archived ones;
  `vote_on_post`, `upvote_post`, `downvote_post`, `list_post_votes`, `voteOnPost`, `Post.votes`.
- MCP (`PostsMCP`): writers' own tools are `WRITER_TOOLS` (`Members.kt`), listed only to writers, and marked on the Usage
  page (`writer` in `fe/src/tools.ts`, `UsageToolsTest`); an assistant publishes as its writer does, at once. GraphQL
  (`PostsGraphQL`): `posts`, `post`, `postAt`, `myPosts`, `hiddenPosts`, `personByHandle`, `Person.posts`, and their
  mutations, with `metaos:write`. Both tables of posts and their votes have audit triggers, so they're in the live
  updates and the histories (`ChangeKind.POST`, `History.kt`), and Home's recent activity links them.
- On the front-end ([`fe/src/posts.ts`](fe/src/posts.ts)): a writer's page puts their posts first (`PersonPosts.vue`,
  `PostRow.vue`): the latest large, with its cover, the rest as rows, the archived folded; then their released
  episodes, as On Ogrodje, a row of three cards until Show all or a role is picked (someone with no posts gets their
  episodes as ever); a post's page (`PostView.vue`, a workspace: its text in `MarkdownText`'s `article`, its votes, dates
  and author in the panel, and for its author Edit and Archive, for staff Hide), Write in a writer's menu (`/write`,
  `WriteView.vue`: their address and posts) and the editor (`/write/<id>`, `PostEditView.vue`: it saves 1.5 s after
  typing and on ⌘S, says when what's shown was saved elsewhere, and asks before leaving what it couldn't save). Pages
  anyone may see render on the server; `/write` is the browser's only, as the team's pages.
- Each writer has an RSS feed of their current posts, whole (`/people/<handle>/feed.xml`, [`fe/src/feed.ts`](fe/src/feed.ts),
  `fe/server/routes/people/[handle]/feed.xml.ts`, kept by Cloudflare a quarter of an hour; not found for someone who
  neither writes nor wrote); the sitemap has everyone's pages, at their handles, and the current posts.
- `PostsTest` has the rules, over MCP and GraphQL.

### Google (Drive and Gmail)

(YouTube is the bot's too, with a token of its own: see YouTube.)

MetaOS uses Google as a bot account, `iva.ogrodje@gmail.com`, through the "Desktop app" OAuth client "MetaOS" of
Google Cloud project `ogrodje-metaos` and Google's Java client libraries ([`Google.kt`](src/main/kotlin/si/ogrodje/metaos/Google.kt)).
Drive and Gmail have a refresh token each, from [`google/refresh_token.sh`](google/refresh_token.sh) `[drive|gmail]`:
Google revokes tokens with Gmail access when the account's password changes, and that shouldn't take Drive down too.

- **Drive** ([`Drive.kt`](src/main/kotlin/si/ogrodje/metaos/Drive.kt)): Ogrodje's folder is shared with the bot.
  `DocumentsMCP` has the tools and only touches what's inside the folder; docs are linked to episodes and recording
  sessions by Drive file ID (`episode_documents`, `session_documents`).
- **Gmail** ([`Gmail.kt`](src/main/kotlin/si/ogrodje/metaos/Gmail.kt)): the bot's mailbox - search, threads, drafts,
  sending. Not exposed as MCP tools.
- `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET`, `GOOGLE_DRIVE_REFRESH_TOKEN`, `METAOS_DRIVE_ROOT_FOLDER_ID` and
  `GOOGLE_GMAIL_REFRESH_TOKEN` (`.envrc`) turn them on; each is off without its refresh token. In production they come
  from `metaos-secret` (`k8s/set_secrets.sh`) and `metaos-config`.
- The refresh tokens don't expire with time. The `drive` and `gmail` health checks use them every hour, as Google
  drops tokens that go unused for six months, and report a revoked one there, in `metaos_<drive|gmail>_connected` and
  in the log.
- `GoogleDriveTest` and `GmailTest` run against the real account when its credentials are in the environment; Gmail's
  only makes and deletes a draft.

### Google Cloud Storage

MetaOS's own files (pictures, videos, anything) are in Google Cloud Storage, in project `ogrodje-metaos`, through
[`Storage.kt`](src/main/kotlin/si/ogrodje/metaos/Storage.kt). Unlike Drive and Gmail, this isn't the bot account: each
environment has two buckets, a private one and a public one, and its own service account, which can use only those two.
Terraform has them ([`infra/gcp`](infra/gcp/main.tf), its module `storage` once for each environment); `just
storage-key dev|prod` makes the service accounts' keys, which Terraform doesn't, so none is in its state. gcloud comes
from the devenv shell.

| Bucket                      | Service account       | For                                                                   |
|-----------------------------|-----------------------|-----------------------------------------------------------------------|
| `ogrodje-metaos-dev`        | `metaos-storage-dev`  | development and tests; `test/` is emptied after a day; no soft delete |
| `ogrodje-metaos-public-dev` | `metaos-storage-dev`  | the same, public                                                      |
| `ogrodje-metaos-prod`       | `metaos-storage-prod` | production; deleted and replaced files are kept 30 days; Autoclass    |
| `media.ogrodje.si`          | `metaos-storage-prod` | the same, public, at `https://media.ogrodje.si` through Cloudflare    |

Beside them, `ogrodje-metaos-pg-backups` (`infra/gcp/backups.tf`) has the Postgres backups of Elysium, the Vultr cluster
MetaOS moves to, with a service account of its own, `metaos-pg-backups` (`infra/elysium/README.md`, Backups).

- All are in Frankfurt (`europe-west3`). The private ones have public access prevention: MetaOS hands out signed URLs
  instead, which it signs with the key itself: `uploadUrl` starts a resumable upload, so big files, e.g. an episode's
  artwork (Pictures) and its video and audio, go from the browser straight to the bucket, without MetaOS in between,
  whole or in chunks; `copy` moves one inside the bucket the same way. Their CORS allows that from the front-end's
  origins, `Content-Range` and `Range` included. Uploads MetaOS didn't take (`uploads/`) are deleted after a day, a
  lifecycle rule (`infra/gcp/storage`).
- The public ones are for what everyone may see, e.g. episodes' thumbnails and people's avatars: anyone can read a file
  whose path they know (`allUsers` has `legacyObjectReader`, which is `storage.objects.get` only), but nobody can list
  them. Dev's is served by Google, at `https://storage.googleapis.com/ogrodje-metaos-public-dev/<path>`. Production's
  is named after its domain: `media.ogrodje.si` is a proxied CNAME to `c.storage.googleapis.com` in Cloudflare, which
  picks the bucket by the Host header. Two rules of the zone are for it: Configuration Rule `media: SSL Full`
  (Google's certificate is for `*.storage.googleapis.com`, which Full (strict) would refuse) and Cache Rule
  `media: cache`, which caches its files and tells browsers as their `Cache-Control` says, and nothing without one
  (errors). Smart Tiered Caching is on for the zone, so Cloudflare's data centres ask one near the bucket instead of
  each asking Google. The name, the rules and the caching are Terraform's (`infra/cloudflare`).
  Creating a bucket named after a domain needs whoever applies `infra/gcp` to be a verified owner of `ogrodje.si` in
  Google Search Console. A file deleted from it stays in Cloudflare's cache until it's purged there.
- `GOOGLE_STORAGE_KEY` (the service account's JSON key, on one line) and `METAOS_STORAGE_BUCKET` (`.envrc`) turn it on;
  it's off without the key. `METAOS_MEDIA_BUCKET` turns on the public one (`Media`), served at `METAOS_MEDIA_URL`, by
  default `https://storage.googleapis.com/<bucket>`. In production the key is in `metaos-secret`
  (`PROD_GOOGLE_STORAGE_KEY`, `k8s/set_secrets.sh`) and the rest in `metaos-config`.
- Keys don't expire. The `storage` health check uses the key every hour, on both buckets, and reports a deleted one
  there, in `metaos_storage_connected` and in the log.
- `GoogleCloudStorageTest` runs against the dev buckets when the key is in the environment, under `test/`.

### Pictures

Pictures everyone may see are copied to the public bucket ([`Images.kt`](src/main/kotlin/si/ogrodje/metaos/Images.kt)):
an episode's thumbnail, thumbnails B and C, which go with its alternative titles as they're A/B tested together, and its
web picture, the thumbnail without its words, for ogrodje.si, all 1920 × 1080; and its cover, 3000 × 3000, for podcast
apps; a person's avatar; an organisation's logo. One set of rules sets and removes them all, for MCP and GraphQL alike
([`ImageUploads.kt`](src/main/kotlin/si/ogrodje/metaos/ImageUploads.kt), OG-70), from wherever the picture is
(`PictureFrom`): Dropbox or Koofr (a place and a path), the web (an https URL on any public site, fetched as previews are,
by `PublicWeb`: public addresses only, checked at each redirect; Hygraph's too), or an upload, sent to the private bucket
(`imageUpload`, `start_image_upload`) or, over MCP, inline as base64 (`data`, up to 7 MB, `MAX_DATA_BYTES`). Uploads
are kept as `ImageSource.UPLOAD`, by their file's name.

- An episode's pictures are PNG or JPEG of exactly their size (`EpisodeImage`), as the Artwork folder in Dropbox has
  them, wherever they come from: anything else is refused, by its header before it's decoded, and also when MetaOS has
  the file already, e.g. as an avatar. Avatars may be any size, also WebP or GIF. Pictures set before the sizes were
  enforced stay as they are.

- A picture is at `images/<sha256>/`: `original.<ext>` as it came (PNG, JPEG, WebP or GIF, up to 50 MB and 40
  megapixels), and copies 320, 640, 1280 and 1920 px wide where it's wider, `<width>.jpg`, or `.png` when it's
  see-through somewhere (Thumbnailator; TwelveMonkeys reads CMYK JPEGs and WebP). Its path is its content's hash, so
  its files never change: they're served with `Cache-Control: public, max-age=31536000, immutable`. The same file is
  stored once (`images`, by `sha256`), however often it's used; setting a picture again after it changed where it came
  from makes a new one. One at a time, the download too, as a 3000 × 3000 cover takes some 400 MB to decode and
  resize; at a 1Gi limit, 17 at once got the pod OOM-killed, hence its 2.2Gi.
- `episodes.thumbnail_image_id`, `thumbnail_b_image_id`, `thumbnail_c_image_id`, `web_image_id`, `cover_image_id` and
  `people.avatar_image_id` point at them; nothing deletes an image or its files. `History.kt` names them by the file
  they were made from, e.g. "Thumbnail: ogrodje-vresGams-thumb1.png"; Hygraph's URLs have no file name, so the tools
  take one (`name`).
- GraphQL has them as `Image` (`thumbnail`, `thumbnailB`, `thumbnailC`, `web` and `cover` on `Episode`, `avatar` on
  `Person` and `EpisodePerson`), with the original's `sha256`, batched for lists; thumbnails B and C only for the team, as titles B and C are.
- Uploads: `imageUpload` (GraphQL) and `start_image_upload` (MCP, with the `curl` commands that send it) give a signed
  URL in the private bucket (`uploads/<id>`, PNG, JPEG, WebP or GIF up to 50 MB), where the browser or the agent sends
  the file itself; then `setEpisodeImage`, `setPersonAvatar` or `setOrganisationLogo` (and the MCP tools' `from: UPLOAD`
  with `upload`) publish it, an episode's refused at another size, and the upload goes either way. A file bigger than
  the size its upload started with is refused there (`image_uploads`, V49), as the signed URL doesn't hold it to it, and
  a member who isn't staff starts 20 an hour (Members). GraphQL's
  `setEpisodeImage` replaces a picture the episode has only with `replace`; MCP's always does. `artworkUpload`, the
  episode's page's before (OG-70), is deprecated. An episode's uploaded picture (an upload or `data`) is saved in the
  episode's first Dropbox folder too, unless the same content (Dropbox's content hash) is right in it or in a folder
  right in it, under another name ("(1)") when its own is taken; a read-only place or a missing folder only says so
  (`dropbox.error`). `removeEpisodeImage`, `removePersonAvatar` and `removeOrganisationLogo` take them off.
- On the front-end, Upload artwork in the episode's pictures (`EpisodePictures.vue`, which shows the team its five
  places) opens `ArtworkUpload.vue`, as a missing picture's place does, at its row: drop the episode's folder or
  pictures, or choose them, or one on its row. [`fe/src/artwork.ts`](fe/src/artwork.ts) reads each file's size from its
  header and its SHA-256, and places it by size and name (`-thumb1`/`-thumb-1`/`-thumbnail` A, `-thumb2` B, `-thumb3` C,
  `-web`, `-podcast`/`-cover`; the only square one is the cover), refusing what fits nowhere; the same file as the
  current one isn't sent. Upload asks once about every picture that would replace one, then sends them one at a time
  (`fe/src/uploads.ts`), each with its progress; one refused or failed holds nothing back, and Try again sends only that
  one. The front-end shows an episode's on its page (its thumbnail large, and to the team in `EpisodePictures.vue`) and
  avatars on the People, person and episode pages (`PersonAvatar.vue`, initials without one), with `srcset` from the
  copies (`fe/src/images.ts`), never the original, which may be 16 MB. Each of an episode's five has Remove, asked on
  its place (`RemoveAsked.vue`). A person's page and an organisation's give the team Upload (or Change) and Remove of
  the avatar or logo under their name (`PictureEdit.vue`, `uploadPicture` in `uploads.ts`), and a member those of
  their own avatar (Members).
- `ImagesTest` and `ImageUploadsTest` run against buckets in memory (`FakeStorage`), with fake Dropbox and Koofr.

### Artwork drafts

The team drafts an episode's pictures with an image model, Google's Nano Banana through OpenRouter, rather than wait
for the designer ([`Artwork.kt`](src/main/kotlin/si/ogrodje/metaos/Artwork.kt), [`ArtworkWorkflow.kt`](src/main/kotlin/si/ogrodje/metaos/ArtworkWorkflow.kt),
[`V48__artwork.sql`](src/main/resources/db/migration/V48__artwork.sql)), as transcriptions are made (Transcripts):
a generation is a row from when it's asked for till it ends (`QUEUED`, `GENERATING`, then `DONE` with how many it
made, `FAILED` or `CANCELLED`), in a workflow, `ArtworkWorkflow` (`artwork-<episode ID>`, so an episode's are drafted
once at a time), taking turns (`metaos.slots.artwork`, 2 episodes at once).

- What the model's shown: the episode's guests' avatars, as photos of them (none, and it's refused, as the model would
  make people up), and the four latest released episodes' pictures of each kind, as Ogrodje's style; told in English
  what the style is (`ArtworkPrompts`: the near-black, the yellow OGRODJE wordmark or the pink brackets, the people cut
  out and graded pink, grain), the title letter for letter, and the team's note. Each variant's web picture first, then
  its thumbnails (A, and B and C where it has those titles) and cover from it, inline, so a variant's pictures go
  together, as the designer's do. Each picture is an activity (`draftArtwork`), tried again when the model's busy; one
  the model refuses (`ImageGeneratorRefused`) is counted and left, and a generation with none fails.
- The model ([`ImageGenerator.kt`](src/main/kotlin/si/ogrodje/metaos/ImageGenerator.kt)): OpenRouter's Image API
  (`POST /images`), with agents' key (`OPENROUTER_API_KEY`, off without), `google/gemini-nano-banana-3` unless
  `METAOS_ARTWORK_MODEL` or the request says another (Nano Banana Pro, `google/gemini-3-pro-image`; Nano Banana 2,
  `google/gemini-3.1-flash-image`, cheaper); 16:9 at 2K (some 9 cents), the cover at 4K (some 15). It makes its own
  sizes, so each is scaled and cut in the middle to exactly the episode's picture's (`fitted`), a PNG.
- Drafts (`artwork_drafts`) are the team's, in MetaOS's **private** bucket (`artwork-drafts/<episode>/<generation>/`),
  with a JPEG 640 px wide beside each for pages (`previewUrl`), through links signed for a few hours: guests' faces
  that nobody picks never become public. Using one (`use_artwork_draft`, `useArtworkDraft`) sets it as the episode's
  picture of its kind, or another of its size (a 16:9 draft as any thumbnail or the web picture), through
  `ImageUploads.setEpisodeImage`, so it's published, saved in the episode's Dropbox folder and told in the history by
  its name (`S05E11-thumb1-draft2.png`); replacing one only when asked. Both tables have their audit triggers, for the
  live updates; the history leaves them out.
- MCP (`ArtworkMCP`): `generate_episode_artwork`, `list_artwork_generations`, `get_artwork_generation`,
  `cancel_artwork_generation`, `view_artwork_draft` (a JPEG, for the model to check a title letter for letter) and
  `use_artwork_draft`. GraphQL (`ArtworkGraphQL`): `artworkGenerations`, `artworkGeneration`,
  `Episode.artworkGenerations` (the team's), and `generateArtwork`, `cancelArtworkGeneration`, `useArtworkDraft`.
- On the front-end, Drafts is a tab of the episode's pictures (`ArtworkDrafts.vue`, [`fe/src/artworkDrafts.ts`](fe/src/artworkDrafts.ts)):
  Draft pictures (what, 1 to 4 variants of each, a note for the model, and about what it'll cost), then each generation,
  the latest first, with how it's going and Cancel, its drafts by variant, each with Use, or Use as another of its
  size, asked on its place when it'd replace a picture.
- The privacy policy says so: guests' avatars go to Google's model through OpenRouter.
- `ArtworkTest` runs the workflow in Temporal's test server against a stand-in model (`FakeImages`) and buckets in
  memory, over MCP and GraphQL. [`artwork/`](artwork/README.md) is the local experiment it came from, a script that
  drafts the same way from a shell.

### Video and audio

An episode's video and audio are the team's, in MetaOS's private bucket, not streamed: there to be handed on, e.g. to
patreon-gateway, transcription or a backup ([`MediaFiles.kt`](src/main/kotlin/si/ogrodje/metaos/MediaFiles.kt),
[`V30__episode_media.sql`](src/main/resources/db/migration/V30__episode_media.sql)). Each file is one of four kinds,
as Patreon has them (`MediaKind`): the full video and the full audio, one each, and bonuses as video or audio, any
number, each with a title; and a fifth, `CLIP`, a clip's final, one a format, which Clipper makes rather than the team
uploads, and which Video and audio's list leaves to Clips (see Clipper).

- The team uploads them from the episode's page as it does artwork: `mediaUpload` signs a resumable upload in the private
  bucket (`uploads/<id>`; its `size` a `Float`, as GraphQL's `Int` stops at 2 GB), the browser sends the file there
  itself in 16 MB chunks, going on from where Cloud Storage has it after the connection broke
  ([`fe/src/resumable.ts`](fe/src/resumable.ts)), then `addEpisodeMedia` makes it the episode's. Video is MP4 or MOV,
  audio MP3, M4A, WAV or FLAC (`MEDIA_TYPES`), up to 50 GB. A full one replaces the episode's only with `replace`, and
  the same file (Cloud Storage's MD5) isn't added twice; the upload goes either way.
- Once it's there, ffprobe reads what's in it from a signed URL, over HTTP range requests, megabytes rather than the
  file ([`MediaProbe.kt`](src/main/kotlin/si/ogrodje/metaos/MediaProbe.kt)): a video has to have video, an audio audio
  and no video, as a cover in an MP3 isn't video. Its whole answer is kept (`probe`, JSON), and what's shown in columns
  (`MediaInfo`: duration, container, codecs, size, frame rate, bit depth, colour, sample rate, channels, tracks, when
  and with what it was made). Then Cloud Storage copies it to `episode-media/<upload>/<name>` without it passing
  through MetaOS, downloaded as a file by its name (`Content-Disposition`). ffprobe reads only the formats MetaOS takes
  and only over https (or from disk, in tests), so a playlist uploaded as an MP4 doesn't make it fetch what it names.
  It's a static build in MetaOS's image (`docker/Dockerfile`) and in devenv; `FFPROBE` points at another, e.g. for an
  IDE that doesn't run devenv.
- Removing one (`removeEpisodeMedia`, `remove_episode_media`) deletes its row and, once that's in, its file;
  production's bucket keeps a deleted file 30 days, where only an administrator gets it back. The audit trail keeps the
  row, and `History.kt` tells it, e.g. "Uploaded the full video: S05E08.mp4", "Made bonus.mov the full video".
- GraphQL has them as `Episode.media` (none for anyone not on the team) and `mediaFile`, with `downloadUrl`, a link
  for an hour, signed as it's asked for. MCP: `list_episode_media` (with those links, e.g. for
  `set_patreon_post_media`), `update_episode_media` (title, or what it is, within video or audio) and
  `remove_episode_media`; MCP can't send gigabytes, so it doesn't upload.
- On the front-end, Behind the episode on its page has Video and audio (`MediaList.vue`): the full video and audio, a
  missing one opening the upload for it, then the bonuses, each with what ffprobe read (`infoLine` in
  [`fe/src/media.ts`](fe/src/media.ts)), Download and Remove (asked on its row). Upload video and audio
  (`MediaUpload.vue`, styled with `ArtworkUpload.vue` by `_upload-dialog.scss`) reads each file in the browser with
  mediainfo.js (MediaInfo in WebAssembly, loaded once a file is read), places it by what's in it and its name (the
  longest video the full video, the longest audio the full audio, `-bonus` a bonus), refuses what MetaOS doesn't take,
  warns about what looks wrong (a full video under 1080p, audio not at 44.1 or 48 kHz, a full audio not as long as the
  video), asks once before replacing, and sends one at a time; leaving the page while it's sending asks first. The
  episode's panel says when the full audio and video differ in length by more than 5 s (`mediaConcerns`).
- A full video MetaOS hasn't got is fetched from where it already is rather than uploaded
  ([`VideoSources.kt`](src/main/kotlin/si/ogrodje/metaos/VideoSources.kt),
  [`MediaImports.kt`](src/main/kotlin/si/ogrodje/metaos/MediaImports.kt),
  [`V52__media_imports.sql`](src/main/resources/db/migration/V52__media_imports.sql)): the videos right in the episode's
  Dropbox and Koofr folders and the folders right in them, then its session's, then its videos on YouTube as Google's
  export of the channel has them, as they were uploaded (`YOUTUBE_EXPORT`, see YouTube), then, where MetaOS has the
  export's token, its public and unlisted videos there that no export that can be fetched from has yet (`needsExport`:
  there's none, its links expired, or they were uploaded since), by their titles till then. Not Patreon's, since
  2026-12-16: patreon-gateway fetched them as Patreon's web app does, and Patreon turned it away too often; fetches of
  them before stay `PATREON` ([`V54__video_fetches_from_youtube.sql`](src/main/resources/db/migration/V54__video_fetches_from_youtube.sql)).
  Each is guessed the whole episode or not, and why: not by a word in its name (bonus, teaser, cam2, ...) or a camera's
  file name (C0001, GX010123), yes by its code or title, else the largest in the episode's folders; the session's only
  by name; a video on YouTube when it's the one the episode's YouTube link is to, or as long as its full audio, give or
  take 10 s; the best guess is what's fetched unless another is named (`list_episode_video_sources`,
  `episodeVideoSources`).
  `EpisodeVideoImportWorkflow`
  (`import-video-<episode ID>`, one an episode at a time, two at once, slot `imports`) streams it to the private bucket
  as a resumable upload, 16 MB a chunk through MetaOS's memory, never its disk, each chunk its heartbeat, so a try cut
  off goes on from what the bucket has (Dropbox's and Koofr's range requests, and the export's: a file
  stored in its ZIP from where its data starts, a deflated one inflated again from its start); then it's added as an upload
  is (`MediaFiles.addFetched`: ffprobe'd, copied), as the full video, never replacing one unless asked (`replace`), and
  `fetched_from` says where from ("Fetched the full video from Dropbox: S05E09.mp4"). A video on YouTube that no export
  has yet is `EXPORTING` first, holding no turn: the workflow asks Google for an export (YouTubeExports, as whoever
  asked for the fetch) once none is on and Google allows another, one a day, saying till when it waits for that
  (`exportAt`), then waits for it, asking how it's going after a minute, then ever less often, up to every ten
  (`metaos.imports.export-poll-*`), and goes on once it's read, with the file's name; it fails once one asked for
  since it started ended without its video (failed, expired, or read without it), as another wouldn't have it either.
  Where nothing MetaOS can fetch is the whole episode, it names the episode's videos on the channel, each with its page
  in YouTube Studio (`VideoSources.inStudio`, links in the panel), where a person downloads it (⋮, Download: at most
  720p, five times a day a video) to upload to MetaOS, which keeps it in Cloud Storage, as Google's export doesn't
  reach Ogrodje's channel (YouTube, below); S05E10, S05E11 and S05E12's were so, 2026-12-16 (`... (YouTube 720p).mp4`).
  Nothing downloads from YouTube by itself, and nothing new goes to Koofr (Koofr).
  Its rows (`media_imports`: `EXPORTING`, `QUEUED` with its place in line, `FETCHING` with how much, `PROBING`, then
  `DONE`, `FAILED` with why, `CANCELLED`) have their audit trigger, so pages see them go. A URL is fetched as previews
  are, public addresses only, at each redirect.
  MCP: `fetch_episode_video`, `list_media_imports`, `get_media_import`, `cancel_media_import` (`MediaImportsMCP`);
  GraphQL: `fetchEpisodeVideo`, `mediaImports`, `cancelMediaImport`, the team's, changes with `metaos:write`. A missing
  full video's row in Video and audio has Fetch from YouTube, Dropbox or Koofr (`VideoFetch.vue`,
  [`fe/src/videoImports.ts`](fe/src/videoImports.ts)): what was found, the best guess chosen (one Google is to export
  says so, and that it takes hours), then how it's going.
  Every released episode's missing full video is fetched from the export at once (`fetch_missing_episode_videos`,
  `fetchMissingEpisodeVideos`, with `dryRun`; the YouTube page's Fetch all missing videos): each in a fetch of its own,
  never replacing one, leaving those with their full video, with a fetch on, or whose videos in the export don't look
  like the whole episode, each with why; not those the export hasn't, which it doesn't export again. `MediaImportsTest`
  runs it against a bucket in memory and stand-ins for Dropbox and Koofr; `YouTubeExportsTest` the export's, and
  waiting for one.
- `MediaFilesTest` runs against a bucket in memory with ffprobe's answers as its files (`FakeProbe`); `MediaProbeTest`
  runs ffprobe itself where FFmpeg is installed, also on a file in the dev bucket with its key;
  `GoogleCloudStorageTest` sends a file in chunks and copies it in the dev bucket.

### Distribution

Where an episode went out once it was released: its own links and the posts that promote it, e.g. on Discord, LinkedIn,
Facebook, Reddit or Monitor, logged by people and agents alike ([`Distributions.kt`](src/main/kotlin/si/ogrodje/metaos/Distributions.kt),
[`V34__distributions.sql`](src/main/resources/db/migration/V34__distributions.sql)). They're the team's: none for anyone
else.

- An entry is a URL on a channel (`Channel`: told by its host, a subdomain too, else `OTHER`, which goes by its page's
  site name; Mastodon by hand), with a title and a note someone gave it, when it went out (`posted_at`, a day in
  Ljubljana or a time), who added it, and its page's preview. A post's URL is kept without tracking (`utm_*`, `fbclid`,
  `si`, ...; `distributionUrl`), once an episode: the same URL again, however it's written, is the entry it has.
- The episode's links are entries too (`platform`), which follow its link columns: every change to a link goes through
  `Distributions.setLink` (`set_episode_link`, `setEpisodeLink`), which makes, changes or removes its entry, or makes the
  post with its URL the link. Removing a link's entry clears the link, and changing its URL changes the link; its channel
  is its platform's. V34 made entries of the links episodes had. The history tells the posts ("Shared it on LinkedIn",
  `ChangeKind.DISTRIBUTION`), not the links, which the episode's changes tell, nor the previews (`AuditLog`).
- The preview is a workflow's, `DistributionPreviewWorkflow` ([`DistributionPreview.kt`](src/main/kotlin/si/ogrodje/metaos/DistributionPreview.kt),
  `preview-<id>`), started once the entry is in, or its URL changed, or asked for again (`refresh_distribution_preview`,
  Refresh), and every ten minutes for those still waiting (`DistributionPreviews.startPending`), e.g. without Temporal.
  It reads the page's OpenGraph tags, else Twitter's, else its title (jsoup), a YouTube video's from YouTube's oEmbed (its
  pages ask Europe to consent first), and copies its picture to the public bucket (`Images.publish`, as the networks'
  own picture URLs expire). A page that's busy or down (429, 5xx) is asked again a few times; one that won't say, e.g.
  LinkedIn's 999 or a login wall, isn't (`PreviewUnavailable`), and the entry says why. It keeps the preview it had
  until a new one is there.
- It's the first thing MetaOS fetches from anywhere on the web, so `PublicWeb` fetches over https only, from public
  addresses only (`isPublicAddress`: not loopback, private, link-local, e.g. the metadata server, the tailnet's
  100.64.0.0/10 or IPv6's unique local ones), checked again at each of up to four redirects, within 20 s and a megabyte
  of a page. `metaos.previews.allow-local` lets tests fetch from a stand-in server; never set it elsewhere.
- MCP: `list_episode_distributions`, `list_distributions` (every episode's, the latest first, by channel and since),
  `add_episode_distribution` (with `link`, the URL becomes one of the episode's links), `update_episode_distribution`,
  `remove_episode_distribution` and `refresh_distribution_preview` (`DistributionsMCP`). GraphQL: `Episode.distributions`,
  `distributions`, and `addDistribution`, `updateDistribution`, `removeDistribution` and `refreshDistributionPreview`,
  with `metaos:write` (`DistributionsGraphQL`).
- On the front-end, Distribution in Behind the episode (`#distribution`, [`DistributionList.vue`](fe/src/components/DistributionList.vue),
  [`fe/src/distribution.ts`](fe/src/distribution.ts)), once it's in early access or released or has entries, folded to a
  line of where it is and how many posts: Released on, its links, then the posts, the latest first, each with its
  preview's picture, title and site, when it went out (a link: when the episode aired), who added it and its note, and
  Refresh, Edit and Remove (asked on its row); under them, a form to log another, its channel told as it's typed. Home
  and the episode's panel flag one released `DISTRIBUTED_DAYS` (3) days ago that isn't on YouTube or Patreon, by its
  links or its distribution (`onYouTubeOrPatreon` in `attention.ts`).
- `DistributionsTest` has the rules, the links and the history, over MCP and GraphQL; `DistributionPreviewTest` the
  workflow in Temporal's test server against a stand-in server, and `LinkPreviewsTest` the parsing, the addresses and
  the channels.

### Workflows (Temporal)

What takes long, waits on others or has to happen in order, MetaOS does as durable workflows on [Temporal]
([`Workflows.kt`](src/main/kotlin/si/ogrodje/metaos/Workflows.kt)), through its Spring Boot integration
(`io.temporal:temporal-spring-boot-starter`, `temporal-kotlin`): Temporal keeps each workflow's every step and runs it
to the end through restarts and deploys, retrying what failed.

- MetaOS is the worker, on task queue `metaos` (`WORKFLOWS_QUEUE`): its workflows are classes in this package
  (`@WorkflowImpl`, which Temporal makes, not Spring), its activities its own beans (`@ActivityImpl`), so an activity
  uses what MetaOS has (its bucket, its repositories) and a workflow's code stays deterministic. Workflows' arguments
  are Kotlin data classes, through Jackson 2 with its Kotlin module (`temporalDataConverter`; temporal-kotlin's
  `KotlinObjectMapperFactory` calls a constructor Jackson 2.21 no longer has).
- `TEMPORAL_ADDRESS` (`spring.temporal.connection.target`) turns it on; it's off without, as Temporal's own
  auto-configuration is, and so is what needs it (`@ConditionalOnTemporal`). In development it's compose.yml's
  `temporal`, Temporal's development server with its UI at http://localhost:8233: `TEMPORAL_ADDRESS=localhost:7233`.
  The `temporal` health check asks its frontend every hour; it's not in the app's readiness, so MetaOS answers while
  Temporal is down.
- In production, Temporal is a server of its own in `metaos-prod`
  ([`deployment-temporal.yaml`](k8s/base/deployment-temporal.yaml), `temporalio/server`, 1.33.0), all its services in
  one pod, configured by environment variables alone (its embedded config template), in databases of the shared CNPG
  cluster: `metaos_temporal` and `metaos_temporal_visibility`, owned by role `metaos_temporal`, as Keycloak's are
  (`k8s/set_secrets.sh`). Its `schema` init container (`temporalio/admin-tools`, the same version) sets their schemas up
  the first time and updates them after an upgrade, before every start; the Job `temporal-namespace` makes namespace
  `default` (two weeks' retention). MetaOS's two pods are its workers (`TEMPORAL_ADDRESS=temporal:7233`). Nothing signs
  in to Temporal, so a NetworkPolicy lets only `metaos-prod`'s pods reach its frontend, and Prometheus its metrics
  (ServiceMonitor); its UI (`temporalio/ui`) is at https://metaos-temporal.ogrodje.dev, behind Cloudflare Access for
  the team (`infra/elysium/factory/metaos_uis.tf`), as nothing in it signs anyone in.
  Upgrades go one minor version at a time, server and admin-tools together (k8s/README.md).
- What an activity changes is in the audit log as whoever asked for the workflow, through client `metaos-workflows`
  (`actingFor`, `AuditingTransactionManager`), as nobody's signed in in a worker's thread.
- What only so many may do at once, whichever pod asks, takes turns
  ([`Slots.kt`](src/main/kotlin/si/ogrodje/metaos/Slots.kt)): a workflow for each thing, `slots-<resource>`
  (`SlotsWorkflow`), hands its turns out in the order they're asked for, up to its limit (`metaos.slots.<resource>`),
  and the next when one is given back. A workflow waits for its turn on Temporal, holding nothing in MetaOS (`withSlot`,
  in a `SlotHolder`), and gives it back when it's done, fails or is cancelled; one that ends without giving it back
  (terminated) has it taken back at the next check, every ten minutes (`metaos.slots.check-every`). The slots end when
  no one holds or waits for a turn, and the next ask starts them again. Each provider's transcriptions take turns, 5 at
  once (`google`, `soniox`; Soniox lets the organization run 10), agents, 2 (`agents`), and Clipper's renders and
  analyses, 1 (`clipper`).
- A workflow that waits on something outside, e.g. a provider's transcription, waits on Temporal's timer between quick
  checks, rather than in an activity that would hold one of the worker's 200 slots (and a thread) while it sleeps.
- Tests run workflows in Temporal's test server, in memory (`spring.temporal.test-server.enabled`, `TranscriptionTest`).

### Agents

Agents are workflows too ([`Agents.kt`](src/main/kotlin/si/ogrodje/metaos/Agents.kt)): `AgentWorkflow` runs an
`AgentTask` (what it is, what to do, which of MetaOS's MCP tools it may use) with Spring AI's `ChatClient`, through
Temporal's Spring AI plugin (`io.temporal:spring-ai`, Public Preview), which makes each model call and each MCP tool call
an activity: an agent a restart interrupts goes on from its last step. Other workflows start one as a child. Two work
at once (`metaos.slots.agents`, `METAOS_AGENT_SLOTS`; see Workflows), as each reads a whole transcript through a model,
which costs; the rest wait their turn.

- The model is any of OpenRouter's, through Spring AI's OpenAI client (`spring.ai.openai.base-url`, OpenRouter speaks
  OpenAI's API), `anthropic/claude-sonnet-5.5` by default (`METAOS_AGENTS_MODEL`) or the task's own. `OPENROUTER_API_KEY`
  turns agents on; workflows skip what agents do without it. Spring AI doesn't retry (`max-retries=0`), Temporal does.
- Their tools are MetaOS's own MCP tools, at its own `/mcp`, through Spring AI's MCP client (`spring.ai.mcp.client`,
  connected when first used, and not offered as MetaOS's tools in turn), as Keycloak's `metaos-agents`: a confidential
  client whose service account is approved (`infra/keycloak/realm/agents.tf`), with a token by client credentials
  (Spring Security's OAuth2 client, `METAOS_AGENTS_CLIENT_SECRET`; production's is `PROD_METAOS_AGENTS_CLIENT_SECRET`,
  `just keycloak output prod -raw agents_client_secret`, through `k8s/set_secrets.sh`). Without it Keycloak refuses them
  ("Client failed to initialize listing tools", as production's first did, 2026-12-16), so finding moments refuses at
  once. So the tools check, audit and attribute what agents do as for anyone: service-account-metaos-agents, MCP · its
  tool. A task names the tools it may use; it gets no others.
- Temporal's plugin 0.1.1 finds MCP clients only as beans of their own, while Spring AI keeps them in a list, so MetaOS's
  is a bean of its own too (`agentsMcpClient`); its main branch finds both.

### Transcripts

An episode's video and audio are transcribed by a speech-to-text provider, Google's Speech-to-Text or Soniox
([`SpeechToText.kt`](src/main/kotlin/si/ogrodje/metaos/SpeechToText.kt),
[`Soniox.kt`](src/main/kotlin/si/ogrodje/metaos/Soniox.kt)), in a workflow, `TranscriptionWorkflow`
([`Transcription.kt`](src/main/kotlin/si/ogrodje/metaos/Transcription.kt)): its ID is the file's and the provider's
(`transcribe-<media ID>-<provider>`), so a file has one transcription at a time by each. The workflow does the work;
[`Transcriptions.kt`](src/main/kotlin/si/ogrodje/metaos/Transcriptions.kt) has the rules, for MCP (`TranscriptsMCP`),
GraphQL (`TranscriptsGraphQL`) and the Transcriptions page alike, as Sessions and Comments do theirs.

- A transcription ([`V33__transcriptions.sql`](src/main/resources/db/migration/V33__transcriptions.sql)) is a row from
  when it's asked for till it ends, which the workflow keeps up to date as it goes: `QUEUED` (waiting for its turn at
  the provider, its place in line from the provider's slots), `STARTING`, `RECOGNIZING` (with how far the provider got,
  by tens, where it says), then `DONE` (with the transcript it made), `FAILED` (with why) or `CANCELLED`. Its audit
  trigger puts it in the live updates, so pages see it change; an episode's history leaves it out, as its transcripts
  say what was transcribed. One is on by a provider for a file at a time (a unique index, as its workflow's ID).
  Temporal runs it; one on whose workflow ended without saying so (terminated) is marked failed when it's next listed,
  telling a run that started for it from one that hasn't yet (`ended`).
- Cancelled, the workflow stops, asks the provider to stop too (Google cancels its operation, Soniox deletes the
  transcription; it may not have time to), gives its turn back and marks the row; the file keeps the transcript it had.

- A provider is a `SpeechToText` (its name, `google` or `soniox`, and model): it starts on a file in the bucket, with
  what the episode tells about it (`SpeechHints`: its title, show and people, to spell names), says when it's done,
  leaving what it heard in the bucket as it answered, and reads that as its own pieces, each with its words and when
  they were said (`heard`). `SpeechProviders` has them by name; `transcribe_episode` says which (`provider`), else
  `metaos.speech.provider` (`METAOS_SPEECH_PROVIDER`, `google`); each transcription keeps who heard it and with which
  model. Another provider is another `SpeechToText`, whose `heard` puts its answer in the same terms.
- Google's Speech-to-Text: Slovenian lowercase and unpunctuated, no speakers, a minute a piece, in the EU, $0.96 an
  hour of audio, or $0.18 in a batch. Soniox: punctuated, its speakers told apart (`Speaker 1`, ...), in Ogrodje One's
  region, the United States, about $0.10 an hour (its context a little more).
- A provider transcribes 5 files at once (`metaos.slots.<provider>`, `METAOS_GOOGLE_SLOTS`, `METAOS_SONIOX_SLOTS`), from
  its start till it's done; the rest wait their turn, in order, `QUEUED` with their place in line
  (`get_episode_transcript`). Saving and the chapters don't hold a turn. A provider that's too busy to start (429) or
  down is asked again after 30 s, then ever less often, up to every 10 minutes, for 6 hours; one that refuses isn't.
  Then the workflow asks it how it's going after 30 s (`metaos.transcription.poll-every`), then ever less often, up to
  every 5 minutes, waiting on Temporal's timer in between (`recognize`), for 26 hours at most.
- Google: Speech-to-Text's batch recognition reads the file from MetaOS's private bucket itself (its service agent may,
  in the project's buckets) and writes what it heard next to it, under `transcripts/<media ID>/<run>/`, as JSON (not as
  subtitles, which take word timestamps): minutes for an episode, or up to a day in a batch (`DYNAMIC_BATCHING`) for a
  fifth of the price, $0.016 or $0.003 a minute. MetaOS starts it as the bucket's service account
  (`roles/speech.client`, `infra/gcp/storage`).
- An episode is spoken in its show's language (`Show.language`, [`V31__show_languages.sql`](src/main/resources/db/migration/V31__show_languages.sql),
  `create_show` and `update_show`): Slovenian (`sl-SI`, also without a show), but Borderless's English (`en-GB`, as
  the team transcribed it before).
  That's what it's transcribed as, unless `transcribe_episode` is told another (`language`), and what the agent writes
  in.
- The model is `long`, as the team used it in Speech-to-Text's console (project sandbox) before MetaOS, but in
  location `eu` (`eu-speech.googleapis.com`, which keeps the audio in the EU), in the episode's language alone (an
  alternative `en-GB` heard Slovenian as English gibberish), on the first channel (the episodes' are mixes of the same,
  which separately were billed twice), with what the model can do for the language turned on, as Google's Locations
  API says (`features`): word timestamps, and punctuation, which `long` has for English but not for Slovenian, so
  Slovenian transcripts are lowercase and unpunctuated. Chirp 3, which punctuates Slovenian, heard a 13-minute episode
  as one stretch and looped ("v spet v spet ..."). No Google model tells speakers apart in Slovenian. Its pieces are
  its results, each from its first word (`googleHeard`). `METAOS_SPEECH_LOCATION` and `_MODEL` change them.
- Soniox ([`Soniox.kt`](src/main/kotlin/si/ogrodje/metaos/Soniox.kt)): its async transcription (`stt-async-v5`,
  `METAOS_SONIOX_MODEL`), on with `SONIOX_API_KEY` (`.envrc`; in production `metaos-secret`, `k8s/set_secrets.sh`). It
  fetches the file itself, from a link to the bucket signed for a day, as a transcription may wait in its queue; it's
  told the episode's language as a hint (`sl`, as English is spoken in Slovenian episodes too), to tell speakers apart,
  and the episode's title, show and people as its context, which it spells names by. Once it's done, MetaOS keeps its
  answer in the bucket (`soniox.json`: the transcription and its tokens) and deletes it at Soniox, which keeps
  transcriptions until they're deleted. Its tokens are parts of words, which MetaOS puts together, and a speaker's turn
  is a piece (`sonioxHeard`). A project, and so its key, is in a region, where the audio and transcripts are processed
  and kept: Ogrodje One's is the United States (`api.soniox.com`); the EU's is `api.eu.soniox.com` (`SONIOX_API_URL`),
  with a key of a project there. A request it turns down (`SonioxRefused`: invalid, a key it doesn't take, no balance)
  isn't tried again; one it's too busy for is. `SonioxTest` runs it against a stand-in API.
- A transcript ([`Transcripts.kt`](src/main/kotlin/si/ogrodje/metaos/Transcripts.kt),
  [`V32__transcripts.sql`](src/main/resources/db/migration/V32__transcripts.sql)) is what was said in MetaOS's own
  format, whichever provider heard it (`TranscriptContent`): stretches, each with its speaker, where the provider tells
  them, its text and its words, each with when it was said (and how sure the provider was, where it says). MetaOS cuts
  what a provider heard into stretches of 20 s at most, at a pause of a second, or at a sentence's end once it's 8 s
  long (`inStretches`), so chapters are to the quarter-minute whatever pieces the provider heard (Google's `long`: a
  minute). It's in the database, as JSONB, in `transcript_contents`, a table without an audit trigger (an hour's is
  ~400 KB, ~150 KB stored, which the audit log would keep again; its corrections, below, are rows of their own); and in the bucket, the same, as `transcript.json`
  (`path`), next to what the provider answered (`raw_path`), from which it can be made again. The `transcripts` row
  says what it's of, who heard it and with which model, how many stretches and words, its speakers (their labels, till
  they're named), who asked, and two languages: `spoken_language`, what's said in the file, and `language`, what the
  text is in. A file has one transcript of what's said in it (the two the same, `findSpoken`) by each provider, to
  compare them, which transcribing it again by that provider replaces, only when asked (`replace`), and one in each
  other language, for translations later. `History.kt` tells it: "Transcribed S05E08.mp3".
- Its speakers are named (OG-42, `Transcriptions.nameSpeaker`): one by its label (`1`, or `Speaker 1`), as a person on
  the episode (not a candidate), by their ID, or by a name for someone who isn't in MetaOS; with neither, its name is
  cleared. A label the transcript hasn't got is refused, as is someone who isn't on the episode. A person goes by their
  name as it is now. `History.kt` tells it: "Named Speaker 2 in S05E10.mp3: Mladen Prajdić", "Took the name off
  Speaker 1 in ...".
- What was said is corrected (OG-145, [`TranscriptEdits.kt`](src/main/kotlin/si/ogrodje/metaos/TranscriptEdits.kt),
  [`V58__transcript_edits.sql`](src/main/resources/db/migration/V58__transcript_edits.sql)), as the provider heard it
  wrongly: one stretch's text and/or its speaker (a label the transcript has), several in one call, or a find and
  replace across it (as it is or a regular expression, with `dryRun`). A stretch is known by its place in the list
  (`TranscriptLine.id`, which corrections never change: none splits or joins them) and its `revision` (in its JSON,
  0 for a transcript made before), which every correction and undo raises; a correction is made on the revision it
  was read at, and refused if the stretch is at another, so nothing's overwritten unseen. A call is one transaction
  on the transcript's text, locked (`lockById`): all or none. Timings stay: the stretch's start and end, and its
  words' where they're still there; words that replace others, or come between, share their time as their letters
  weigh (`retimed`), so a clip's captions follow the corrections (clips read the transcript each time they render;
  those already rendered stay as they were). What the provider heard stays in the stretch (`original`, once
  corrected, and in the bucket's `transcript.json`, never rewritten), and each correction is a row of
  `transcript_edits`: before and after, the stretch as it was (words and all), who and which call (`change_id`). Undoing
  a call puts its stretches back (a stretch corrected again since needs that call undone first) and marks the rows
  `undone_at`; the revision goes on up. The rows have an audit trigger, so the episode's history has them ("Corrected
  the transcript of S05E13.mp3 at 0:06:09", with the text before and after; "Moved a line of ...", "Undid a
  correction to ...") by whom and through which tool, but the Discord feed and Home's activity leave them out. They
  stay when the transcript is replaced (not a reference), which `transcribe_episode` with `replace` says: "Its
  transcript has N manual corrections, which this replaces" (GraphQL: `Transcription.replacedEdits`). `transcripts.words`
  and `segments` stay the provider's counts. Editing on the episode's page isn't built.
- The workflow ends with the transcript saved; what's done with one (e.g. an episode's `machine_summary`) is for agents,
  the Editor to come, through these tools.
- MCP: `transcribe_episode` (its full audio, else its full video, or a file by ID; `provider`, `language`, `batch`,
  `replace`; it answers at once, with the transcription's ID), `get_transcription` (one by its ID, as it is now, to
  watch it), `list_transcriptions` (the latest first; by status, `on` for those on, provider and episode),
  `cancel_transcription`, `get_episode_transcript` (`[h:mm:ss] text`, or `[h:mm:ss] Speaker 1: text`, a line a stretch,
  from the database; `media` and `provider` narrow it; and its files' transcriptions that are on, or that failed or were
  cancelled last), `name_transcript_speaker`, `remove_transcript` (the bucket keeps its files), and for corrections
  `get_transcript_segments` (IDs, revisions, speakers; by time or text), `update_transcript_segment`,
  `update_transcript_segments`, `replace_in_transcript`, `list_transcript_edits` and `undo_transcript_change`.
- GraphQL: `transcriptions` (by statuses and provider), `transcription` (one by its ID), `transcript` (with `lines`,
  what was said), `speechProviders` and `Episode.transcripts`, for the team (empty or refused for anyone else);
  `transcriptEdits`; `transcribeEpisode`, `cancelTranscription`, `nameTranscriptSpeaker`, `removeTranscript`,
  `updateTranscriptSegments`, `replaceInTranscript` and `undoTranscriptChange`, with `metaos:write`;
  `TranscriptSpeaker` has its `person`.
- The Transcriptions page (`/transcriptions`, the team's, a tab; `TranscriptionsView.vue`,
  [`fe/src/transcriptions.ts`](fe/src/transcriptions.ts)) transcribes a file, from Transcribe an episode at the end of
  its heading (`TranscribeForm.vue`, opened under it and closed once one's started: an episode by its code, then its
  file, the provider and the language, Slovenian or English (its show's to begin with: Borderless's is English,
  `Episode.language`); Replace only for a file the provider has transcribed, Batch only with Google) and lists what's
  on, with its place in line or how far it is and Cancel, then what ended, the latest first, with how long it took and
  why it failed, each transcript's lines to Read (`TranscriptLines.vue`, its speakers above them, each named with
  `PersonPicker.vue`: the episode's people, its host and then its guest offered first, or a name as typed, or
  cleared) and Remove, asked on its row
  (`TranscriptionRow.vue`). It filters by status and provider, and finds by episode or file; live updates keep it as it
  is, as rows change.
- An episode's page shows the team its transcript, in Behind the episode (`EpisodeTranscript.vue`), as a conversation
  reads: a speaker's lines one after another are one turn (`turns`), each from where it starts, which opens the episode
  on YouTube there when it's of the full audio or video (`youtubeAt`); the first twelve, then all of them. The one that
  tells speakers apart first (`firstTranscript`, Soniox's), the others a switch away, and a note that a machine heard
  it. Only to read: editing it is for the Editor to come.
- `TranscriptionTest` runs the workflow in Temporal's test server against a bucket and providers in memory
  (`FakeSpeech`: `fake`, `other`, and `single`, with one turn), over MCP and GraphQL.

### Clipper

Short clips of an episode, vertical for YouTube Shorts, Reels and TikTok and square for the feeds, cut from its full
video by its transcript, in Temporal's workflows ([`Clips.kt`](src/main/kotlin/si/ogrodje/metaos/Clips.kt),
[`V50__clips.sql`](src/main/resources/db/migration/V50__clips.sql), the worker in [`clipper/`](clipper)). Its design is
Frenk Dragar's podcast-clipper (MIT, Python; the ported engine keeps his notice): the camera on whoever speaks, captions
timed to the words, every frame checked; rebuilt in Kotlin on what MetaOS has. It's the team's, and the front-end shows
it only while the flag `clipper` is on (Feature flags).

- A clip is data, not code: a spec the engine renders, which the page and assistants change the same way (`ClipSpec`).
  Its pieces, ranges of the source in seconds, at most 180 s in all, cut at the transcript's word times, with pauses
  over `tight` seconds taken out (0.45 by default; none taken out with null); a style, `CHILL` (clean captions, a slow
  push-in) or `BOLD` (caps captions on a plate, and a sticker, shown when its word is said); its formats, `VERTICAL`
  (1080 × 1920) and `SQUARE` (1080 × 1080), each from the same cut, with its own crop and the apps' safe zones; a
  headline; who stays on screen (`focus`, a speaker or a person, or `who`, from when to when), else whoever speaks; how
  to spell a word (`fixes`); and the end card, with the logo and the episode's code and title. Its source needs a
  transcript with word times (Soniox's, whose speakers it follows); its title is the episode's code and its headline
  unless it's given one. A new style or format (news, list and chart; 4:5 and 16:9 are planned) is a change to the
  engine, reviewed as code, as no clip brings code to run. The look is Ogrodje's (DESIGN.md): Inter, and the logo's pink
  as the accent, on the word being said.
- The worker, `clipper` (Kotlin and Spring Boot, a Gradle build of its own, `./gradlew -p clipper test`), is Temporal's
  worker on task queue `clipper`, as the scrapers are on theirs: no database, no API, no bucket key. `ClipperActivities`
  (`AnalyseCameras`, `RenderClip`) is in the worker and, by the same name and shape, in MetaOS
  ([`Clipper.kt`](src/main/kotlin/si/ogrodje/metaos/Clipper.kt)), so changing one is changing both. It reads the source
  through a URL MetaOS signs for a day, over range requests, and sends what it makes through resumable uploads MetaOS
  starts (`Storage.uploadUrl`, each to a new path); one thing at a time (`CLIPPER_AT_ONCE`).
  `./gradlew -p clipper render --args='...'` renders a spec from a local or https video and a words JSON into a folder,
  for trying things.
- **Kotlin decides, ffmpeg does the pixels:** no frame of the video passes through the JVM but small samples (about
  640 × 360, a few a second) to find faces in. A render cuts the pieces at the words; tells the camera's cuts by picture
  structure (Frenk's edge fingerprint) and finds faces with YuNet (OpenCV's `FaceDetectorYN`); matches each shot to the
  analysis's angles and seats, and the speaker of each moment to a seat, with a crop window per shot and format, steady
  within a shot and held over a cutaway under a second; draws the headline, the captions word by word, the sticker and
  the end card as transparent images once per state they're in (a few hundred for a minute, not 1,800 frames), off faces
  and the safe zones; checks them; then composes and encodes each format in one ffmpeg filter graph, the voice at
  −14 LUFS, libx264, MP4 with faststart. The overlays are drawn by Java2D, behind an interface of their own: the spike
  drew them with Skia (Skiko) too, which looked the same but took 28 s for a minute's states to Java2D's 2 s, and whose
  natives distroless hasn't (`clipper/src/spike`, clipper/README.md). Golden images of each style's parts (č, š and ž in
  the captions) keep the look from slipping.
- A preview is half size at 15 fps, under 10 MB, with a grid (a frame a second, one JPEG) and a cover beside it, in the
  private bucket (`clips/<clip>/<render>/<format>/`, a new render each time, as uploads never overwrite), signed for an
  hour as they're asked for. A final is full size at 30 fps, one a format, and becomes one of the episode's video files,
  `MediaKind.CLIP` (video, not full; `episode_media.clip_id` and `clip_format`), added as an upload is
  (`MediaFiles.add`: ffprobe'd, copied to `episode-media/...`), so it's downloaded and sent to YouTube, private, as any
  video is. Removing a final leaves the clip, its other finals and its previews; removing a clip leaves its finals the
  episode's.
- Its checks say where it may look wrong, with their times in the clip and their format: an overlay over a face or a
  safe zone, a crop that jumps, a frame frozen while someone talks; each an `ISSUE` or a `NOTE`.
- Cameras, once a video file (`clip_analyses`): its angles, by their share of its time, the largest first (`A1`, ...),
  each with its seats, left to right, a face's usual place, matched to the transcript's speakers and so to their named
  people (OG-42), and a contact sheet (`clips/cameras/<media>/<analysis>/sheet.jpg`). A seat set by hand
  (`setCameraSeat`, `set_camera_seat`) is `manual`, which analysing again keeps. An episode's full video is taken to be
  one edited programme, cutting between cameras.
- `ClipRenderWorkflow` (`clip-render-<clip ID>`) makes sure of the video's camera analysis first
  (`CameraAnalysisWorkflow`, `clip-cameras-<media ID>`, started when there's none), renders a preview or the finals,
  and saves them; asked again while one is on, it's that one. Renders and analyses take turns, of slot `clipper`
  (`METAOS_CLIPPER_SLOTS`, 1, as the worker renders with all its cores). MetaOS's own activities sign the URLs,
  gather the pieces' words, and 2 s around each (`WORDS_AROUND`), for the cut's edges and the end hold, and save; the worker's analyse and render, a render 2 hours at most and an analysis 3,
  heartbeating at least every 10 s with how far they are, which MetaOS writes as `percent`, by tens. What the worker
  can't render (no words in the pieces, a source ffmpeg refuses, a style or format it doesn't know) fails at once
  (`ClipperRefused`); the rest is tried again from 30 s, backing off. Cancelled, the worker stops ffmpeg at its next
  heartbeat and the turn goes back; the clip keeps the previews it had. A render cut off by a deploy or an eviction runs
  again once the worker is back.
- A clip (`clips`) has its episode, source and transcript, title, spec (JSONB), status (`SUGGESTED`, `DRAFT`, `QUEUED`
  with its place in line, `RENDERING` with how far, `READY`, `FAILED` with why, `CANCELLED`), `quality` (`PREVIEW` or
  `FINAL`, what's rendering or was last), its previews and checks, who made it and when; soft-deleted. Both tables have
  their audit triggers, so they're in the live updates and the histories (`ChangeKind.CLIP`, `History.kt`: "Made a clip
  of S05E08: ...", "Changed the clip ...", with its pieces' times and texts field by field, its finals rendered,
  "Removed the clip ...", "Accepted the suggested clip ...", and who a person said sits where), but not a render's
  progress, as a transcription's isn't.
- **A person in the loop:** it's staff's, as Transcriptions is, its changes with `metaos:write`. MetaOS's own agents
  only suggest (Find moments, below), which a person accepts or dismisses: a final render and
  `upload_youtube_video` of a clip's file refuse the agents' service account (`metaos-agents`), whatever a task is
  given, so a person makes and sends a final, on the page or through their own assistant. Publishing stays a person's,
  in YouTube Studio.
- An episode without its full video or a transcript of it with its words gets them first (`ClipSourceWorkflow`,
  `clip-source-<episode ID>`, [`ClipSource.kt`](src/main/kotlin/si/ogrodje/metaos/ClipSource.kt)): it fetches the video
  where there's none (Video and audio: a released episode's from YouTube, once Google has exported it, which takes
  hours), then transcribes it, by Soniox where it's on, and answers with both
  (`ClipSourceRequest`, `ClipSourceResult(mediaId, transcriptId)`), going on with a fetch or transcription that's on
  rather than starting another; cancelled, it cancels only what it started. `prepare_episode_for_clips` and
  `prepareEpisodeForClips` start it, `clipSource` says how far it is, and `createClip` without them says what's missing
  and that. On the page, the clip form and an episode's Clips offer Fetch the video and transcribe it (*Pridobi video in
  ga prepiši*), with the videos found and then how it's going (`VideoFetch.vue`).
- **Find moments** (*Predlagaj klipe*; [`ClipSuggestions.kt`](src/main/kotlin/si/ogrodje/metaos/ClipSuggestions.kt),
  [`V51__clip_suggestions.sql`](src/main/resources/db/migration/V51__clip_suggestions.sql)): an agent (Agents) reads a
  video's transcript and suggests the moments it would clip. `ClipSuggestionsWorkflow` (`clip-suggest-<media ID>`, or
  `clip-suggest-<episode ID>` while the episode has no full video, so a video is read once at a time) gets the video and
  its transcript first where they're missing (`ClipSourceWorkflow`, as its child; `PREPARING`), then starts the agent
  as its child (`AgentWorkflow`, `clip-suggest-agent-<run ID>`), with MetaOS's tools that only read (`get_episode`,
  `get_episode_transcript`, `list_clips`) and a prompt for Ogrodje's moments (`MOMENTS_SYSTEM`: one that stands on its
  own, a setup and its payoff, from a sentence's start to its end, 20 to 60 s unless asked otherwise, varied, a headline
  in the episode's language, of 7 words at most, that teases the situation rather than a person, and never one the
  video's clips or the team's dismissed suggestions have). It asks for two more than it keeps (`count`, 5 by default, up
  to 10) and answers JSON (`AgentTask.answer`: Agents.kt reads it from a fenced block or the text around it too, and asks
  once more when there's none). MetaOS reads its moments leniently (`momentsIn`: seconds or `[h:]mm:ss`, a range or
  pieces), cuts them at the transcript's words (`snapToWords`), and keeps the best that hold up (`pickMoments`: by rank
  then score, 5 to 180 s, within the video, not the same moment as one kept or taken, more than half of the shorter
  overlapping; a sticker only in BOLD, at a word said in it; who's on screen by the transcript's label), ranked again,
  as clips of `SUGGESTED`, as whoever asked, with their suggestion (`clips.suggestion`: the run, rank, reason, score)
  and their previews rendered (`metaos.clips.suggest.previews`). A run's row (`clip_suggestion_runs`) says how far it is
  (`QUEUED`, with its place among the agents, `PREPARING`, `RUNNING` once the agent has its turn, `DONE` with how many
  it kept, `FAILED` with why, `CANCELLED`); cancelled, its children are too. Without `OPENROUTER_API_KEY`, or the
  agents' sign-in (`METAOS_AGENTS_CLIENT_SECRET`, Agents), it refuses, saying so. A suggestion is one until a person
  accepts it (`accepted_at`; `acceptClip`, `accept_clip`, which refuse MetaOS's agents), a clip like any other then, a
  draft with its previews; until then it isn't changed nor rendered
  whole. Dismissed (`removeClip`, `remove_clip`), it's removed, and the next run is told of it and leaves its moment be.
  The history tells a run once it's done ("Found 5 moments in S05E08.mp4"), not each suggestion, and a suggestion
  accepted or dismissed. GraphQL: `suggestClips`, `cancelClipSuggestions`, `acceptClip`, `clipSuggestionRuns`,
  `clipSuggestionRun`, `Episode.clipSuggestionRuns`, `Clip.suggestion` and `clips(suggested)`; MCP: `suggest_clips`,
  `get_clip_suggestions`, `cancel_clip_suggestions`, `accept_clip`, and `list_clips` (`suggested`) and `get_clip` with
  each clip's suggestion. On the Clips page and an episode's Clips, Find moments opens its form (`ClipSuggestForm.vue`:
  the episode, its video, how many, what to look for), the runs that are on show under it, with Cancel, and the latest
  if it failed or found nothing (`ClipSuggestionRuns.vue`: *Iščem trenutke …*, *Najprej pridobivam video in ga
  prepisujem*), and the suggestions come first (*Predlogi*), each with its pick, score and reason, Play, Accept
  (*Sprejmi*) and Dismiss (*Zavrzi*). `ClipSuggestionsTest` runs it in Temporal's test server with a stand-in agent and
  preparation on queues of their own; `ClipSuggestionRulesTest` the rules.
- GraphQL (`ClipsGraphQL`): `clips` (by statuses, style and episode, the latest first), `clip`,
  `cameraAnalysis(media)`, `Episode.clips`, and `MediaFile.clipId` and `clipFormat`, for the team (empty or refused for
  anyone else); `createClip` (an episode by its code or ID, its full video unless another is given, and its previews
  rendered unless `render: false`), `updateClip`, `renderClip` (`final`, and some of its formats), `cancelClip`,
  `removeClip`, `analyseCameras` (`again`) and `setCameraSeat`, with `metaos:write`. MCP (`ClipsMCP`):
  `list_clips`, `get_clip`, `create_clip`, `update_clip`, `render_clip`, `cancel_clip`, `remove_clip`,
  `get_episode_cameras`, `analyse_cameras` and `set_camera_seat`, none open world; the Usage page lists them as Clips,
  with Find moments' (above).
- The Clips page (`/clips`, `/en/clips`, the team's, a tab after Transcriptions; `ClipsView.vue`,
  [`fe/src/clips.ts`](fe/src/clips.ts)) is the Transcriptions page's layout for clips: Make a clip at the end of its
  heading (`ClipForm.vue`: an episode by its code, its video, a range, a style, the formats and a headline), what's on
  with its place in line or how far and Cancel, then the clips, the latest first (`ClipRow.vue`: each format's preview,
  played in its shape, its checks, Edit, Render final, Download, Send to YouTube and Remove), live as rows change. An
  episode's page has its clips in Behind the episode (`EpisodeClips.vue`, `#clips`); its finals stay out of Video and
  audio's list. In Slovenian a clip is a *klip*, the tab *Klipi* (`{n} klip | {n} klipa | {n} klipi | {n} klipov`).
- The `clipper` health check says whether a worker polls the queue (`metaos_clipper_connected`); the worker reports to
  Sentry as `service: clipper`.
- The worker is one pod ([`deployment-clipper.yaml`](k8s/base/deployment-clipper.yaml)) on the platform nodes beside
  MetaOS, ranked below everything else, PriorityClass `metaos-background` (−100, never preempting; Terraform's,
  [`infra/elysium/platform/priority.tf`](infra/elysium/platform/priority.tf), applied before the first deploy that names
  it, which otherwise makes no pod): MetaOS, Postgres and their rollouts come first, and a render the scheduler evicts
  for them runs again later. It asks 1 CPU and 2 GiB, and may take 2 CPUs and 4 GiB, from the spike's numbers (a 60 s
  final in both formats peaked at 1.3 GiB natively; a minute's final in a minute or two on 2 CPUs, clipper/README.md); has 15 minutes to finish a render once it's told to stop, while the
  new pod polls; renders on an emptyDir (`/scratch`, `CLIPPER_SCRATCH`, 20 GiB); and reaches the cluster's DNS, Temporal and 443
  on public addresses only (its NetworkPolicy). No KEDA nor a node pool of its own yet, for when one pod isn't enough
  (DEPLOY.md, Clipper).
- A preview has no Temporal, so it renders nothing, nor Unleash, so the flag `clipper` is its default there, off: the
  Clips page says it's not on, and an episode has no Clips. Its seed's clip of S01E02 (V50) and the suggestion of a run
  that found moments (V51) are there through GraphQL and MCP, as they'd be on the page.
- Tests: the worker's own (`./gradlew -p clipper test`), with ffmpeg where it's there, CI's production's static build
  (`.github/actions/toolchain`): `ActivitiesTest` renders and analyses a made-up video through the activities,
  `EditTest` the cut and the captions, `FramingTest` the crops and the seats, `OverlayGoldenTest` each style's parts against their golden images
  (`-Pgolden` writes them again). MetaOS's: `ClipsTest`, the workflows in Temporal's test server against a stand-in
  worker and a bucket in memory, turns, retries, the agents' refusal, seats, and over GraphQL; `ClipSuggestionsTest` and
  `ClipSuggestionRulesTest` Find moments; `MediaImportsTest` getting an episode ready.

### Koofr

**Koofr is being retired** (2026-12-16): MetaOS still reads what's in the folders linked there, e.g. as a video's
source, but nothing new goes there. MetaOS's own files, episodes' video and audio among them, are in Cloud Storage,
uploaded to MetaOS; a new feature stores there, never in Koofr.

MetaOS also uses the bot account in Koofr ([`Koofr.kt`](src/main/kotlin/si/ogrodje/metaos/Koofr.kt)), through
Koofr's Java SDK (from JitPack, as it isn't on Maven Central). It works only in the folders other Koofr users share with
the bot; `KoofrMCP` lists, searches and reads them, uploads, creates folders and moves or renames, but never deletes or
replaces anything unasked.

- `KOOFR_EMAIL` and `KOOFR_APP_PASSWORD` (`.envrc`) turn it on; it's off without the app password, which is made at
  https://app.koofr.net/app/admin/preferences/password while signed in as the bot. In production the email is in
  `metaos-config` and the app password in `metaos-secret` (`k8s/set_secrets.sh`).
- `KOOFR_PLACES`, mount IDs (`list_koofr_places`), comma-separated, are the only folders that count as places, as anyone
  can share one with the bot, named like ours; all of them while it's empty. A name that two places have is refused.
  Production's are in `metaos-config` (OG-25): a folder shared with the bot since counts once its ID is added there,
  which `list_koofr_places` of a MetaOS without them, e.g. development's, tells.
- `KoofrFoldersMCP` links folders to episodes and recording sessions (`episode_koofr_folders`,
  `session_koofr_folders`). Koofr has no file IDs, so a link is a place (mount ID) and a path: moves through
  `move_koofr_file` take the links along, while a folder moved in the Koofr app leaves its links listed as missing.
- On the front-end's episode and session pages, a linked folder links to Koofr's web app (`app.koofr.net/app/storage/
  <place>?path=...`; a shared place has the same ID for everyone it's shared with), and shows its photos, eight at a
  time with arrows to the rest (`PhotoStrip.vue`): those right in it, then those in the folders right in it
  ([`KoofrPhotos.kt`](src/main/kotlin/si/ogrodje/metaos/KoofrPhotos.kt)). Koofr makes the thumbnails; MetaOS passes
  them on at `/koofr/thumbnail`, behind `metaos:read` and only for those photos, so the page fetches them with its
  token, only for the photos it shows and the next ones. In lists, Koofr's logo links to an episode's or session's folders,
  as the doc icon does to its Google Docs; the API batches the folders, and asks Koofr only for place names and photos.
- The `koofr` health check uses it every hour and reports a rejected password there, in `metaos_koofr_connected` and in
  the log. `KoofrTest` runs against the real account (read-only) when the app password is in the environment.

### Dropbox

The bot account has Dropbox too ([`Dropbox.kt`](src/main/kotlin/si/ogrodje/metaos/Dropbox.kt)), for the folders shared
with it, like Artwork, which has the episodes' artwork. As with Koofr, `DropboxMCP` works only in those: it lists,
searches, reads text, shows pictures (`view_dropbox_image`, as an image MCP clients give their model), uploads, creates
folders and moves or renames, but never deletes or replaces anything unasked.

- It goes through MetaOS's own Dropbox app (scoped access, Full Dropbox), with a refresh token of the bot's from
  [`dropbox/refresh_token.sh`](dropbox/refresh_token.sh), which also says how to make the app. Dropbox's API never takes
  the account's password.
- `DROPBOX_APP_KEY`, `DROPBOX_APP_SECRET` and `DROPBOX_REFRESH_TOKEN` (`.envrc`) turn it on; it's off without the
  refresh token. In production they're in `metaos-secret` (`k8s/set_secrets.sh`).
- `DROPBOX_PLACES`, shared folder IDs (`list_dropbox_places`), comma-separated, are the only folders that count as
  places, as anyone can share one with the bot, named like ours; all of them while it's empty. A name that two places
  have is refused. Production's are in `metaos-config`, as Koofr's.
- A place is a shared folder, by its ID, which is also its namespace's (`ns:<id>/path`): that finds it wherever the bot
  has it in its Dropbox. Search only sees the folders that are in the bot's Dropbox ("Add to Dropbox"), and finds them
  by where they are there.
- `DropboxFoldersMCP` links folders to episodes and recording sessions (`episode_dropbox_folders`,
  `session_dropbox_folders`), like Koofr's, but by Dropbox's ID for the folder: wherever it's moved or renamed in its
  place, also in the Dropbox app, it stays linked, and is listed where it is now (by ID, with the place as the path
  root). Only one deleted or moved out of its place is missing.
- Linking a folder also makes a Dropbox link to it that only those with access to it can open (`sharing.write`), kept
  with the link: Dropbox's web paths (`dropbox.com/home/...`) are in each viewer's own Dropbox, e.g. the owner has
  Artwork at `/Ogrodje/Artwork` and Iva at `/artwork`. It's a link for `no_one` (Dropbox's "only people invited"),
  which gives no access of its own; the bot's Basic account can make only those or public ones, and Dropbox refuses
  `members` for a new link. MetaOS never makes one for anyone else, and takes it back should Dropbox make it anyway;
  while Dropbox won't make one, the folder is linked without it (`urlError` says why), and linking it again makes it.
- On the front-end, a linked folder shows like a Koofr one: Dropbox's logo in lists, and in the episode's and session's
  details, opening its link for members, or else its path in Dropbox's web app as the bot has it. Lists ask Dropbox
  where the folders are once per place and minute (`DropboxFolderIndex`), not per folder.
- An episode's page shows the pictures in its folders as its Artwork, a tab of its pictures beside its photos and like
  them, eight at a time: each whole, as covers, thumbnails and stories have different shapes, by file name, as that
  says what it's for, and with what it's used as, e.g. Thumbnail A, by the file its picture was made from. As with Koofr's photos,
  they're those right in a folder, then those in the folders right in it ([`DropboxPictures.kt`](src/main/kotlin/si/ogrodje/metaos/DropboxPictures.kt)).
  Dropbox makes the thumbnails; MetaOS passes them on at `/dropbox/thumbnail`, behind `metaos:read` and only for those
  pictures, which it checks against the linked folders' IDs through `DropboxFolderIndex`.
- The `dropbox` health check uses it every hour and reports a rejected token there, in `metaos_dropbox_connected` and in
  the log. `DropboxTest` runs against the real account (read-only) when the refresh token is in the environment.

### Patreon

MetaOS reaches Ogrodje's Patreon through [patreon-gateway](patreon-gateway/README.md), a service of its own in
[`patreon-gateway/`](patreon-gateway) (Kotlin, Spring Boot and Playwright; a Gradle build of its own,
`./gradlew -p patreon-gateway test`), which MetaOS alone uses. It reads through Patreon's API, as the campaign's
creator, over an HTTP API MetaOS calls with its token; and it makes, changes and deletes posts and uploads an episode's
audio or video in Patreon's web app, signed in as the bot, `iva.ogrodje@gmail.com`, acting as the creator, by calling
Patreon's own web API from a page of the campaign, as its editor does (not a public API: the README says how it was
found). MetaOS never publishes: a person does, in Patreon's editor.

- Changes are workflows ([`PatreonPosts.kt`](src/main/kotlin/si/ogrodje/metaos/PatreonPosts.kt),
  `PatreonChangeWorkflow`, one a change, `patreon-<kind>-<uuid>`), whose activities the gateway works on as Temporal's
  worker, on task queue `patreon` (its `Activities.kt`; MetaOS has the same interface by the same names, so changing one
  is changing both). They take turns (`metaos.slots.patreon`, one), and the gateway takes one at a time, at most one
  every 20 s, as Patreon's bot check turns it away when it's asked often; one turned away, or that finds the gateway,
  its browser or its session down, is tried again by Temporal, 2 minutes later, then ever later, for half a day (a day
  for an upload), and what a try did (a draft made, a file or picture uploaded) is in its heartbeat, so the next goes on
  from it.
  A change's job (`get_patreon_job`) is its workflow, as Temporal has it (`PatreonChanges`).
- [`Patreon.kt`](src/main/kotlin/si/ogrodje/metaos/Patreon.kt) is MetaOS's client for what it reads:
  `PATREON_GATEWAY_URL` and `PATREON_GATEWAY_TOKEN` turn it on (`metaos.patreon.*`); it's off without the token, and
  changes also need Temporal. `PatreonMCP` has the tools: tiers, members (`list_patreon_members`: status, tiers, pledges
  and charges, with names and emails), posts and drafts (`list_patreon_drafts`, through Patreon's web app, as its API
  lists only what's published), new drafts (`create_patreon_draft`), their audio or video, one of the episode's files in
  MetaOS (`set_patreon_post_media`'s `media`, a link to the private bucket the workflow signs for a day once it's its
  turn; Dropbox and URLs are deprecated), their thumbnail, one of the episode's pictures in MetaOS, by its public URL
  (`set_patreon_post_image`, its thumbnail or, for an audio post, its cover), download links for a post's audio or
  video (`get_patreon_post_media`: the MP3 as uploaded, or the best MP4 Patreon's video host, Mux, keeps, which needs
  Patreon as its referrer; signed for a day or more), whether a draft is ready for a person to publish
  (`prepare_patreon_post`: its title, and its media processed, with where to publish it), deleting, and the jobs.
  Quick changes are waited for 10 s, as they take turns: four at once kept their callers waiting past their timeouts;
  else, and an upload, come back as a job. A job's ID is its change's (what it is, the post and a hash of the rest),
  so the same change asked for again while it's on, e.g. after a client gave up waiting, is that job, not another turn.
- The bot signs in once by hand (`patreon-gateway/login.sh`), and the gateway keeps the session and the refreshed
  creator tokens on its volume. A refresh ends the old tokens, so only one gateway may use a creator token. The `patreon` health check asks the gateway every hour, which says whether Patreon's
  API answers and the browser is still signed in, in `metaos_patreon_connected` and in the log.
- `PatreonTest` runs the client against a stand-in gateway, and `PatreonChangesTest` the workflows in Temporal's test
  server against a stand-in worker; the gateway's own tests need no browser (`ActivitiesTest`, `WorkerTest`).

### YouTube

MetaOS knows Ogrodje's YouTube channel, as the bot account, an owner or manager of it, and sends episodes' videos
there ([`YouTube.kt`](src/main/kotlin/si/ogrodje/metaos/YouTube.kt),
[`V42__youtube.sql`](src/main/resources/db/migration/V42__youtube.sql), OG-82). **MetaOS uploads only private videos,
and never deletes one or changes who may see it:** a person publishes or schedules, in YouTube Studio, as with
Patreon. Also what Google allows: an API project that hasn't passed its audit has its uploads locked private. Stats
(views, watch time) aren't here yet. Clipper cuts clips out of an episode's video, as transcription works on its audio
(see Clipper): a clip's final is one more of the episode's video files, which goes to YouTube as any does, though not
by MetaOS's own agents.

- It's YouTube's Data API v3, called over HTTP (`GoogleYouTube`: JDK's client and Jackson, not Google's library, so a
  stand-in API tests it whole), with an access token of the bot's YouTube refresh token, a third beside Drive's and
  Gmail's (`google/refresh_token.sh youtube`, scope `youtube`). A token is for a channel: Google asks which as the bot
  signs in, where Ogrodje's is the one to pick, for which the channel has to be a Brand Account with the bot among its
  owners or managers (YouTube Studio's own Permissions don't reach the API). `GOOGLE_YOUTUBE_REFRESH_TOKEN`
  (secretspec.toml, then `k8s/set_secrets.sh`) turns it on; it's off without. With `METAOS_YOUTUBE_CHANNEL_ID` set,
  the channel's, a token for any other is refused before anything is uploaded or changed. The project needs the
  YouTube Data API v3 on (`infra/gcp`, applied by hand).
- Quota: 10,000 units a day for the project, which YouTube starts over at midnight Pacific time. A look at the
  channel is a unit a page of 50 videos, twice; an upload is the dearest call, and a thumbnail and a change to a
  video's details 50 each. Out of it (`YouTubeQuota`), a workflow waits and tries again; what YouTube refuses
  (`YouTubeRefused`) fails at once.
- The channel's videos (`youtube_videos`, [`YouTubeVideos.kt`](src/main/kotlin/si/ogrodje/metaos/YouTubeVideos.kt)):
  every video in the channel's uploads, Shorts, streams, private and unlisted ones too, as YouTube says it is (title,
  description, tags, who may see it, its upload status, when it's scheduled, length, thumbnail). `YouTubeSyncWorkflow`
  gathers them every hour (`YouTubeSyncs`, `youtube-sync-<hour>`, so two pods start it once) and when the team asks
  (`refresh_youtube_videos`, `refreshYouTubeVideos`); it writes only what changed, so a look that finds nothing new
  leaves nothing in the audit log, and one no longer on the channel stays, as gone (`gone_at`). YouTube's API hands out
  no video files: the originals are those in MetaOS's bucket, and those in Google's export (below). Nothing is ever
  downloaded from YouTube's site, which its terms forbid.
- Google's export of the channel's videos, their original files, as they were uploaded. **It doesn't reach Ogrodje's
  channel:** Google's consent for the Data Portability API refuses a Brand Account ("Storitev ni na voljo", the
  service isn't available for the account, 2026-12-16), and as the bot itself it exports the bot's own account, with
  no videos, so `GOOGLE_PORTABILITY_REFRESH_TOKEN` stays unset and the export off, and an episode's video on the channel
  is downloaded in YouTube Studio by a person (Video and audio). What follows is how it works where it can.
  ([`YouTubeExports.kt`](src/main/kotlin/si/ogrodje/metaos/YouTubeExports.kt),
  [`V53__youtube_exports.sql`](src/main/resources/db/migration/V53__youtube_exports.sql)), so a released episode's full
  video, which all are on YouTube and few on Patreon, is fetched for Clipper. It's Google's Data Portability API
  (`GooglePortability`), the channel's public and unlisted videos (`youtube.public_videos`, `youtube.unlisted_videos`),
  with a refresh token of its own (`google/refresh_token.sh portability`, its consent for 180 days, then run again;
  `GOOGLE_PORTABILITY_REFRESH_TOKEN`, secretspec.toml and `k8s/set_secrets.sh`), off without; the project needs the
  API on (`infra/gcp`). Google allows an export a day: MetaOS refuses another within 24 hours of the last, saying
  from when (`export_youtube_videos`, `exportYouTubeVideos`). A fetch of an episode's video on the channel that no
  export has asks for one itself, then waits for it (Video and audio, `EXPORTING`), so Clipper gets its videos from
  YouTube without anyone exporting first. `YouTubeExportWorkflow` (`youtube-export`, one at a
  time) asks Google for it, then how it's going, after a minute, then ever less often, up to every hour, for 3 days at
  most, on Temporal's timer (`metaos.youtube-export.*`). Done, Google gives links to its ZIP files, signed, which open
  every video of the channel: they're kept in `youtube_export_parts`, a table without an audit trigger, never in an
  answer of GraphQL or MCP, nor in a log (their messages leave the query out). MetaOS reads each file's directory by
  range requests (ZIP64 too, `YouTubeExportArchives.kt`), never a whole part, and keeps where each video file is in it
  (`youtube_export_entries`, no trigger either: its name, how it's compressed, its sizes and where its data starts),
  and reads the export's metadata (its CSV of video IDs and titles). A file is one of the channel's videos
  ([`YouTubeExportMatching.kt`](src/main/kotlin/si/ogrodje/metaos/YouTubeExportMatching.kt), where to adjust to what
  Google's export turns out to be) by a video's ID in its name, else by its size as it was uploaded (YouTube's
  `fileDetails`, which only the channel's owners see), else by its name, the video's title (a long one cut short
  too), else by its name as it was uploaded; one the ways disagree on, or two videos share, is none, and says why. Its row (`youtube_exports`, with its
  audit trigger, so pages see it go) is `STARTING`, `PREPARING` (Google's making it), `INDEXING` (with how many parts
  are read), then `READY` with how many video files, how many are the channel's videos and how many an episode's, or
  `FAILED` with why: one without a video file at all fails too (`EMPTY_EXPORT`), as Google exports the videos of the
  account that consented, and the bot's own has none, Ogrodje's channel being a Brand Account to pick as the bot signs
  in (2026-12-16's first export was so). Its links expire (`expires_at`, the earliest their signatures say), and one Google refuses
  expires it (`expired_at`): then it's exported again. Its videos are episodes' as `youtube_videos` says, and fetched
  as any video source is (Video and audio), from the latest export that's read and not expired. `get_youtube_export`
  and `youtubeExport` say how the latest is, when the next may be asked for, and its files, which video and episode
  each is; `youtubeExport.missing` what fetching every released episode's missing video would do.
- A video is an episode's when the episode's YouTube link or one of its posts on YouTube (Distribution) is its
  address, however it's written (`youtubeVideoId`), when MetaOS uploaded it from one of the episode's files
  (`media_id`), or when the team said so (`episode_manual`, which the sync leaves). MetaOS never sets an episode's
  YouTube link itself: the video is private until someone publishes it.
- Uploads ([`YouTubeUploads.kt`](src/main/kotlin/si/ogrodje/metaos/YouTubeUploads.kt), `youtube_uploads`, as
  transcriptions are kept): `YouTubeUploadWorkflow` (`youtube-upload-<media ID>`, so a file is sent once at a time)
  sends one of an episode's video files, by default its full video, from the private bucket to YouTube as a resumable
  upload, 8 MB a chunk through MetaOS's memory, never its disk. Each chunk is the activity's heartbeat, with the
  upload's session, so a try that broke off (a deploy, a connection) goes on from the chunk YouTube has, and starts
  over only when YouTube let go of the session. Then MetaOS keeps the video as the episode's, gives it its thumbnail,
  and asks YouTube how processing goes, on Temporal's timer: `QUEUED`, `UPLOADING` (with how much is sent, by tens),
  `PROCESSING`, then `DONE`, `FAILED` (with why, e.g. rejected as a duplicate, with where the video is) or `CANCELLED`.
  Uploads take turns, one at a time (`metaos.slots.youtube`). Cancelled, it stops sending; a video that's on YouTube
  by then stays there, private.
- What a video is sent as: a title (by default the episode's, a bonus's its own; 100 characters), a description (by
  default the episode's summary, where YouTube takes it; 5,000 bytes, no `<` or `>`), tags (500 characters in all),
  YouTube's category 28, Science & Technology (`METAOS_YOUTUBE_CATEGORY`), the episode's language, and one of the
  episode's thumbnails (the full video gets its thumbnail by default): its largest copy of 2 MB or less from the public
  bucket, which YouTube takes only on a verified channel; refused, the video still goes, and the upload notes it.
  A file MetaOS sent already goes again only when asked (`again`).
- Changing a video (`update_youtube_video`, `set_youtube_video_thumbnail`): its title, description, tags and
  thumbnail, on public videos too, where everyone sees it at once; and whose it is in MetaOS.
- MCP (`YouTubeMCP`): `get_youtube_channel`, `list_youtube_videos`, `get_youtube_video`, `refresh_youtube_videos`,
  `upload_youtube_video`, `list_youtube_uploads`, `get_youtube_upload`, `cancel_youtube_upload`,
  `update_youtube_video` and `set_youtube_video_thumbnail`; none is open world, as nothing MetaOS sends is public.
  `YouTubeExportsMCP`: `export_youtube_videos`, `get_youtube_export` and `fetch_missing_episode_videos`.
  GraphQL (`YouTubeGraphQL`): `youtube`, `youtubeVideos`, `youtubeUploads`, `youtubeUpload`, `Episode.youtubeVideos`
  and `Episode.youtubeUploads`, for the team (empty or refused for anyone else, as private videos are among them);
  `uploadToYouTube`, `cancelYouTubeUpload`, `refreshYouTubeVideos`, `updateYouTubeVideo`, `setYouTubeVideoEpisode`
  and `setYouTubeVideoThumbnail`, with `metaos:write`. `YouTubeExportsGraphQL`: `youtubeExport`, the team's, and
  `exportYouTubeVideos` and `fetchMissingEpisodeVideos`, with `metaos:write`.
- Both tables have their audit triggers, so pages see an upload go. The histories tell what someone did ("Sent
  "..." to YouTube, as a private video", a change to a video's details or to whose it is), as whoever asked, not what
  a look at the channel found (`TOLD_YOUTUBE` in `AuditMCP.kt`).
- On the front-end ([`fe/src/youtube.ts`](fe/src/youtube.ts)), Video and audio on an episode's page (`MediaList.vue`)
  says of each video file what YouTube has of it (the videos sent from it, with who may see them and a link to YouTube
  Studio; an upload that's on, with Cancel, or failed, with why), and has Send to YouTube, which asks for a title and
  a description on its row, each the episode's own when left empty.
- The YouTube page (`/youtube`, the team's, a tab; `YouTubeView.vue`, [`fe/src/youtubeChannel.ts`](fe/src/youtubeChannel.ts),
  OG-87) is the channel: every video MetaOS knows there, the latest first, a row each (`YouTubeVideoRow.vue`: YouTube's
  thumbnail, its title, which opens it on YouTube, whether it's a Short or a stream, its length and date, who may see
  it, in the accent while it isn't public, with when it's scheduled, its episode, and a link to YouTube Studio), found
  by title, episode or tag and filtered, in a row as the Events page's, by kind as chips (a video or a Short: YouTube's API doesn't say, so one of three minutes
  or less that isn't a stream, `kindOf`), and in selects by who may see it and by having an episode or not, all in the address.
  Refresh looks at the channel now. On a row, Episode says whose it is, by its code, or no one's, and Edit changes its
  title, description and tags on YouTube, checked as MetaOS checks them (`detailsRefusal`), with a warning where the
  video isn't private; never who may see it. Above the videos, the uploads that are on, with Cancel, and the latest
  five that ended (`YouTubeUploadRow.vue`); videos are still sent from an episode's page. The preview's seed has a
  made-up channel, as a preview never looks at YouTube. Above them, Google's export (`YouTubeExportPanel.vue`,
  [`fe/src/youtubeExport.ts`](fe/src/youtubeExport.ts)): how the latest is, Export the videos (or Export again, and
  from when Google allows it), Fetch all missing videos, with how many, and what it left and why, then the fetches from
  it, those on with Cancel, and the latest five that ended.
- The `youtube` health check asks for the channel every hour, and reports a token that no longer works, or is for
  another channel, there, in `metaos_youtube_connected` and in the log; `youtube-export` asks the Data Portability API
  what its token may export, `metaos_youtube_export_connected`.
- `YouTubeClientTest` runs the client against a stand-in API; `YouTubeTest` the rules and both workflows in Temporal's
  test server against a channel and a bucket in memory (`FakeYouTube`). Nothing runs against YouTube itself.
  `GooglePortabilityTest` runs the export's client against a stand-in API, `YouTubeExportArchivesTest` reads ZIPs
  (ZIP64, stored and deflated) and CSVs by ranges from a stand-in server, `YouTubeExportMatchingTest` has the matching,
  and `YouTubeExportsTest` the workflow in Temporal's test server, a fetch from it into a bucket in memory and fetching
  all missing videos, over MCP and GraphQL.

### Discord

Ogrodje's Discord server (guild `1012293225878392833`) has two bots, each a Discord application of its own: **Iva**,
which is MetaOS, both ways, and **Elysium**, the factory's ([`infra/elysium/README.md`](infra/elysium/README.md),
Elysium in Discord: tasks in a forum, a thread each, Stop, and notices of deploys and Sentry's issues, through the
bridge, `elysium/linear-bridge/discord.ts`). This is Iva ([`Discord.kt`](src/main/kotlin/si/ogrodje/metaos/Discord.kt),
[`V47__discord.sql`](src/main/resources/db/migration/V47__discord.sql)); the weekly events post (OG-65) is a webhook's,
not Iva's, but for its daily sample, which Iva posts in a test channel once one is set, a thread for each organiser opted in
with 4 or more events that week, with its week's programme, which Iva edits as it changes rather than posting it again
([`DiscordEventsPreview.kt`](src/main/kotlin/si/ogrodje/metaos/DiscordEventsPreview.kt), DEPLOY.md, The preview as Iva).

- **Who's asking.** Iva acts as whoever used a command, never as itself: it finds the Keycloak user their Discord
  account is linked to (the `discord` identity provider's user ID; they signed in with Discord, or linked it from their
  menu) and their realm roles, through Keycloak's admin API as the client `metaos-discord` (with Keycloak's scope
  `kc-admin-api`, whose audience the admin API wants), which may only view users
  ([`infra/keycloak/realm/discord.tf`](infra/keycloak/realm/discord.tf), [`DiscordUsers.kt`](src/main/kotlin/si/ogrodje/metaos/DiscordUsers.kt),
  a minute's answers kept). It makes them a token in MetaOS (`DiscordUser.token`, never signed nor sent anywhere,
  azp `discord`, `DISCORD_CLIENT`) and calls MetaOS's own MCP tools in MetaOS, as them
  ([`LocalTools.kt`](src/main/kotlin/si/ogrodje/metaos/LocalTools.kt)): the tools' rules, `approvedFor`, the audit log
  and `signedInPerson` work as for anyone, and the history says "Discord · create_episode" where it would say MCP
  (`channelOf` in `fe/src/comments.ts`; GraphQL's `Comment.client`). Staff get the team's; members and anyone else
  only the events; someone it doesn't know is told to sign in with Discord.
- **Interactions** ([`DiscordInteractions.kt`](src/main/kotlin/si/ogrodje/metaos/DiscordInteractions.kt),
  [`DiscordCommands.kt`](src/main/kotlin/si/ogrodje/metaos/DiscordCommands.kt)): Discord sends slash commands, buttons,
  modals and autocomplete to `POST /discord/interactions` (public, `SecurityConfig`; the tunnel's `metaos_paths`), signed
  with Ed25519, which Iva checks (with the timestamp, five minutes either way) before anything. Either pod answers:
  what takes longer than Discord's 3 s is deferred and the reply edited on a virtual thread (an interaction's token
  lasts 15 minutes). Only in Ogrodje's server. Commands, in Slovenian, by English names, declared to the server as
  MetaOS starts (`DiscordCommandsRegistration`, all at once): `/search`, `/episode` (autocomplete), `/idea`, `/ideas`
  (the most wanted), `/sessions`, `/events` (anyone's), `/attention` (Home's rules, [`Attention.kt`](src/main/kotlin/si/ogrodje/metaos/Attention.kt),
  ported from `fe/src/attention.ts`, which has to follow it), `/ask` (below), `/tool` (any MCP tool by name, its
  arguments as JSON; one that changes or deletes what's there only with `confirm`), `/whoami`; and on a message, Save
  as idea and Log a post (a distribution). The team's answers are for the asker only (ephemeral), but in the team's
  channels (`DISCORD_TEAM_CHANNELS`). Cards are Components V2 (`DiscordCards`): an episode's with its thumbnail,
  people, votes (Up and Down buttons, a second press takes it back), what needs attention, where to listen, Comment and
  its thread; names and titles escaped (`DiscordUi.escaped`), mentions never parsed.
- **Ask Iva** (`DiscordAsk`): a question answered by OpenRouter's model (Agents', `METAOS_AGENTS_MODEL`), with
  MetaOS's tools that only read, called as whoever asked, so it sees what they may and changes nothing; off without
  `OPENROUTER_API_KEY` (production's from `metaos-secret`: `PROD_OPENROUTER_API_KEY`, else `OPENROUTER_API_KEY`).
- **The forum** (`DISCORD_FORUM_CHANNEL`, [`DiscordFeed.kt`](src/main/kotlin/si/ogrodje/metaos/DiscordFeed.kt),
  `DiscordThreads`): a post a episode, kept in `discord_threads`: every new idea's, and any episode's the team opens
  from its card; its card the post's first message, kept up to date as the episode, its people and votes change. A
  comment in MetaOS is told in the thread, and edited and deleted with it; a message in the thread by someone on the
  team is their comment (`comment_on_episode` as them), and its edit and delete follow it (`discord_messages`, which
  keeps either way, so neither is told twice). A post someone on the team makes in the forum is an idea, by its title,
  its first message its tiny summary, with its card replied in it. Someone not on the team gets 🔒.
- **The feed** (`DiscordFeed`): what the histories tell (`AuditLog.toldAfter`, `History.told`), every 20 s, as one pod
  (an advisory lock), from where it stopped (`discord_cursors`; the latest change the first time, never the past),
  rows 15 s old or more (`metaos.discord.feed-settled`), as a transaction that began earlier may still commit a lower
  ID: the forum's posts and comments, and what the team did in `DISCORD_ACTIVITY_CHANNEL`, a line a change, in
  History's words. Each row's forum work is a transaction of its own, so what fails there rolls back only it, never the
  cursor (which once stayed put while the activity channel was told the same every round): a row Discord refuses (4xx,
  its fields' errors in the log, `DiscordApi.fieldErrors`) or that fails otherwise is passed over; while Discord or the
  database can't be asked, the feed stops there till the next round. A button's emoji has to be one Discord knows
  (`▲` isn't), or it refuses the whole card; the tests' stand-in refuses them too. Each weekday at 8:00, what needs
  attention in `DISCORD_PRODUCTION_CHANNEL`, once (`morning`).
- **The Gateway** (`DiscordGateway`): only for what it alone says, messages in the forum's threads (and new posts).
  One pod holds it, by a session advisory lock on a connection of its own, as `Changes` listens; the other takes over
  once that's gone. It heartbeats, resumes and reconnects by itself; a token or intent Discord won't take (4004,
  4014) stops it until it's fixed. Intents: Guilds, Guild Messages and Message Content (privileged, on in the Developer
  Portal). `metaos.discord.gateway=false` keeps a MetaOS off it.
- **The team's role** (`DiscordRoles`, `DISCORD_TEAM_ROLE`): every ten minutes, as one pod, staff in Keycloak
  (`metaos-user`) with a linked Discord account get it, the rest lose it; never everyone at once. Needs Manage Roles,
  Iva's role above it, and the Server Members intent.
- `DiscordApi` keeps Discord's rate limits by route (its `X-RateLimit-*` headers, the global one too), waits out a 429
  of up to 5 s, retries 5xx, and never logs an interaction's token. Without `DISCORD_BOT_TOKEN` Iva is off; without
  `DISCORD_PUBLIC_KEY` its interactions; without `METAOS_DISCORD_CLIENT_SECRET` it knows nobody; each channel's part
  without its ID (`metaos-config`). Development has an app of its own (Iva (dev)) in a test server, never production's,
  as two MetaOSes on one bot would both hold its Gateway. DEPLOY.md, Discord, has the setup.
- `DiscordTest` runs interactions signed by a key of its own, the forum, the feed and the Gateway's messages against a
  stand-in Discord, as people Keycloak knows (a `DiscordUsers` of its own); `DiscordSignatureTest` the signatures,
  routes, escaping and limits.

### Feature flags (Unleash)

A change to MetaOS can ship turned off, behind a feature flag, and be turned on once it's ready, for everyone, the team,
some users or a share of them, without a deploy. The flags are [Unleash]'s, its open-source edition, MetaOS's own
([`deployment-unleash.yaml`](k8s/base/deployment-unleash.yaml)): one server in `metaos-prod`, in database
`metaos_unleash` of the shared CNPG cluster (role `metaos_unleash`, `k8s/set_secrets.sh`), which it migrates itself.

- Its UI, where flags are made and turned on and off, is at https://metaos-unleash.ogrodje.dev, behind Cloudflare
  Access for the team (`infra/elysium/factory/metaos_uis.tf`), and takes a sign-in of its own too: Unleash's own users, as its open-source edition signs
  in no other way (Keycloak would take its Enterprise edition). Its first, `admin`, is made on its first start with
  `PROD_UNLEASH_ADMIN_PASSWORD`, which it logs then: change it once signed in (Profile), and add the team's as users
  there (Admin → Users). In development it's compose.yml's `unleash`, http://localhost:4242, `admin` / `unleash4all`.
- Environments: production's tokens are for Unleash's `production`, compose's for `development`, so a flag is on or
  off in each on its own.
- The app ([`Flags.kt`](src/main/kotlin/si/ogrodje/metaos/Flags.kt)): `Flags.enabled(name, default)`, through
  Unleash's Java SDK, as a backend client, with `UNLEASH_URL` (`http://unleash:4242/api`) and `UNLEASH_API_TOKEN`
  (unleash-secret's `backend_token`; compose's `default:development.metaos-dev-backend`). The SDK keeps the flags in
  MetaOS and asks Unleash what changed every 15 s, so a check is a lookup; it evaluates the flag's strategies in MetaOS,
  for the signed-in user's Keycloak ID (`userId`). It asks once as MetaOS starts, for 2 s at most, so it starts with
  them as they are, and never fails to start over it.
- The front-end ([`fe/src/flags.ts`](fe/src/flags.ts), `plugins/flags.ts`): `useFlag(name)` (`flagState.ts`), through
  Unleash's frontend SDK (`unleash-proxy-client`), which asks the front-end's own `/flags` (`server/routes/flags`,
  `server/unleash.ts`), which asks Unleash's frontend API with `NUXT_UNLEASH_TOKEN` (unleash-secret's `frontend_token`;
  compose's `default:development.metaos-dev-frontend`): so the browser never gets a token, and Unleash isn't reachable
  from the internet. The server renders a page with the flags as they are for someone not signed in, which the page
  comes with and the browser starts from, so it hydrates as rendered; then it asks for whoever's signed in (`userId`,
  and a context field `team`, `true` or `false`) every 30 s. A page that's kept (Cloudflare) has the flags it
  was rendered with until it's rendered again, a minute or so.
- When Unleash is down or off (no token), MetaOS works as ever: each flag is what Unleash last said (the app's SDK
  keeps it in a file, for the next start too; the browser in memory), else its default, the app's `default` and the
  front-end's in `FLAGS`. Unleash's frontend API lists only the flags that are on, so once it's answered, one it didn't
  list is off: a flag that's on by default has to be in Unleash, and on, before code that reads it ships.
- Adding a flag: make it in Unleash's UI, in project `default` (a release flag, named in kebab case, e.g.
  `patreon-links`), in development and production, with a strategy (Standard, or a gradual rollout, or `team` is
  `true`, a context field to add once in Configure → Context fields), and say what it's for. In the app, read it with
  `flags.enabled("its-name")`; in the front-end, add it to `FLAGS` with its default and read it with `useFlag`. Its
  code goes, and the flag in Unleash is archived, once it's on for good.
- Turning one on or off: in Unleash's UI, its environment's switch, or its strategy for a share of users or the team.
  The app has it within 15 s, the browser within 30 s, a page rendered for anyone within its minute.
- `clipper` keeps Clipper's tab, page and an episode's clips (Clipper) out of the front-end until the team turns it on,
  off by default.
- `patreon-links` is the example: an episode's page lists its audio and bonus on Patreon too, not only its video
  (`ListenLinks.vue`'s `allPatreon`), off by default.
- Tokens: Unleash makes the two in unleash-secret on its first start only, while it has none (`INIT_*_API_TOKENS`).
  After that, a new one is made in its UI (Admin → API access: a backend one for the app, a frontend one for the
  front-end, environment production), put in `.envrc` as `PROD_UNLEASH_BACKEND_TOKEN` or `_FRONTEND_TOKEN` (its part
  after `production.`), `k8s/set_secrets.sh` run, and MetaOS and metaos-web restarted; then the old one deleted there.
- Monitoring: Unleash's metrics (`/internal-backstage/prometheus`: requests, flags, its database pool, Node's) are in
  Prometheus by a ServiceMonitor, as Temporal's, and MetaOS's own have `metaos_unleash_connected` (1 while MetaOS has
  its flags from Unleash, also the `unleash` health check). Unleash's UI says which
  flags MetaOS and the browsers ask for (the SDKs' metrics), so one nothing reads is seen.
- `FlagsTest` runs the app's SDK against a stand-in Unleash, and without one; `flags.spec.ts` the front-end's rules.

### Sentry

MetaOS, its front-end, patreon-gateway, the scrapers and clipper report to Sentry: organization `ogrodje`
(https://ogrodje.sentry.io), project `metaos`, in Sentry's US region, on its free Developer plan: 5,000 errors, 5
million spans and 5 GB of logs a month, after which it takes nothing until the next, one uptime check and one user
([`Sentry.kt`](src/main/kotlin/si/ogrodje/metaos/Sentry.kt), `sentry.*` in `application.properties`).

- The JVM services have Sentry's Spring Boot integration (`sentry-spring-boot-4`) and its Logback appender, the same
  version in each (`sentryVersion`), on with `SENTRY_DSN` and `SENTRY_ENVIRONMENT` (`metaos-config`), off without, as
  in development and the tests: what fails a request (once Spring's own resolvers have left it), each error logged, an
  event each, with what was logged before it as its breadcrumbs, warnings and errors as Sentry's logs, and one in
  twenty of MetaOS's requests as traces (`SENTRY_TRACES_SAMPLE_RATE`), but the probes' and `/events`', which last half
  an hour. patreon-gateway's, the scrapers' and clipper's work is Temporal's activities, not requests, so they send no
  traces. Each is tagged `service`: `metaos`, `patreon-gateway`, `scrapers`, `clipper` or `metaos-web`.
- MetaOS runs with Sentry's OpenTelemetry agent too (`-javaagent`, `docker/Dockerfile`, from `build/sentry`, which
  `./gradlew bootJar` fills), so its traces have what the SDK alone doesn't see: GraphQL's operations, the repositories'
  calls, Hibernate's and the JDBC queries, the calls out. Its version has to be the SDK's (`sentryVersion`), or the SDK
  refuses to start. The starter starts the SDK, not the agent (`SENTRY_AUTO_INIT=false`), and nothing goes to
  OpenTelemetry's own exporters (`OTEL_*_EXPORTER=none`). Every span without a parent would start a trace of its own,
  so the agent leaves Temporal's polls (gRPC, which never end) and the scheduled tasks (the live updates' heartbeat,
  every 25 s) untraced, and `OnlyRequestsTraced` (`Sentry.kt`) keeps only a trace that starts with a request MetaOS
  answers, not one that starts in what it does by itself, e.g. Unleash asking for its flags, a workflow's activity
  calling Dropbox or a repository's call from an import. It costs
  some 140 MB and a second and a half at start; class data sharing is off with it (`-Xshare:off`), as the JVM warns
  otherwise.
- Nobody's address, token or name goes with them (`send-default-pii`, off): no user, no cookies, no `Authorization`.
  The project keeps no IP addresses (its Security & Privacy settings) and scrubs what looks like a password. The
  privacy policy says so; a change to what's sent changes it too.
- GraphQL answers 200 with a field's error in its body, which Spring for GraphQL logs as an error when no resolver takes
  it, so Sentry has it from the log. The caller's mistakes don't go (`callersMistake`: `IllegalArgumentException`,
  which `require` throws, an argument that doesn't convert, being denied): they're resolved
  (`BadRequestExceptionResolver`, Spring Security's) or ignored (`BindException`, `sentry.ignored-exceptions-for-type`).
  MCP tools fail into their results, which Spring AI doesn't log, so an advisor on `@McpTool` methods reports what a
  tool throws, but the caller's mistakes, tagged `mcp.tool`.
- An error logged without an exception is grouped by its message as written, its pattern: what tells two apart goes in
  the pattern (`ConnectionHealthIndicator`'s name), not only in its arguments, or they're one issue.
- The front-end has `@sentry/nuxt` ([`fe/src/sentry.ts`](fe/src/sentry.ts), `fe/sentry.client.config.ts` and
  `sentry.server.config.ts`, which the module bundles into the server's build, so it starts first), on with
  `NUXT_PUBLIC_SENTRY_DSN` and `NUXT_PUBLIC_SENTRY_ENVIRONMENT` (`deployment-web.yaml`), which the browser has from the
  runtime config and the server from its environment: the pages' errors, Vue's too, and a tenth of page loads,
  navigations and the server's requests as traces, which go on into MetaOS (the page's own origin only, so Keycloak and
  other sites get no trace headers), but `/healthz` and `/flags`. No Session Replay, no user, and nothing kept in the
  browser. The server's SDK takes the visitor's address and the proxies' headers (`X-Forwarded-For`,
  `CF-Connecting-IP`) out of what it sends, keeping only plain ones (`KEPT_HEADERS`), as it would send them even without
  `sendDefaultPii`; and names a page's render after the page, not the `/flags` it asks while rendering.
  `sentry.spec.ts` has the rules.
- Source maps: a build with `SENTRY_AUTH_TOKEN` (CI's, Secret Manager's scope `registry`) uploads them to Sentry, the
  browser's hidden, and deletes them, so the image serves none; without it, none are made but the server's, and nothing
  is sent. A failed upload doesn't fail the build.
- No releases: an image is found by what it's made from, so it doesn't change with each commit (Deployment), and
  nothing in it says which commit it is. Issues go by when they were first and last seen; the front-end's source maps
  are matched by the debug IDs in its files.
- Sentry asks `https://ogrodje.si/readyz` every minute (Monitors → Uptime: MetaOS, through Cloudflare's tunnel), and
  after three failures in a row it's an issue, which the project's alert for high-priority issues mails. It's the free
  plan's one check: the pages and Keycloak aren't checked on their own.
- The project, its alert and the uptime check were made in Sentry's pages, not by Terraform (infra/README.md, what
  isn't Terraform's): the SDKs need only the DSN, which is as public as the pages, which send it.
- **Every Sentry issue is a Linear issue** of team OG, in triage, labelled Sentry, which Elysium's bridge keeps in step
  ([`infra/elysium/README.md`](infra/elysium/README.md), Sentry's issues in Linear): Elysium comments what it found,
  a person decides (delegates it to Elysium, takes it, or cancels it, which archives it in Sentry), and once the fix is
  deployed it's done and resolved in Sentry; if Sentry sees it again, it's back in triage. So a fix's pull request
  says `Fixes OG-…` and names the Sentry issue (`METAOS-…`), and nobody resolves it in Sentry by hand.
- In development, `SENTRY_DSN` (and `SENTRY_ENVIRONMENT=development`) in `.envrc` sends a local run's to Sentry, and
  `NUXT_PUBLIC_SENTRY_DSN` the front-end's, against the month's quota; without them nothing is sent. With the agent:
  `./gradlew bootJar`, then `-Xshare:off -javaagent:build/sentry/sentry-agent.jar` in IntelliJ's run configuration (VM
  options) and the Dockerfile's `SENTRY_AUTO_INIT` and `OTEL_*` in its environment.
- `SentryTest` runs the app with a DSN nobody answers and keeps what would be sent; `ErrorReportsTest` the MCP advisor
  and the sampler; `sentry.spec.ts` the front-end's options. The tests don't run the agent.
- Metrics: MetaOS (`metaos_*_connected`, `metaos_changes_*`), patreon-gateway, Keycloak (its sign-ins,
  `keycloak_user_events_total`, which its image builds in: `KC_EVENT_METRICS_USER_ENABLED`), Temporal and Unleash have
  Prometheus's endpoints and ServiceMonitors, which Elysium leaves out until it has a Prometheus (`k8s/elysium`).

### Previews

An agent shows its change working as a preview: its worktree's MetaOS and front-end, built where it works and run in
Elysium (`infra/elysium/factory/previews.tf`), at `https://preview-N.ogrodje.dev`, for the human to try out and the agent
to check, until it's done with ([`preview/preview.sh`](preview/preview.sh)). Behind Cloudflare Access: only the team
gets in.

```bash
just preview up            # build this worktree and run it; prints its address. Again to update it, keeping its data
just preview up --fresh    # ... with its data started over from preview/seed.sql
just preview ls            # the slots and whose they are
just preview logs api|web  # its MetaOS's or front-end's log (-f to follow; postgres and seed too)
just preview down          # done: stop it, clear its build and its data
```

Where there's no `just` (a Canvas), `preview/preview.sh up` and so on.

- **When:** a change someone should see or click through (pages, sign-in, what the API answers) gets a preview
  before it's handed over: run `preview up`, check it yourself, and give the human its address with what to look at.
  From a Canvas, check it at the address `up` prints for the cluster (`http://preview-N.previews.svc.cluster.local:3000`,
  no Access in the way): `curl` its pages and `/graphql`. Take it down once they've seen it or the work is merged.
- **Done is cleared:** `preview down`, the branch's pull request merged or closed (the bridge tells the previews'
  manager), or nobody updating it for 24 hours: its pod stops, and its build and database are deleted.
- **Slots:** two, so their addresses never change: slot N is `https://preview-N.ogrodje.dev`. A worktree keeps its
  slot until it's done; when both are taken, `up` says whose they are, and an agent waits or asks rather than taking
  another's down.
- **How:** `preview up` builds the boot jar and `fe/.output` where it runs, and uploads them with `preview/seed.sql`
  to the previews' manager (`elysium/previews/manager.ts`), which runs them in the slot's pod: the boot jar and the
  front-end on the images production runs them on, with a Postgres of its own, which Flyway migrates and
  `preview/seed.sql` fills when it's new: made-up shows, people, a session and episodes at each stage, nobody's real
  data; but for the Events page's organisations and events, a copy of production's public ones (taken through MetaOS' MCP,
  `list_organisations` and `list_events`, with long descriptions cut short and the dates moved to as far from the day
  it's loaded as they were), so the calendar's links meet real titles, places, diacritics and multi-day events. Whatever the agent adds on top stays until `--fresh` or `down`. In a Canvas, `PREVIEWS_URL` and
  `PREVIEWS_TOKEN` (its secrets) say where the manager is; elsewhere, Elysium's kubeconfig (`just elysium-kubeconfig`)
  reaches it through a port-forward. A preview gets no secrets: no Drive, Dropbox, Koofr, Patreon, YouTube, agents
  (OpenRouter), Temporal or Unleash (the flags' defaults), so it changes nothing real. Cloud Storage is the one it
  gets, development's buckets only (`ogrodje-metaos-dev` and `-public-dev`, whose CORS has the slots' addresses,
  `infra/gcp`), so a preview publishes pictures and takes the team's uploads, as development does.
- **Sign-in:** as `dev` / `dev` (staff), or `member` / `member` (a member, Jan Oblak in the seed), through the previews' Keycloak (realm `metaos` from `infra/keycloak/preview`,
  which names the slots' addresses as metaos-ui's redirect URIs), on the preview's own origin under `/auth`: its
  tokens have the slot's issuer, which its MetaOS checks. Its console is never public; `just keycloak apply preview`
  reaches it through a port-forward.
- `preview/seed.sql` follows the schema: a migration that changes what it inserts into changes it too.

### Deployment

Production runs on Elysium, Ogrodje's Vultr Kubernetes cluster in Amsterdam ([`infra/elysium`](infra/elysium/README.md)),
since 2026-12-02 (until then on ogrodje-one, at Hetzner, shut down the same day), namespace `metaos-prod`, from
[`k8s/elysium`](k8s/elysium/kustomization.yaml): `k8s/base` with Elysium's own (Vultr's registry, no Ingresses, the
platform nodes). The app is at `https://ogrodje.si` (which www redirects to, and `metaos.ogrodje.si`, its address until
OG-59, to its home page) and its Keycloak at `https://metaos-auth.ogrodje.si`, which Cloudflare's tunnel sends to their
Services (`infra/elysium/tunnel`), with no ingress controller. Its Postgres is Elysium's CNPG `pg/main-cluster`, backed
up to Cloud Storage. Pushes to `master` deploy through [`.github/workflows/deploy.yml`](.github/workflows/deploy.yml),
as `metaos-deployer`, which may change only MetaOS's objects there (`just elysium-deploy-credentials`);
[`k8s/README.md`](k8s/README.md) has the manifests, the one-time setup and the `just` recipes for deploying by hand
(`just deploy elysium`). [`DEPLOY.md`](DEPLOY.md) explains the setup, the decisions behind it and what is left to do.

- Pull requests run the same tests, [`.github/workflows/test.yml`](.github/workflows/test.yml), each part a job of its
  own, at once (the app's in three, the front-end, patreon-gateway, the scrapers, clipper), and the job `test`, which
  passes once they all did: the check master's ruleset `master: tests pass` requires; and a person's approval, which
  `master: reviewed` requires of everyone but repository admins (since 2026-12-03, so that Elysium's, elysium-og's, are
  reviewed before they're merged; a ruleset can't single one account out). Admins bypass both, so they can still push to
  `master`, and merge their own without an approval: `gh pr merge --admin --squash`, or GitHub's "bypass rules" box.
  Auto-merge (`gh pr merge --auto --squash`) merges a pull request once its tests pass and it's approved, and so deploys
  it; it doesn't bypass, so it waits for an approval, an admin's own pull request's too.

- The pages are the front-end's own Deployment, `metaos-web`, also two pods: the tunnel sends MetaOS's paths
  (`/graphql`, `/events`, `/mcp`, `/.well-known`, `/koofr`, `/dropbox`, `/discord`, the probes) to MetaOS and everything else to
  it (`metaos_paths` in `infra/elysium/tunnel/tunnel.tf`); its server asks MetaOS's GraphQL inside the cluster (`http://metaos`). Cloudflare caches the pages anyone may
  see as their `Cache-Control` says, which a Cache Rule has to allow, as it doesn't cache HTML by default (`metaos:
  pages`, `infra/cloudflare/caching.tf`, which keeps MetaOS's own paths out); the team's pages say `no-store`.
- MetaOS runs as two pods, so one answers while the other restarts or rolls out. Nothing may live in one pod's memory
  that another needs: MCP is stateless (`spring.ai.mcp.server.protocol=STATELESS`, no `Mcp-Session-Id`), as no tool
  needs a session and the bearer token says who's calling; every pod listens for changes (Live updates) and checks its
  connections; caches like `DropboxFolderIndex` are each pod's own. Flyway takes a lock, so both may start at once.
- The scrapers are one pod too (`deployment-scrapers.yaml`), Temporal's worker on task queue `scrapers`, with
  Playwright's browser beside it, no state and no Ingress (Events).
- So is Clipper's worker (`deployment-clipper.yaml`), Temporal's worker on task queue `clipper`, no state but its
  scratch and no Ingress, ranked below everything else (PriorityClass `metaos-background`, `infra/elysium/platform`,
  which has to be there before its first deploy), with limits a render can't pass and 15 minutes to finish one
  (Clipper).
- patreon-gateway is one pod (`deployment-patreon-gateway.yaml`), with its state on a volume, and no Ingress: MetaOS
  calls it at `http://patreon-gateway`, with the token from `patreon-gateway-secret` (`k8s/set_secrets.sh`), and it
  works on Temporal's task queue `patreon` (`TEMPORAL_ADDRESS=temporal:7233`). CI tests,
  builds and rolls it out with the rest. Its Chromium is a container of its own in the pod, Microsoft's Playwright
  image, which the node pulls from Microsoft, so the browsers never go through our registry; its
  version has to be the gateway's Playwright's (`BrowserVersionTest`). Cloudflare turns away Patreon's pages from the
  cluster's address, so the browser goes out through nuc8 (not a datacenter's address, which it turns away; low,
  oto.srv4all.net, until it was deleted on 2026-12-02), the tailnet's exit node, by the pod's `tailscale` container (an
  ephemeral machine, `PROD_PATREON_TAILSCALE_AUTHKEY`); while nuc8 is down, jobs wait and try again.
- CI builds each image (`metaos`, `metaos-web`, `patreon-gateway`, `scrapers`, `clipper`, `keycloak`) in a job of its own, at once, each
  building what goes in it first (and testing it, but for the app's, whose tests, the longest, are three jobs of their
  own beside them), and the deploy waits for all nine. They get devenv.nix's JDK, Node and Yarn, the same versions, from
  GitHub's setup actions rather than Nix ([`.github/actions/toolchain`](.github/actions/toolchain/action.yml), which
  has to follow devenv.nix), as entering devenv's shell took a minute a job, and production's ffmpeg and ffprobe for
  `MediaProbeTest` and clipper's tests. Gradle's configuration cache (MetaOS's, patreon-gateway's, the scrapers' and
  clipper's, each in its
  `gradle.properties`) is kept between runs by setup-gradle, encrypted with `GRADLE_ENCRYPTION_KEY`, GitHub's one
  secret of CI's (infra/README.md, CI's secrets), so a run that didn't change the builds skips configuring them; a task
  it can't keep fails the build, so `test.yml` dry-runs the images' `bootJar`s too. CI's Gradle fetches Maven Central's
  artifacts through Google's mirror first (the toolchain's `maven-central-mirror.init.gradle.kts`), as Central answers
  GitHub's runners 429 when their shared addresses have asked too often. The app's tests run on three runners, a third
  of the test classes each, by their names' hash (`-PtestShard=1/3`, `build.gradle.kts`), each in three JVMs
  (`-PtestForks=3`), with their Postgres pulled while Gradle starts. The test JVMs share one Postgres (Testcontainers'
  reuse, `TESTCONTAINERS_REUSE_ENABLE`, also in devenv,
  where it stays up between runs), on which the migrations run once, into a template named after them; each Spring
  context gets a copy of it, a database of its own, dropped with it (`TestcontainersConfig`). Tests that change no
  beans or properties share one context. A rollout starts both new pods of the front-end and of the app at once, while
  the old ones keep serving. The app's went one at a time on ogrodje-one from 2026-10-27, when a deploy that changed
  every image ran its one node, shared and at 85% of its memory, out of it; on Elysium they ask for more memory than
  they use, so the scheduler starts one only where there's room, and one that doesn't fit waits for an old one to go
  (2026-12-15). The images
  are reproducible: their
  files have `SOURCE_DATE_EPOCH`'s time (`rewrite-timestamp`), not the build's, and the boot jars are too (no file
  timestamps, `AbstractArchiveTask`), so a layer that didn't change, e.g. the dependencies, is the blob the registry
  has, which isn't pushed again. An image that didn't change is the same
  image, and the deploy points the Deployments at the images by digest, so it rolls only what changed: Keycloak (whose
  `kc.sh build` layer comes from GitHub's cache) and patreon-gateway (whose restart cuts its job short) mostly stay
  up. Anything that puts the build's time into a jar or an image, e.g. Spring Boot's `buildInfo()`, undoes that.
  `nuxt build` does (a random build ID, build times, files' mtimes, its styles in the order they were done), so the
  front-end's image is tagged `src-<key>` too, the key git's hashes of what it's made from (`sources` in the
  workflow's matrix) and its base image's digest: a run that finds one of the same key tags it again instead of
  building, and `metaos-web` isn't rolled.
- patreon-gateway's image is on distroless Java, as the app's, with whose layers it shares: Playwright's driver runs
  its Node.js itself, no shell needed, and the boot jar has only Linux's (`linuxDriverBundle`; the bundle has five
  platforms', 200 MB).

[Ogrodje]: https://ogrodje.si
[Nix]: https://nixos.org/
[devenv]: https://devenv.sh/
[Keycloak]: https://www.keycloak.org/
[Nuxt]: https://nuxt.com/



[Temporal]: https://temporal.io/
[Unleash]: https://www.getunleash.io/
