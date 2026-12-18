# Deployment

MetaOS runs on the ogrodje-one Kubernetes cluster in namespace `metaos-prod`. It follows the same pattern as goo,
boo-run and bongbong: images in the Tailscale registry, `kustomize` picks the tags, Postgres is the shared CNPG
cluster, ingress-nginx routes and Cloudflare terminates TLS.

[`k8s/README.md`](k8s/README.md) is the operational reference (commands, checks). This document covers the setup as a
whole, the decisions behind it and what is still left to do.

Status (2026-10-19): everything is written and verified locally. Nothing is deployed or committed yet.

## What it sets up

| Piece                       | Where                                         | Notes                                                                                   |
|-----------------------------|-----------------------------------------------|-----------------------------------------------------------------------------------------|
| App                         | `https://ogrodje.si`                          | `/mcp` is the MCP endpoint; `/graphql`, `/events` and the thumbnails are the front-end's |
| Front-end                   | `https://ogrodje.si`, all other paths         | `metaos-web`: Nuxt on Node, renders the pages anyone may see; Cloudflare caches them    |
| Keycloak                    | `https://metaos-auth.ogrodje.si`              | Own instance, realm `metaos` baked into the image and imported on first start           |
| Postgres                    | `main-cluster` in namespace `pg`              | Databases `metaos` and `metaos_keycloak`, each owned by a role of the same name         |
| Images                      | `registry.folk-decibel.ts.net/metaos/...`     | `metaos`, `metaos-web`, `keycloak`, `patreon-gateway`; deployed by digest               |
| Workers                     | `scrapers`, `clipper`, one pod each           | Temporal's workers on queues of their own, no Ingress; `clipper` ranked below the rest   |
| Actuator and metrics        | Port 9090                                     | Never routed by the Ingress; Prometheus scrapes it through a ServiceMonitor             |
| Probes                      | `/livez`, `/readyz` on port 8080              | Public through the Ingress, but they only answer UP or DOWN                             |

### Files

```
docker/Dockerfile            the app: boot jar on distroless Java 25, Spring Boot layers, runs as non-root
docker/keycloak.Dockerfile   Keycloak 26.8.3, optimized build, with MetaOS's provider (keycloak/remember-me)
docker/web.Dockerfile        the front-end: Nuxt's build (fe/.output) on distroless Node 26, runs as non-root
.dockerignore                allowlist: only the boot jar, the provider's sources and fe/.output enter the build context
k8s/base/
  namespace.yaml             metaos-prod
  deployment-metaos.yaml     ConfigMap, Deployment, Service, Ingress (MetaOS's own paths), ServiceMonitor
  deployment-web.yaml        the front-end: Deployment, Service, Ingress (everything else)
  deployment-keycloak.yaml   Deployment, Service, Ingress
  kustomization.yaml         the resources, the public URLs and the image tags
k8s/set_secrets.sh           database roles and databases, secrets, registry pull secret
k8s/ci/deployer.yaml         CI's permissions, scoped to metaos-prod
k8s/README.md                operational reference
.github/workflows/deploy.yml test, build, push, deploy and smoke-test on push to master
justfile                     the same steps by hand: just push, just deploy, just logs, just manifests
```

### Details

- **Public URLs in one place.** `kustomization.yaml` generates a `public-urls` ConfigMap (Keycloak hostname, issuer,
  MCP URL) that both Deployments read. Its name carries a content hash, so changing a URL rolls both.
- **Proxy headers.** The app trusts ingress-nginx's `X-Forwarded-*` headers, so its OAuth metadata advertises
  `https://ogrodje.si/mcp` rather than the pod's own address.
- **Streaming.** The app's Ingress turns off nginx buffering and raises the timeouts to an hour, because Streamable
  HTTP responses can be long-lived SSE streams. `/events`, the front-end's stream of changes, is one too; it also says
  `X-Accel-Buffering: no`, and sends a heartbeat every 25 s, as Cloudflare hangs up after 100 s of silence.
- **Probes.** Both Deployments have a startup probe, so Flyway migrations and Keycloak's first-start bootstrap don't
  get the pod killed. Keycloak 26.8 answers `started` and `live` while still bootstrapping and only `ready` once
  it's done; readiness keeps traffic away until then. The app's probes use `/livez` and `/readyz` on port 8080 rather
  than actuator on 9090: that's a second Tomcat, which would still answer UP if 8080 hung. Startup probes wait 10 s,
  by when the ports are usually open, so a rollout doesn't log connection-refused warnings.
- **Graceful shutdown.** Both Deployments have a 10 s `preStop` sleep (distroless has no `sleep` binary, so this uses
  the Kubernetes sleep action) to let ingress-nginx drop the old pod before it shuts down. The app then ends its
  `/events` streams, which graceful shutdown would otherwise wait out, and browsers reconnect to the new pod.
- **Resources.** Memory requests and limits, no CPU limit, as in bongbong: a CPU quota would only throttle JVM
  startup on a shared node.
- **`set_secrets.sh` is idempotent.** It finds the CNPG primary by label, creates roles and databases only if
  missing, and always resets the passwords, so re-running it with new values rotates them. Secrets are applied
  rather than deleted and recreated, so there is no window without them.
- **The `dev` user** (`dev` / `dev`) is development's only: production's realm has none (`dev_user` in
  `infra/keycloak`).

## Changes to the app

- `build.gradle.kts`: added `micrometer-registry-prometheus`. The boot jar is now always `metaos.jar`, so the
  Dockerfile doesn't depend on the version.
- `Security.kt`: `/actuator/prometheus` is allowed without a token, next to `/actuator/health/**`. In Kubernetes
  actuator is on port 9090 only, so this doesn't expose anything publicly.
- `application.properties` (main and test, because the test copy replaces the main one): health probe groups on, and
  `health,prometheus` exposed.
- `SecurityTest.kt`: a test that `/actuator/prometheus` is public and serves metrics.
- `devenv.nix`: added `just`.

## How it was verified

- The full test suite passes, including the new Prometheus test.
- `kustomize build k8s/base` renders; `k8s/ci/deployer.yaml` passes a client dry-run; the workflow YAML parses; the
  justfile lists its recipes; `set_secrets.sh` passes `bash -n`.
- Both images build for `linux/amd64` and natively.
- **App image**, run against the local compose Postgres with the production settings:
  - liveness, readiness and `/actuator/prometheus` answer on 9090;
  - actuator returns 401 on the public port 8080;
  - with proxy headers, the protected resource metadata is `https://ogrodje.si/mcp` with authorization server
    `https://metaos-auth.ogrodje.si/realms/metaos`, and anonymous `/mcp` gets a 401 pointing at it.
- **Keycloak image**, run against a throwaway Postgres:
  - realm `metaos` is imported;
  - the issuer comes from `KC_HOSTNAME`;
  - the `mcp:tools` audience is the production MCP URL;
  - the `dev` user accepts the secret password and rejects `dev`.
- **The SQL from `set_secrets.sh`** ran twice cleanly against the throwaway Postgres. Both roles can log in, and the
  `metaos` role can create the `citext` extension that `V1__init.sql` needs.

### Not yet verified

- Nothing has been applied to the cluster. One read-only look showed `metaos-prod` exists but is empty (no `regcred`
  yet) and that `main-cluster-1` is the CNPG primary. The ingress controller's configuration wasn't checked.
- The workflow hasn't run: there is no git remote yet.

## Decisions to confirm

- **Hostnames.** `metaos.ogrodje.si` and `metaos-auth.ogrodje.si` are placeholders. They're set in
  `k8s/base/kustomization.yaml`, the two Ingresses and the smoke test in `.github/workflows/deploy.yml`.
- **Own Keycloak.** MetaOS gets its own Keycloak, as in `compose.yml`. The alternative is a `metaos` realm on goo's
  existing Keycloak at `keycloak.ogrodje.si`.
- **Login from claude.ai and ChatGPT.** The realm lets clients register themselves with redirect URIs on `localhost`,
  `claude.ai`, `claude.com` and `chatgpt.com` (its Trusted Hosts policy, `infra/keycloak/realm/registration.tf`).
  Anyone can register such a client, but its tokens only work for an approved user who
  signed in and agreed to the consent screen.

## Differences from the older projects

- **No registry cleanup job.** Tags are commit hashes, which don't sort by age, so boo-run's keep-the-newest-three
  job could delete the image that's currently deployed.
- **Deploy annotations use own keys** (`ogrodje.si/git-sha`, `ogrodje.si/deployed-by`, `ogrodje.si/deployed-at`).
  boo-run overwrites `deployment.kubernetes.io/revision`, which belongs to the Deployment controller.
- **CI permissions are namespaced.** bongbong's deployer role is cluster-wide; this one is a Role in `metaos-prod`
  plus get/patch on that one Namespace object. CI has no access to secrets: `set_secrets.sh` is run by hand.

## Known trade-offs

- **Realm `metaos` is Terraform's** ([`infra/keycloak`](infra/keycloak/README.md)), in every environment: Keycloak
  used to import it from `keycloak/metaos-realm.json` on its first start only, so production drifted from the file,
  changed by scripts and in the admin console. A change to it is now planned and applied, and one made in the console
  the next apply undoes. That includes `METAOS_MCP_URL` and `METAOS_API_URL`, the scopes' audiences:
  `infra/keycloak/prod` has to change with them.
- **Every deploy rolls Keycloak**, since both images get the same tag. It's a rolling update, so the old pod serves
  until the new one is ready.
- **Realms imported from the older realm file lack built-in client scopes.** An import that lists client scopes leaves
  Keycloak's own clients (account console, admin console, ...) without `roles`, `profile`, `email`, ..., so their
  tokens carry no roles and the account console fails with "Something went wrong" (a 403 from the account API).
  `metaos-realm.json` now lists only `mcp:tools` and sets the realm attribute `CreateDefaultClientScopes`, which makes
  the import create Keycloak's standard scopes and assign them as in a fresh realm. Production, imported before that
  change, had them added once by a script; realms Terraform makes have them from the start.
- **Sessions last 7 days idle, 30 days at most.** Keycloak's defaults, 30 minutes and 10 hours, signed people out of
  the front-end and MCP clients several times a day, as refresh tokens last only as long as the session.
  `infra/keycloak` has the longer ones; production has had them since 2026-10-20.
- **Sign-ins are remembered, 30 days idle, 90 at most.** Keycloak's sign-in cookie otherwise ends with the browser:
  it only outlives it with "Remember me", which logins through Discord and Google skip, so people signed in again
  after every restart: one person had 14 sessions from six days on production (2026-10-26), unused but alive. MetaOS's own provider
  ([`keycloak/remember-me`](keycloak/remember-me)), the last step of each identity provider's post-login flow, does
  what the box would. It's in Keycloak's image (`docker/keycloak.Dockerfile`), which has to be deployed before
  Terraform adds the step: Keycloak refuses a step whose provider it doesn't have. A flow whose step's provider is
  gone fails every login through it, so take the step out before the provider.

## Discord login

"Sign in with Discord" is in realm `metaos`'s Terraform
([`identity_providers.tf`](infra/keycloak/realm/identity_providers.tf)), first set up by a script through the admin
API. Its client secret comes from the environment when it's set or changed (`TF_VAR_discord_client_secret`), never
from git.

- **Generic OAuth v2 provider.** Keycloak has no Discord provider; the generic one reads `id`, `username`,
  `global_name` and `email` from `https://discord.com/api/users/@me`. The community keycloak-discord extension could
  restrict logins to a Discord server, but it targets Keycloak 26.0 and server membership isn't a fine enough gate.
- **Approval gate, then members.** The post-login flow `discord-post-login` denied Discord logins until the user had
  the realm role `metaos-user`, and an admin approved them by granting it. Since OG-57 anyone who signs in is a member
  (`metaos-member`, a default role) and only signs in; staff still need `metaos-user`, which MetaOS itself checks: it
  takes no token for the team's data, changes or MCP without it (see "Only approved users" below). The flow now only
  remembers the sign-in.
- **Emails aren't trusted.** Discord also returns unverified emails, and a verified email links a login's account to a
  Person (`Accounts.kt`). Keycloak mails the address a link to verify it before the sign-in goes through
  (`verify_email`), which an admin turned on by hand before members.
- Verified on a throwaway Keycloak 26.8.1, with a second realm standing in for Discord: denied without the role,
  allowed with it, denied again once it's removed; password logins unaffected; the Discord button redirects to
  `discord.com/oauth2/authorize` with scope `identify email`.

## Google login

"Sign in with Google" is beside it, with Keycloak's built-in Google provider, and the same approval gate.

- **OAuth client.** "Web application" client "Keycloak" in Google Cloud project `ogrodje-metaos`, with redirect URIs
  `https://metaos-auth.ogrodje.si/realms/metaos/broker/google/endpoint` and
  `http://localhost:8180/realms/metaos/broker/google/endpoint`. Its ID and secret are `GOOGLE_IDP_CLIENT_ID` and
  `GOOGLE_IDP_CLIENT_SECRET` in `.envrc`. The project's "Desktop app" client "MetaOS" is a different one: it is for
  the Drive bot (`google/refresh_token.sh`).
- **Post-login flow.** Same as Discord's, with its own flow `google-post-login`.
- **Emails are trusted.** Google only hands out addresses it has verified, so a Google user is a member at once, and
  making them staff is just granting the role. Keycloak 26 still asks to verify an existing account with the same email before linking it.
- **Publishing.** While the Google app is in *Testing*, only its test users can sign in with Google.
- Verified on a throwaway Keycloak 26.8.1: both scripts create the same flow structure and are idempotent, and the
  Google button redirects to `accounts.google.com/o/oauth2/v2/auth` with scope `openid profile email`.

## Front-end sign-in

## Only approved users

The approval gates only stand in front of logins, and Keycloak can issue a token without one: anonymous DCR lets a
client register for its own service account (`client_credentials`), whose token got `mcp:tools` with no user and no
approval. So both sides now require the realm role `metaos-user`:

- **Keycloak** puts `mcp:tools`, `metaos:read` and `metaos:write` into a token only when its user has the role, through
  the scopes' role scope mappings ([`scopes.tf`](infra/keycloak/realm/scopes.tf)).
- **MetaOS** requires the role next to the scope on `/mcp`, `/graphql`'s team data and the thumbnails (`Security.kt`).

The mappings take effect at once, so production got them in this order, with a script that first reported who would
lose access: everyone who should keep it was granted `metaos-user`, then the scopes were mapped, then the MetaOS that
checks the role was deployed.

Taking the role away now ends access within an access token's lifespan, at the next refresh; end the user's sessions
in Keycloak to make it immediate.

Verified on a throwaway Keycloak 26.8.1 with production's realm JSON: before the script a DCR `client_credentials`
client got a token with `mcp:tools` and the MCP audience; after it, the same request gets neither, while an approved
user's token from an MCP-style client (public, PKCE, full scope disabled) still has both and the role. Re-running the
script changes nothing; it refuses `--apply` while unapproved users remain, and fails on a missing scope.

The front-end signs users in with keycloak-js as client `metaos-ui`, and its "Sign in with Discord/Google" buttons go
straight to the identity provider (`idpHint`), so the approval gates above apply to it as they do to MCP clients.
`metaos-ui` and its scopes `metaos:read` and `metaos:write`, which put `/graphql` into the tokens' audience, are in
[`clients.tf`](infra/keycloak/realm/clients.tf) and [`scopes.tf`](infra/keycloak/realm/scopes.tf). Production has had
them since 2026-10-19.

- **Public client with PKCE.** A browser can't keep a secret. Redirect URIs and web origins are `METAOS_UI_URL` only.
- **Not realm defaults.** The scopes are assigned to `metaos-ui` alone: clients that register themselves (DCR) may
  ask for any realm default scope. Its tokens don't carry `mcp:tools` either, so they don't get into `/mcp`.
- Verified on a throwaway Keycloak 26.8.1 (the realm import, and the script creating and updating) and in dev: a real
  `metaos-ui` token has `/graphql` in `aud`, a login without PKCE is refused, `check-sso` finds an existing Keycloak
  session, signing out comes back to the front-end, and the Google button goes straight to Google.

## Server-rendered front-end

Added on 2026-10-23, on branch `ssr`; not deployed. Until then the app served the front-end, a Vite build in its jar,
as one `index.html` for every page, which the browser filled in from the API. Search engines that run JavaScript
could read it eventually; link previews (Discord, Slack, X, ...) and most other crawlers saw an empty page called
"Ogrodje MetaOS". Now the front-end is Nuxt, a service of its own, which renders the pages anyone may see on the
server and hydrates them into the same single-page app (CLAUDE.md, Front-end).

- **Two services on one host.** `metaos-web` (`deployment-web.yaml`, two pods) serves everything on
  `ogrodje.si` but MetaOS's own paths, which `metaos-ingress` keeps for the app: `/graphql`, `/events`, `/mcp`,
  `/.well-known`, `/koofr`, `/dropbox`, `/livez` and `/readyz` (ingress-nginx takes the longest matching path). The
  browser still sees one origin, so there's no CORS, and Keycloak's silent check works as before. The app serves no
  pages and has no `/config.json` any more: the front-end's runtime config comes from `public-urls`.
- **Rendered for everyone alike.** The server asks the app's GraphQL (`http://metaos`, inside the cluster) without a
  token, so a page is the same for every visitor, and caching it can't leak what's the team's. The team's part loads
  in the browser, after sign-in, with the token, as before. The API's `episode` and `person` queries answer anyone for
  a released episode and the people on it.
- **Caching.** Pages anyone may see say `Cache-Control: public, s-maxage=60, stale-while-revalidate=600`, which
  Cloudflare keeps them by, once a Cache Rule allows HTML; not Nitro too, whose swr served pages minutes old under it (`k8s/README.md`, one-time setup). A page that's
  over 30 s old loads its data again once it's shown. The team's pages (`/ideas`, `/sessions`, `/search`) say
  `no-store` and `noindex`, and render in the browser only.
- **Rollout.** One deploy brings both: the app stops serving pages as the front-end starts. For the seconds between
  the Ingress changing and the first `metaos-web` pod being ready, pages answer 503; later deploys roll as usual.
- **Verified locally** (the app on :8081, the front-end's dev server and its build): the test suites pass, also the new
  tests that anyone gets a released episode's and person's page and nothing else (`GraphQLTest`), and that the app
  serves no pages (`SecurityTest`); every public page's HTML has its content, title, description, picture and
  canonical address, an episode's and a person's their schema.org data; an unreleased episode and unknown pages are
  404s that the team still sees once signed in; the browser hydrates them without mismatches; the team's pages, client
  navigation, sign-in and live updates work as before; the build caches pages and its assets are immutable.
- **Not yet verified:** the images, the Ingress split and the Cloudflare rule in production, and real crawlers and
  link previews (Google's Rich Results Test, a link posted in Discord).

## ogrodje.si (OG-59)

MetaOS took over `ogrodje.si` from Netlify's old site, which `www.ogrodje.si` redirects to; the old site's paths it
doesn't have (`/epizode/...`, `/ljudje`, `/strategija`) answer 404, as any page it doesn't have. Keycloak stays at
`metaos-auth.ogrodje.si`. It went in two pull requests, as the switch shouldn't depend on which of the deploy and
Terraform's applies lands first:

1. **Both hosts.** The Ingresses take `ogrodje.si` beside `metaos.ogrodje.si`, tokens carry both hosts' `/mcp` and
   `/graphql` (Keycloak's `metaos_other_urls`) and the app takes both (`METAOS_OTHER_AUDIENCES`), `metaos-ui` signs in
   from both, and Cloudflare imports the apex's and www's records as Netlify had them. By hand, before the switch:
   `just infra gcp apply`, for the private bucket's CORS (uploads from `ogrodje.si`).
2. **The switch.** The apex points at the node (an A record, its address, so it changes in place rather than being
   deleted and made again), www too, behind a Single Redirect to the apex (`redirects.tf`), the pages' cache rule
   covers both hosts, `public-urls` and Keycloak's URLs become `ogrodje.si`'s with `metaos.ogrodje.si` as the other,
   and the monitors, the smoke test and the User-Agents follow. Before merging it:
   - `CLOUDFLARE_API_TOKEN` gets **Single Redirect: Edit** (in secretspec.toml's secrets, which CI reads too), or the apply fails;
   - Google's OAuth consent screen (project `ogrodje-metaos`, Branding) gets home page `https://ogrodje.si` and privacy
     policy `https://ogrodje.si/zasebnost`, and the app is published, not in Testing, so members can sign in with
     Google.

`metaos.ogrodje.si` kept working, whole, the same day only: then everything on it redirected to `ogrodje.si`'s home
page, whatever its path, `/mcp` and `/graphql` too (OG-60). Nothing's kept for the old address: the second host went
from Keycloak, the app, the Ingresses, CORS (`just infra gcp apply`) and the cache rule, and so did what let MetaOS be
at two hosts. MCP connectors added at `metaos.ogrodje.si` are added again at `https://ogrodje.si/mcp`; the team was
told so.

**Rolling back** to Netlify would be pointing DNS at it again (the apex's A record `75.2.60.5`, www's CNAME
`ogrodje.netlify.app`, which Netlify redirects itself), with MetaOS back at `metaos.ogrodje.si`: its redirect out,
and `public-urls`, Keycloak's URLs, the Ingresses and CORS back to it. Only while the Netlify site still has the
domain.

## Next steps

1. [x] **DNS.** Terraform's (`infra/cloudflare/dns.tf`): `ogrodje.si` and `metaos-auth.ogrodje.si` on the node,
   `ogrodje-one.ogrodje.si`, proxied; `www` redirects to `ogrodje.si`, and `metaos.ogrodje.si` to its home page.
2. [ ] **Secrets.** Add `PROD_METAOS_DB_PASSWORD`, `PROD_KEYCLOAK_DB_PASSWORD`, `PROD_KEYCLOAK_ADMIN_PASSWORD`
   (`openssl rand -hex 24` each), `DOCKER_REGISTRY_USERNAME` and
   `DOCKER_REGISTRY_PASSWORD` to `.envrc`, then run `./k8s/set_secrets.sh`.
3. [ ] **First deploy.** `just push deploy`, then realm `metaos`: `just keycloak adopt prod` and `just keycloak
   apply prod` ([infra/keycloak](infra/keycloak/README.md)).
4. [ ] **Keycloak.** At `https://metaos-auth.ogrodje.si/admin`, sign in as `admin`, create a permanent admin in the
   master realm, then delete the temporary bootstrap admin and the `dev` user. Add real users with verified emails;
   that's how a login's account is linked to a person by itself (otherwise, `link_account`).
5. [ ] **CI**, once the repo is on GitHub:
    - add the repo secrets `TS_OAUTH_CLIENT_ID`, `TS_OAUTH_SECRET`, `DOCKER_REGISTRY_USERNAME`,
      `DOCKER_REGISTRY_PASSWORD` and `KUBECONFIG` (base64 of the credential-less Tailscale operator kubeconfig, not
      `ogrodje-one-config`);
    - run `kubectl apply -f k8s/ci/deployer.yaml`;
    - in the Tailscale access policy, add `metaos-deployers` to the groups `tag:ci` impersonates on
      `tag:k8s-operator`, next to `bongbong-deployers`.
6. [ ] **Check it.** Run the commands in [`k8s/README.md`](k8s/README.md#checking-it), then
   `claude mcp add --transport http metaos https://ogrodje.si/mcp`.

## Weekly Discord event digest (OG-65)

The secrets have both webhooks: `PROD_DISCORD_EVENTS_TEST_WEBHOOK`, a test channel's, and `PROD_DISCORD_EVENTS_WEBHOOK`,
the live channel's, Goo's own (scope `dev` has only the test channel's, as `DISCORD_EVENTS_TEST_WEBHOOK`: with the live
one, every machine running MetaOS with Temporal would post the week). So `k8s/set_secrets.sh`, with a restart of the
MetaOS deployment, turns on the weekly post as well as the sample: do it on a weekday, outside the Sunday 19:00 to Monday
noon window. Then, in the project's Temporal namespace, start `EventsDigestWorkflow` on queue `metaos` with two JSON
arguments: the target Monday as an ISO date string and `true` for the test channel, with a unique workflow ID for each
sample. If the sample isn't right before Sunday, set `PROD_DISCORD_EVENTS_WEBHOOK` to nothing, run `k8s/set_secrets.sh`
again and restart: without it, there are no weekly starts.

The scheduler checks every five minutes from Sunday 19:00 to Monday noon, Ljubljana time. Both pods use the same
workflow ID for the week. If a send times out or its result is lost, the workflow waits. Query `pendingBatch` for its number. Check that batch in the
channel and signal `confirmBatch` with its one-based batch number and `true` if it arrived or `false` to resend.
The live workflow stops sending at the Monday cutoff.

A warning identifies the week and batch if Discord refuses its content. Later batches continue.
A refused webhook stops the run. A temporary event lookup failure retries until the live cutoff.
Only Kubernetes maps the production vault names to the application's webhook variables.

### Daily compact preview

With Temporal enabled and `DISCORD_EVENTS_TEST_WEBHOOK` set, MetaOS sends the current
Monday–Sunday list to the test channel on the first five-minute check at or after
09:00 Ljubljana time. Restarts and replicas share one workflow ID per local day
within the same Temporal namespace. The weekly live post, daily test post, and manual sample
use the same day headings and linked event list.

To try a branch locally:

1. In the project root, put the test channel webhook URL in the Git-ignored `.env`
   file as `DISCORD_EVENTS_TEST_WEBHOOK=your-webhook-url` (without quotes).
   Local `bootRun` reads this file at startup.
2. Run the branch against a local database containing events and the local Temporal
   server (`docker compose up -d temporal`, `TEMPORAL_ADDRESS=localhost:7233 ./gradlew bootRun`).
3. For an immediate preview, open [local Temporal](http://localhost:8233) and start
   `EventsDigestWorkflow` on queue `metaos` with a fresh workflow ID. Supply the
   desired Monday as a quoted ISO date and `true` as the second argument.

### The preview as Iva, with busy organisers' threads

Instead of the test webhook, Iva (below) can post the daily sample, in a test channel, `#dogodki-dev`, where an
organiser that has a lot on a week gets a thread of its own, so a week of Tehnološki park Ljubljana's workshops isn't
half the list (`DiscordEventsPreview.kt`). Only the sample: the weekly post stays the live channel's webhook, and the
Canvas's daily summary stays as it is.

- `DISCORD_EVENTS_PREVIEW_CHANNEL`, in `metaos-config` (`k8s/base/deployment-metaos.yaml`), as Iva's other channels:
  the test channel's ID, `#dogodki-dev`'s (`1435965585291739292`, where production's test webhook posted the sample
  before). Empty, the sample goes to the test webhook, as before. Only a private channel, whose @everyone may not view
  it: Iva posts nothing in one everyone sees, such as the live one, and the sample fails, saying so.
- `DISCORD_EVENTS_PREVIEW_ORGANISERS`, beside it: the organisations opted in, by their IDs, comma-separated; Tehnološki
  park Ljubljana's to begin with. With none, the sample is the same list as the webhook's, as Iva.
- In Discord, Iva needs the channel's View Channel, Read Message History, Send Messages, Embed Links, Create Public
  Threads and Send Messages in Threads: its role has them, but a private channel lets it in only by an override of its
  own (`#dogodki-dev` has one with all six since 2026-12-18). No token or bot of its own. Public channels such as
  `#📅-dogodki` need nothing more, and keep their category's permissions (synced).

An organiser opted in with four or more events in the week gets one thread in the channel, made from a message of Iva's
there ("Program: ...", which says what the thread is), and kept for every day and week after (`discord_preview_threads`,
V55). The sample says, a line a day, where and when, how many of its events are in the thread, linking to it. The thread
has a message a week, its programme: the week and how many, then by day, a line for each time and place with its events
under it, without the organiser's name on each. A change to that week's programme edits its message where it is (Discord
marks it edited), adds one where it's grown past a message and deletes what's left over, so each week is there once, as
it is now; an unchanged one isn't touched. Once an organiser's programme is in its thread, it stays there for the week
even with fewer events, and says so when none are left, so it doesn't come and go. A thread a week without a new
programme archived opens again; one whose first message someone deleted starts over, with a new message; a programme
message someone deleted is posted again, with those after it, in order. Where Iva can't make the thread or post in it
(Discord refuses, or doesn't answer), its events stay in the sample, as ever; a sample Iva can't post in the channel
itself fails, so check the channel before starting another by hand.

To try it: Iva (dev) in its test server (below), `DISCORD_EVENTS_PREVIEW_CHANNEL` and `_ORGANISERS` in `.envrc`, a
database with events and Temporal; start a sample as above, then another with a new workflow ID, and see that the same
thread is used and its programme left be; change one of the organiser's events, start another, and see its programme
edited; take Iva's Send Messages in Threads away there, and see every event stay in the sample; and look at it in
Discord's mobile app too.

## Discord: Iva (MetaOS's bot)

Iva is MetaOS in Ogrodje's Discord (CLAUDE.md, Discord). Nothing of it runs until its token is set; each part waits
for its own ID. Elysium, the factory's bot, is set up apart (infra/elysium/README.md, Elysium in Discord).

1. **The app.** In the [Developer Portal](https://discord.com/developers/applications), the application "Iva" (its
   icon Ogrodje's), apart from "Ogrodje MetaOS", the Discord sign-in's: a Discord user's ID is the same in every app,
   so Iva knows whoever signed in through that one. Installation: Guild Install only, Install Link None (before Public
   Bot off, which Discord refuses while it has its own link). Bot: Public Bot off; Privileged Gateway Intents: Server
   Members and Message Content on; Reset Token, straight into `secretspec set` (below). Its Application ID
   (`1579986580926500977`) and Public Key, as public as its invite link, are in `metaos-config`
   (`DISCORD_APPLICATION_ID`, `DISCORD_PUBLIC_KEY`): a new app is a change to them.
2. **Its secrets.**
   ```bash
   just keycloak apply prod                     # makes metaos-discord (infra/keycloak/realm/discord.tf)
   just infra gcp apply                         # makes the secrets below in Secret Manager
   secretspec set PROD_DISCORD_BOT_TOKEN
   just keycloak output prod -raw discord_client_secret | secretspec set PROD_METAOS_DISCORD_CLIENT_SECRET --from-file -
   secretspec set PROD_OPENROUTER_API_KEY       # optional: /ask's model; without it, OPENROUTER_API_KEY's
   k8s/set_secrets.sh                           # into metaos-secret
   ```
3. **Into the server.** Invite it (OAuth2 → URL Generator: scopes `bot` and `applications.commands`; permissions View
   Channels, Send Messages, Send Messages in Threads, Create Public Threads, Manage Threads, Read Message History,
   Embed Links, Add Reactions, Manage Roles) to guild `1012293225878392833`. Its role goes above the team's role.
4. **The channels**, made in Discord, their IDs (Developer Mode, Copy
   Channel ID) in `metaos-config` (`k8s/base/deployment-metaos.yaml`). The forum, the activity, the production and
   the team's channels show the team's data to whoever sees them: private, the team's role only (and Iva's):
   - `DISCORD_FORUM_CHANNEL`: a forum, the team's, for the episodes' posts (ideas).
   - `DISCORD_ACTIVITY_CHANNEL`: what the team did.
   - `DISCORD_PRODUCTION_CHANNEL`: what needs attention, each weekday at 8:00.
   - `DISCORD_TEAM_CHANNELS`: where Iva answers the team's commands for all to see, comma-separated.
   - `DISCORD_TEAM_ROLE`: the role Iva keeps in step with `metaos-user`; one Iva owns, as it takes it from whoever isn't
     staff, below Iva's. Production has none: its channels (`#ideje`, `#aktivnost`, `#produkcija`) are in `⚡ Staff`,
     which the role `Ogrodje` sees, a moderators' role above Iva's, given by hand.
5. **Deploy**, then point Discord at it: General Information → Interactions Endpoint URL
   `https://ogrodje.si/discord/interactions`. Discord checks it as it's saved (a ping, and one badly signed, which has
   to be refused), so MetaOS has to have the public key by then. As it starts, MetaOS declares the commands to the
   server; `/whoami` says whom Iva takes you for.

Development: an app of its own, "Iva (dev)", in a test server, its token and Keycloak client's secret in secretspec's
dev scope (`DISCORD_BOT_TOKEN`, and `METAOS_DISCORD_CLIENT_SECRET` from
`terraform -chdir=infra/keycloak/dev output -raw discord_client_secret`) and the rest in `.envrc`
(`DISCORD_APPLICATION_ID`, `DISCORD_PUBLIC_KEY`, `DISCORD_GUILD_ID`, the channels). Its Gateway and feed work from a laptop; its commands need a public address for the
Interactions Endpoint URL, e.g. a quick tunnel (`cloudflared tunnel --url http://localhost:8080`, then
`https://<its name>.trycloudflare.com/discord/interactions`); not a preview, which is behind Cloudflare Access. Never production's token outside production: two MetaOSes on one bot would both answer.

## Clipper

Clipper's worker (CLAUDE.md, "Clipper") is `deployment-clipper.yaml`: one pod in `metaos-prod`, on the platform nodes,
polling Temporal's queue `clipper`, image `clipper` (`docker/clipper.Dockerfile`), which CI tests, builds and rolls out
with the rest (`deploy.yml`'s matrix; `test.yml` runs `./gradlew -p clipper test`).

**Before its first deploy**, its PriorityClass: `just infra elysium/platform apply`
(`infra/elysium/platform/priority.tf`, `metaos-background`). Kubernetes makes no pod that names a PriorityClass it
hasn't got, so a deploy before it would wait out the rollout's five minutes on `clipper` and fail. It's cluster-wide, so Terraform's, applied by hand as the
rest of `elysium/platform`; `metaos-deployer` couldn't make it, and doesn't need to. Then the flag `clipper` in Unleash,
off in production until the team turns it on (the front-end's tab and pages wait for it).

What it's given, and why:

- **Ranked below everything else** (`metaos-background`, value −100, `preemptionPolicy: Never`): a pod without a
  PriorityClass is at 0, so when a node needs room for MetaOS, Postgres or a rollout, the scheduler evicts the render,
  and Temporal runs it again once there's room; Clipper never evicts anything itself.
- **Requests from the spike, firm limits**: 1 CPU and 2 GiB reserved (the platform nodes had 37% of their CPU and 55%
  of their memory requested on 2026-12-04), and 2 CPUs and 4 GiB at most, which a render can't pass: the one place in
  `k8s/base` with a CPU limit, as ffmpeg's encode would take every core it finds. The spike's numbers
  (clipper/README.md): a 60 s final in both formats peaked at 1.3 GiB natively, and takes a minute or two on 2 CPUs.
- **A render finishes across a deploy**: `terminationGracePeriodSeconds: 900`, with the worker's graceful shutdown
  waiting for its activity; the new pod starts polling meanwhile (`maxSurge: 1`), so the deploy doesn't wait for it, and
  MetaOS's slot `clipper` keeps a second render from starting. One cut off after that times out its heartbeat
  (2 minutes) and runs again on the new pod.
- **Scratch on an emptyDir** at `/scratch` (`CLIPPER_SCRATCH`), 20 GiB at most, gone with the pod; past it the pod is
  evicted, and the render runs again.
- **No secrets**: it reads the source and sends its renders through URLs MetaOS signs, so it holds no bucket key;
  Sentry's DSN comes from `metaos-config`, as the scrapers'.
- **Its NetworkPolicy**: out to the cluster's DNS (kube-dns), Temporal's 7233 and 443 on public addresses (Cloud Storage, Sentry), as the
  scrapers', IPv4 only; in, nothing but the kubelet's probes and, once Elysium has one, Prometheus on 8092.
- **One pod, no autoscaling** for now. If one isn't enough: KEDA, which scales a Deployment by a Temporal queue's
  backlog, from none while idle, at the cost of an operator to keep; or a node pool of its own, tainted as the
  factory's is (about $48 a month a node, as Vultr's autoscaler can't start an empty pool).

Checking it: `kubectl -n metaos-prod get pods -l app=clipper`, `just clipper-logs`, the `clipper` health check in
MetaOS's (`metaos_clipper_connected`: a worker polls the queue), and its workflows in Temporal's UI.
