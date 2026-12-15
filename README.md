# Ogrodje MetaOS

MetaOS is an autonomous, agentic framework for managing and operating media organisations.

MetaOS was designed for scaling, optimising and helping grow the [Ogrodje] organisation.

[![Protected by Fencer](https://app.fencer.dev/trust/QHXGa0gSjIX5WooGU5qw5ROisXeNsSga.svg)](https://app.fencer.dev/trust/QHXGa0gSjIX5WooGU5qw5ROisXeNsSga/)

## Architecture Overview

![MetaOS's architecture: the browser and MCP clients, Keycloak, MetaOS, Postgres and the outside services](architecture.png)

People use MetaOS through its web front-end or from an AI assistant over MCP. The front-end is a Nuxt server of its
own, which renders the pages anyone may see from MetaOS's API, so search engines and link previews get them whole, and
Cloudflare caches them; the browser then carries on as a single-page app. Both sign in with [Keycloak], and MetaOS
checks their tokens with Keycloak's keys. MetaOS keeps its data in Postgres, where every change is logged, and works
with Google Drive, Koofr and Dropbox as Ogrodje's bot account. As the bot, it also knows Ogrodje's YouTube channel: it
keeps what's on it, looking every hour, and sends an episode's video there from its bucket, in a workflow, always as a
private video, which a person publishes; and it fetches episodes' videos as they were uploaded from Google's export of
the channel (its Data Portability API), so clips can be cut from any released episode. It also lists Slovenia's tech, developer and startup events,
as the old ogrodje.si's Dogodki page did, which it gathers every hour from the pages of the organisations that hold
them (Meetup, Eventbrite, iCal, Luma, their websites) in a workflow, through the scrapers, a pod of its own that works
on it as Temporal's worker; they were [Goo](https://github.com/ogrodje/goo)'s. The front-end also serves them as a calendar that calendar apps subscribe to (`/dogodki.ics`). A weekly Temporal workflow sends the coming week's public events to Ogrodje's Discord through a channel webhook. In Ogrodje's Discord, MetaOS is also Iva, its bot, both ways: Discord sends it the commands people use there, signed, which it carries out as them, through its own MCP tools, and it tells the team's channels and forum what changed and takes the forum's messages as comments, through Discord's Gateway; and answers its /ask questions with an OpenRouter model, whose tools only read. The team also has an image model, Google's Nano Banana through OpenRouter, draft an episode's pictures from its guests' avatars, in a workflow, keeping the drafts in MetaOS's private bucket until one is picked and published as any picture is. Elysium, the factory's bot, is beside it, a Discord application of its own, which the bridge runs in the cluster: it holds Discord's Gateway and calls its REST API, so it needs no address of its own, and starts agents' tasks from the tasks forum and commands, keeps each task's thread up to date and sends notices. Postgres also
tells MetaOS what changed, which it passes on to the open pages, so they show it without being reloaded. Pictures everyone may see, like episodes'
thumbnails from Dropbox and people's avatars from Hygraph or anywhere on the web, MetaOS copies to its public bucket in
Google Cloud Storage, from which browsers load them at media.ogrodje.si, cached by Cloudflare; the team uploads an
episode's artwork, avatars and logos from their pages, and agents theirs over MCP, straight to MetaOS's private bucket,
and MetaOS publishes them from there. Its video and audio go there the
same way, and stay there, the team's only, with what ffprobe read of them. Ogrodje's Patreon MetaOS reaches through
patreon-gateway, a pod of its own beside it, which reads through Patreon's API and makes and changes drafts, with an
episode's audio or video from MetaOS's bucket, in Patreon's web app, signed in as the bot, in a headless Chromium in a
container of its own, as the activities of MetaOS's workflows, which it works on as Temporal's worker, one at a time,
trying again while Patreon turns it away; a person publishes them. Patreon's bot check turns away the cluster's
address, so that browser goes out through the pod's Tailscale container and nuc8, the tailnet's exit node, outside any
datacenter, whose address it lets through; the API and the uploads go straight to Patreon. What takes long, like transcribing an episode, MetaOS does in durable
workflows on Temporal, a server of its own in the cluster with its databases in the same Postgres and its UI the team's
only, behind Cloudflare Access; MetaOS's pods are its workers, and hear episodes with Google's Speech-to-Text or Soniox, a few at a time,
keeping each transcript in Postgres and the bucket; and fetch the previews of the posts that promote an episode, from
the pages they're on, anywhere on the web but the cluster's own addresses, copying their pictures to the public bucket.
Short clips of an episode, vertical for Shorts, Reels and TikTok and square for the feeds, are rendered by clipper, a
pod of its own beside them, ranked below the rest so that MetaOS comes first: Temporal's worker on a queue of its own,
which cuts an episode's video by its transcript's words, keeps whoever speaks on screen and captions them, with ffmpeg
and OpenCV, reading the video from the private bucket and sending the clips there, through URLs MetaOS signs; a
finished clip is one more of the episode's video files, which goes to YouTube as the others do.
Changes can ship turned off, behind feature flags in Unleash, a
server of its own beside them with its database in the same Postgres and its UI behind Cloudflare Access too: MetaOS reads them
with Unleash's SDK, and the front-end's server for the browser, which never gets a token; while Unleash is down, each
flag is as it was last, else its default. Everything runs on Elysium, Ogrodje's Kubernetes cluster at Vultr in
Amsterdam, behind Cloudflare, whose tunnel brings requests in to each Service with no ingress controller; its Postgres,
CloudNativePG's, is backed up to Cloud Storage. GitHub Actions tests and builds the images, pushes them to Vultr's
registry beside the cluster and deploys them, with the secrets from Google's Secret Manager. Beside MetaOS is Elysium's
factory, where agents work on the code in their Canvases, MetaOS's previews run, and a bridge makes Sentry's issues
Linear's and is Elysium in Discord.
Sentry, in its US region, gets the errors of MetaOS, patreon-gateway, the scrapers and clipper, and their warnings as
logs, from its SDK in each, one in twenty of MetaOS's requests as traces, with their queries and calls out from its agent, and
the pages' errors and traces, in the browser and the front-end's server, as one trace from the browser to MetaOS; it
checks every minute from outside that MetaOS answers, and mails the team when it doesn't. MetaOS, patreon-gateway,
Keycloak, Temporal and Unleash have Prometheus's metrics, which nothing scrapes until Elysium has a Prometheus.

The diagram is drawn in [`architecture.svg`](architecture.svg); `just architecture` renders `architecture.png` from it.

## Installing MCP

Claude Code (then `/mcp` → ogrodje → Authenticate):

```bash
claude mcp add --transport http --scope user ogrodje https://ogrodje.si/mcp
```

Claude, on claude.ai or in the desktop app: Settings → Connectors → Add custom connector, with
`https://ogrodje.si/mcp`, then Connect. Its phone apps use it once it's connected.

Codex (CLI, IDE extension and app; signs in right away, `codex mcp login ogrodje` signs in again):

```bash
codex mcp add ogrodje --url https://ogrodje.si/mcp
```

ChatGPT, on chatgpt.com in a browser: Plugins → Add → Add custom MCP server, with `https://ogrodje.si/mcp`,
OAuth and Dynamic Client Registration (DCR). The front-end's Usage page (`/usage`) has the steps for each.

## Development && Infrastructure notes

- This project uses [Nix] and [devenv] for dependency isolation and reproducability.
- The project is written in Kotlin and uses Spring Boot at its core.
- Services and infrastructure is deployed via Kubernetes ([`k8s`](./k8s))

## Authors

- [Oto Brglez](https://github.com/otobrglez)

[Ogrodje]: https://ogrodje.si
[Nix]: https://nixos.org/
[devenv]: https://devenv.sh/
[Keycloak]: https://www.keycloak.org/



