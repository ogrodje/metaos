# Elysium, the Vultr cluster

Elysium is the Kubernetes cluster (Vultr's VKE, Amsterdam) that MetaOS moves to from ogrodje-one, and where the
software factory runs: OpenHands' agents working on Ogrodje's code, with Claude and OpenAI models through their APIs.
It's about €210 a month, about two thirds of it the platform's (two nodes from 2026-12-01, three since 2026-12-23), the rest the factory's.

| Stack                   | What                                                                              | State             | Applied |
|-------------------------|-----------------------------------------------------------------------------------|-------------------|---------|
| [`cluster/`](cluster)   | VPC, the VKE cluster and its node pools (platform: three `vhp-4c-8gb-amd`, factory: `vc2-6c-16gb`, tainted), the registry `ams.vultrcr.com/ogrodje` | `elysium/cluster` | `just infra elysium/cluster <command>`, by hand only |
| [`factory/`](factory)   | Namespace `factory`: Agent Canvas, LiteLLM, the NetworkPolicies between them      | `elysium/factory` | `just infra elysium/factory <command>`, by hand |
| [`platform/`](platform) | What MetaOS and the other apps share: Postgres, the CloudNativePG operator and `pg/main-cluster`, its roles, databases and backups (below); PriorityClass `metaos-background`, below the default, for work that can wait (Clipper's renders, `priority.tf`). Still to come: the Tailscale operator, Prometheus, Sysbox | `elysium/platform` | `just infra elysium/platform <command>`, by hand only |
| [`tunnel/`](tunnel)     | The way in for `ogrodje.si`: Cloudflare Tunnel `elysium-ogrodje-si` of ogrodje.si's account and its `cloudflared` (below). Apart, as its Cloudflare token expires | `elysium/tunnel` | `just infra elysium/tunnel <command>`, by hand only |

None of these are CI's. Their states hold what opens the cluster to an admin, so CI's service account can't read
anything under `elysium/` in the states' bucket (`../gcp/ci.tf`). They sign in with `VULTR_API_KEY` (secretspec.toml),
and `factory` reaches the cluster with the admin kubeconfig Vultr gives for it.

## How the stacks find each other

By names, not by reading each other's state: `factory` finds the cluster by its label, `elysium`. The names other
stacks may rely on:

| Name                                        | What |
|---------------------------------------------|------|
| `elysium`                                   | The VKE cluster's label |
| `ogrodje.si/pool`: `platform`, `factory`    | The nodes' label; `factory` is also a `NoSchedule` taint with that key |
| `ams.vultrcr.com/ogrodje`                   | The registry |
| `main-cluster-rw.pg.svc.cluster.local:5432` | Postgres' primary (`-ro`, `-r`: the replicas), as on ogrodje-one |
| `elysium-ogrodje-si`                        | The tunnel of ogrodje.si's Cloudflare account that its names come in through (`tunnel_cname`) |
| `litellm.factory.svc.cluster.local:4000`    | LiteLLM, for what's in namespace `factory` only (NetworkPolicy `litellm`) |
| `agent.ogrodje.dev`, `agent-<name>.ogrodje.dev` | The team's Canvas and each person's, behind Access (Cloudflare account of ogrodje.dev, tunnel `elysium-factory`) |
| `hooks.ogrodje.dev/linear/webhook`, `/github/webhook` | The bridge, for the Linear app Elysium's webhook and ogrodje's GitHub org webhook |
| `metaos-temporal.ogrodje.dev`, `metaos-unleash.ogrodje.dev` | MetaOS's Temporal's and Unleash's UIs, behind Access for the team (tunnel `elysium-factory`) |

## The first time

1. CI's way into the states stops at `elysium/`: `just infra gcp apply`, before any of Elysium's states exist.
2. A Vultr API key (Account → API), its access control allowing your address, in secretspec.toml's secrets:
   `secretspec set VULTR_API_KEY`.
3. `just infra elysium/cluster apply`. The cluster takes over 20 minutes, longer than the provider waits for it (20
   minutes, which can't be changed): the apply then fails with "context deadline exceeded" and marks the cluster
   tainted. Don't apply again while it is, as that replaces the cluster: wait for Vultr's console to show it running,
   then `terraform untaint vultr_kubernetes.elysium` in `cluster/` and apply again, which makes the factory's pool.
   Then `just elysium-kubeconfig`.
4. A key of an Anthropic workspace of the factory's own, with a spend limit, and optionally an OpenAI project's, with
   a budget: `secretspec set PROD_ANTHROPIC_API_KEY` (and `PROD_OPENAI_API_KEY`). Ours: workspace "Elysium factory".
5. In the Cloudflare account that has ogrodje.dev, with Zero Trust set up (team `ogrodje-dev`): an account token,
   `ELYSIUM_CLOUDFLARE_API_TOKEN`, with Cloudflare One Connector: cloudflared Edit, Access: Apps Edit, Access:
   Policies Edit, Access: Organizations, Identity Providers, and Groups Read, and, on ogrodje.dev, DNS Edit and Zone
   Read. And who may use the factory: `secretspec set FACTORY_USERS`
   (`{"<name>": {"email": "<email>", "github": "<login>"}, ...}`). The org webhook (`factory/github.tf`) is applied
   as you, with gh's token, which needs `admin:org_hook` (`gh auth refresh -h github.com -s admin:org_hook`).
6. Elysium in GitHub and in Linear (below): `ELYSIUM_GITHUB_TOKEN`, `ELYSIUM_LINEAR_CLIENT_SECRET`, and the Linear
   app's webhook (`https://hooks.ogrodje.dev/linear/webhook`, agent session events) with its signing secret,
   `ELYSIUM_LINEAR_WEBHOOK_SECRET`.
7. `just infra elysium/factory apply`, `infra/elysium/factory/set_secrets.sh`, then `just canvas-settings`, which gives
   every Canvas its LLMs (Claude's and OpenAI's latest, through LiteLLM, streamed, a profile each, `LLMS` in
   `elysium/canvas-settings/settings.ts`; Claude Sonnet 5.5 active where none is), its agent profile (up to 4 tool calls of a step
   at once, e.g. terminal commands, each in a tmux pane of its own), GitHub and Linear. Settings changed in Canvas'
   own UI since, it puts back.

## Postgres: `main-cluster`

One CloudNativePG cluster, `pg/main-cluster` ([`platform/postgres.tf`](platform/postgres.tf)), that MetaOS' apps
share, as on ogrodje-one and by the same name, so they connect to `main-cluster-rw.pg.svc.cluster.local` there as
here. PostgreSQL 18, two instances (`postgres_instances`), a primary and a replica, on the platform node, each on a
10 GiB volume of Vultr's NVMe block storage (`postgres_storage_size`; `-retain`, so a volume outlives its PVC). The
operator is Helm release `cnpg` in `cnpg-system` (chart 0.29.2, operator 1.30.2); a change that restarts the
instances promotes the replica first (`primaryUpdateMethod: switchover`).

Unlike ogrodje-one's, its roles and databases are Terraform's: CNPG's managed roles in the `Cluster` and a `Database`
each, as `postgres_roles` lists them, each role owning its databases, as `k8s/set_secrets.sh` made them there:

| Role | Databases |
|---|---|
| `metaos` | `metaos` (also the cluster's bootstrap database, rather than CNPG's `app`) |
| `metaos_keycloak` | `metaos_keycloak` |
| `metaos_temporal` | `metaos_temporal`, `metaos_temporal_visibility` |
| `metaos_unleash` | `metaos_unleash` |

A role's password is its Secret's, `role-<name>` in `pg` (`kubernetes.io/basic-auth`, `cnpg.io/reload`), which
[`platform/set_secrets.sh`](platform/set_secrets.sh) makes from the same secrets as ogrodje-one's
(`PROD_*_DB_PASSWORD`), so the apps' own secrets don't change; run it again after one changes, and CNPG sets it. A
database removed from the list stays in Postgres (`databaseReclaimPolicy: retain`): dropping one is `ensure = "absent"`
first.

A new app's database: a role and its databases in `postgres_roles`, its password in secretspec.toml and a line in
`set_secrets.sh`, which is run before the apply.

The first time, the operators come before the cluster, as Terraform plans a `Cluster` or an `ObjectStore` only once
its CRD is there, and the secrets between them, as the bootstrap reads `role-metaos` (with the backups' bucket and its
key there first: `just infra gcp apply`, `just pg-backups-key`):

```bash
just infra elysium/platform apply -target=kubernetes_namespace_v1.pg -target=helm_release.cnpg \
  -target=helm_release.cert_manager -target=helm_release.barman_cloud
infra/elysium/platform/set_secrets.sh
just infra elysium/platform apply
```

As `postgres`, through the primary's pod (no superuser from outside):

```bash
KUBECONFIG=~/.kube/elysium kubectl exec -it -n pg -c postgres \
  $(KUBECONFIG=~/.kube/elysium kubectl get pod -n pg -l cnpg.io/cluster=main-cluster,cnpg.io/instanceRole=primary -o name) \
  -- psql -U postgres
```

### Backups

[`platform/backups.tf`](platform/backups.tf): CNPG's Barman Cloud plugin (Helm release `barman-cloud` beside the
operator, plugin v0.16.0, with cert-manager for the certificates they talk over) archives the WAL as it's written and
makes a base backup every night at 02:00 UTC (`ScheduledBackup` `main-cluster-nightly`), into
`gs://ogrodje-metaos-pg-backups/elysium`: Cloud Storage in Frankfurt (`../gcp/backups.tf`), off Vultr, so losing the
cluster, its volumes or the Vultr account doesn't lose them too. Any moment of the last 30 days can be recovered
(`retentionPolicy`); a file deleted, past retention or by anyone with the key, is kept 30 days more (the bucket's soft
delete). The plugin writes with service account `metaos-pg-backups`, which may use that bucket's files and nothing
else; its key is `ELYSIUM_PG_BACKUPS_KEY` (`just pg-backups-key`, never Terraform's), the Secret `backups-gcs`
(`set_secrets.sh`).

ogrodje-one's were SQL dumps by hand. Not yet: metrics, until Prometheus is here.

**Restoring** is a new cluster, made from the store (tried on 2026-12-01: a row written after the base backup came back
from the WAL). Beside main-cluster, by `kubectl apply` rather than Terraform, as one to look into and throw away:

```yaml
apiVersion: postgresql.cnpg.io/v1
kind: Cluster
metadata: { name: restore-test, namespace: pg }
spec:
  instances: 1
  imageName: ghcr.io/cloudnative-pg/postgresql:18.7-system-trixie   # postgres.tf's
  storage: { size: 10Gi, storageClass: vultr-block-storage }        # deleted with it
  affinity: { nodeSelector: { ogrodje.si/pool: platform } }
  bootstrap:
    recovery:
      source: origin
      # recoveryTarget: { targetTime: "2026-12-01 11:42:30+00" }    # a moment, else the latest
  externalClusters:
    - name: origin
      plugin:
        name: barman-cloud.cloudnative-pg.io
        parameters: { barmanObjectName: main-cluster-backups, serverName: main-cluster }
```

It has no `plugins`, so it archives nothing, and never into main-cluster's backups. To replace main-cluster with one,
it's postgres.tf's own cluster with that `bootstrap` (the volumes and the cluster made again), and its backups under a
`serverName` of their own in the store's `plugins` parameters, as a recovered cluster's WAL mustn't go where the old
one's is.

## Ingress: the tunnel, no controller

`ogrodje.si` and `metaos-auth.ogrodje.si` come in through a Cloudflare Tunnel, `elysium-ogrodje-si`
(`40a5e91a-45fb-4280-9e8a-70784be1e61b`, [`tunnel/tunnel.tf`](tunnel/tunnel.tf)), of ogrodje.si's Cloudflare account.
Two `cloudflared` in namespace `tunnel`, one on each platform node, dial out to Cloudflare, so nothing on the cluster is published, and send each
request straight to its Service, routed as ogrodje-one's Ingresses route (`k8s/base`):

| Name, path | Service in `metaos-prod` |
|---|---|
| `ogrodje.si` `/graphql`, `/events`, `/mcp`, `/.well-known`, `/koofr`, `/dropbox` (and under them), `/livez`, `/readyz` | `metaos:80` |
| `ogrodje.si`, the rest | `metaos-web:80` |
| `metaos-auth.ogrodje.si` | `keycloak:80` |

No ingress controller: ingress-nginx is retired since March 2026 (no fixes, security ones neither), and three routes
that seldom change don't need another; cloudflared passes event streams on as they're written (`/events`, MCP's), and
Cloudflare's own 100 s limit on a silent one is what the heartbeats are for. A path MetaOS starts to serve on its own is
a route in `tunnel.tf` too, beside its Ingress, while ogrodje-one has one. Cloudflare terminates TLS, as it does now.

The names go through it once their DNS records are the tunnel's, proxied CNAMEs to `tunnel_cname` (`just infra
elysium/tunnel output tunnel_cname`), in `../cloudflare/dns.tf`: the cutover, in seconds, and back as quickly. Until
then it routes nothing. `ogrodje.si`'s record is an A record now, and a record that changes its type is made again.

**Its token.** The account is its owner's, where MetaOS' people have the zone's roles only, which can't make tunnels, so
the token is the owner's: a user token with Cloudflare One Connector: cloudflared Edit alone,
`ELYSIUM_TUNNEL_CLOUDFLARE_API_TOKEN`, which **expires on 2027-03-01** (90 days, the account's policy; ask its owner for a new one before then). Terraform makes and changes the tunnel and its
routes with it; `cloudflared` runs with the tunnel's own credential, which doesn't expire, so the tunnel runs on without
the token, and only changes to it, a plan of this stack too, wait for a new one. That's why the tunnel is a stack of its
own, and not `platform`'s.

**Checked** (2026-12-01): Cloudflare has it healthy, 8 connections from the two pods; `cloudflared tunnel ingress rule`
sends each path where the Ingresses do (`/graphql` and under it to MetaOS, `/graphqlx` to the pages, `/livez` exactly).
Its pods set `runAsNonRoot` on the container as well as the pod: the provider writes the container's as `false` unless
it's set, which `restricted` refuses (the factory's `cloudflared` runs only as its namespace is `baseline`).

## Images: Vultr's registry

Elysium's images are in **`ams.vultrcr.com/ogrodje`**, Vultr's registry beside the cluster (`cluster/registry.tf`,
private, the free plan's 10 GB; 20 GB is $5 a month). **CI pushes them**, as it does to the tailnet's registry:

- **MetaOS'** (`metaos`, `metaos-web`, `keycloak`, `patreon-gateway`, `scrapers`, `clipper`): `deploy.yml` pushes each to both
  registries with the same tags. Production still pulls from the tailnet's until MetaOS moves here.
- **Elysium's Canvas** (`elysium-canvas`, `elysium/canvas/Dockerfile`: Canvas with MetaOS' development tools):
  `elysium.yml`, when its Dockerfile changes on master or an `elysium/` branch, tagged `<Canvas' version>-<the
  Dockerfile's hash>`; `just canvas-image` says the tag, which goes into the factory's `canvas_image`.

CI pushes with a login that doesn't run out, `VULTR_REGISTRY_USERNAME`/`VULTR_REGISTRY_PASSWORD` (Secret Manager,
secretspec's scope `registry`); the factory's pods pull with a read-only one, the secret `vultr-registry`, which
`factory/set_secrets.sh` makes once. For pushing from a laptop, `just registry-login` logs Docker in for an hour.
Each login is a new one Vultr makes from `VULTR_API_KEY`; they last as long as the registry.

**Each repository keeps its two latest images**, the two pushed last, tagged or not: Vultr's retention, which runs daily
and deletes the rest, as MetaOS' deploys filled the 10 GB in three weeks (2026-12-21: a push of the Canvas was refused
at 9.9 GB). It's Vultr's API's, as its Terraform provider has none of it: `just registry-retention` sets it as the
justfile says, changing nothing when it is so, and `just registry-retention dry-run` asks for a run that deletes
nothing. So:

- **MetaOS** can go back one deploy (its images are by digest, `deploy.yml`), not further.
- **The Canvas** keeps the image the factory runs only until two newer ones are pushed: apply the factory
  (`canvas_image`) after each new Canvas image, before the next is built, or the one it runs is deleted and a Canvas
  that restarts can't pull it.
- **Fencer** scans each repository's `latest` (`just fencer-registry-login`), which is always among the two.

## Moving MetaOS here: `k8s/elysium`

MetaOS runs here as it does on ogrodje-one, from [`k8s/elysium`](../../k8s/elysium/kustomization.yaml): `k8s/base`
with what's Elysium's own. Its images are from Vultr's registry, by digest. It has no Ingresses, as the tunnel goes to
the Services, and no ServiceMonitors, as there's no Prometheus yet. It runs on the platform pool's nodes, MetaOS's and
the front-end's two pods one on each, with requests as production uses them, under Pod Security's `restricted`.
patreon-gateway's volume is Vultr's block storage, 10 GB (VKE's least), kept when the claim goes. Its namespace,
Services and secrets have production's names, and Postgres is at the same address with the same roles and passwords,
so neither the tunnel's routes (`metaos.metaos-prod`, ...) nor the Deployments change for it. `k8s/set_secrets.sh`
works here too: it leaves the roles and databases to `main-cluster` and makes the pull secret `vultr-registry`.

**The rehearsal**: a copy of production that changes nothing outside it, to see it run here before anything moves.

1. `k8s/set_secrets.sh --bare`, with Elysium's kubeconfig: the databases' passwords, Keycloak's and Unleash's, and
   Cloud Storage's key, for the pictures. None of the integrations' (Google's bot account, Koofr, Dropbox, Soniox,
   Discord, Patreon), so it posts nothing and refreshes no one's tokens.
2. `k8s/elysium/copy_databases.sh --live metaos metaos_keycloak metaos_unleash`: production's data as it is now, seconds
   for its 80 MB. Not Temporal's: its schedules and workflows would run here too, so it starts empty.
3. `just deploy elysium`.
4. From inside, as nothing on the internet reaches it yet: `kubectl -n metaos-prod port-forward svc/metaos-web 3000:80`
   for the pages at http://localhost:3000 (signing in won't work: Keycloak's redirect URIs are ogrodje.si's), and
   `kubectl -n metaos-prod port-forward deploy/metaos 9090` for `curl localhost:9090/actuator/health`.
5. Then `kubectl -n metaos-prod scale deployment --all --replicas=0` until the cutover. Running, it would gather the
   events every hour into its copy, and copy distributions' previews to the public bucket as production does.

Rehearsed on 2026-12-02: the three copied in 44 s, every table's rows as on ogrodje-one; it answered GraphQL as
production did, rendered its pages, and had Cloud Storage, Temporal, Unleash and the live updates; patreon-gateway
started without its secrets, its volume made and bound, signed in nowhere. What it found, since fixed: kubectl exec
over the tailnet cut a dump short once pg_dump ended (`copy_databases.sh` now reads it to its size), and Temporal
listened on the pods' IPv6 address alone, where nothing asked it (`BIND_ON_IP` in `k8s/elysium`).

**The cutover**, on 2026-12-02, 11:04 to 11:18 UTC, 14 minutes without MetaOS:

1. `deploy.yml` disabled (`gh workflow disable deploy.yml`), as a push to `master` would have deployed to ogrodje-one
   again, against its old databases, with patreon-gateway's tokens beside Elysium's.
2. MetaOS on ogrodje-one scaled to none, nothing deleted.
3. `copy_databases.sh` for all five, without `--live`: every table's rows the same (3½ minutes).
4. patreon-gateway's volume copied, by a pod on each side mounting it (busybox, as its user 1001): a tar, checked by its
   SHA-256 on both.
5. `k8s/set_secrets.sh` without `--bare`, then `just deploy elysium`: all up in two minutes, every integration connected.
6. `infra/cloudflare` (#156): `ogrodje.si` (an A record, deleted and made again as a CNAME), `metaos-auth`, `www` and
   `metaos.ogrodje.si` to the tunnel. Cloudflare's edge took two minutes to send everything here; meanwhile some
   requests still went to ogrodje-one's ingress, which answered 503.
7. `deploy.yml` deploys here (`just elysium-deploy-credentials`, then `gh workflow enable deploy.yml`).

ogrodje-one was shut down the same day, and with it the tailnet's registry, which CI no longer pushes to: there's no
going back to it. What keeps MetaOS's data now is `main-cluster`'s backups (Backups, above), and the images are
Vultr's registry's.

## CI: the factory from GitHub Actions

`infra/elysium/factory` is applied by **`.github/workflows/elysium-factory.yml`**: a pull request that changes it (or
the bridge, the previews' manager or the settings' job, which it runs from ConfigMaps) plans it, its merge into master
applies it and gives the Canvases their settings again. `elysium/cluster` stays by hand.

Every job of it runs in GitHub's environment **`elysium`**, which has no required reviewers since 2026-12-01: a job runs
at once, a plan the change's own Terraform with the factory's credentials, so whoever pushes a branch, `elysium-og` too,
may run it. Required reviewers there (`"reviewers":[{"type":"User","id":<your id>}]` in the command below) put a person
in between again. Only such a job gets the state, as `elysium-terraform-ci` (`infra/gcp/ci.tf`, by the environment's subject, so not a
pull request's own workflow), and secretspec's scope `elysium` from Secret Manager. The run's summary lists what changes, by
address, never the plan: the repository is public. The environment isn't Terraform's, or the pipeline could change its own
rules; once, by hand:

```sh
gh api -X PUT repos/ogrodje/metaos/environments/elysium --input - <<<'{"reviewers":[]}'
just infra gcp apply                          # elysium-terraform-ci
secretspec set ELYSIUM_TERRAFORM_GITHUB_TOKEN # an owner's fine-grained token, ogrodje, Webhooks read/write only
```

CI reaches the cluster as the service account `elysium-terraform` (`just elysium-ci-credentials`, `ELYSIUM_KUBE_*`),
not with Vultr's kubeconfig, and Cloudflare with a token of its own (`ELYSIUM_CI_CLOUDFLARE_API_TOKEN`, the same
permissions as `ELYSIUM_CLOUDFLARE_API_TOKEN`): Vultr's API key and the Cloudflare token people use only work from their
owners' addresses, and a runner's address is anyone's. `ELYSIUM_TERRAFORM_GITHUB_TOKEN` is for `github.tf`'s org
webhook only. By hand, `just infra elysium/factory` still
works as before, with gh's token.

The Canvases' settings (`canvas_settings.tf`, `elysium/canvas-settings`) are a **CronJob, weekly**, from what the
cluster has already, so Linear's 30-day token never runs out; `just canvas-settings` runs it at once.

## The factory

Agent Canvas is OpenHands' single-tenant app (MIT): its UI, agent-server and automations in one pod, every agent of it
in that pod and on its one volume, with no users of its own. So there's one for the team, and, when it's worth the
memory, one of each person's own (`personal_canvases`, off for now: `factory/variables.tf`).

### Team and personal Canvases

**For now there's only the team's**, at https://agent.ogrodje.dev, for everyone in `FACTORY_USERS`, Linear's and
GitHub's requests too: one Canvas leaves the factory node to the agents' builds (up to 12 GiB of memory). Its storage:

- **its volume**, Vultr NVMe block storage (`team_volume_size`, 50 GiB): settings, conversations, the agents'
  checkouts (`~/.openhands/agent-canvas/workspaces`). It lasts, and grows in place with a bigger size (never shrinks):
  Terraform has it itself, not the StatefulSet's template, for that;
- **the node's own disk** for the build tools' caches (`~/.gradle`, `~/.m2`, `~/.npm`, up to 100 GiB): free and fast,
  emptied when the pod restarts, after which the next build fills them again.

With `personal_canvases` on (`-var personal_canvases=true`, or its default changed), each person also gets their own,
as follows, and the team's becomes nobody's for Linear, GitHub and Discord, whose requests then run in the asker's.

| | The team's, **https://agent.ogrodje.dev** | A person's, **https://agent-&lt;name&gt;.ogrodje.dev** |
|---|---|---|
| Who gets in | everyone in `FACTORY_USERS` | only them |
| Conversations | everyone's to see and continue | their own |
| MCP servers | service identities only: GitHub and Linear as Elysium, MetaOS' and Sentry's through the bridge, Fencer's | the same, and their own accounts, which they connect themselves: e.g. MetaOS' (`https://ogrodje.si/mcp`), signed in as them |
| Automations | the team's | their own |
| Linear | — | the sessions they start (below) |

A Canvas' settings, MCP servers, secrets, conversations and automations are its own, on its own volume
(`factory/canvas/`): a browser adds each Canvas its person may open as a backend, and switches between them. Files
aren't shared between Canvases: the shared workspace is GitHub, where they all clone, branch and open pull requests.

Who gets in is decided twice: **Cloudflare Access** lets in only the Canvas' people (`FACTORY_USERS`, a secret,
not this public repository), signing in with a code Cloudflare emails them (`factory/access.tf`'s One-time PIN), or
their Cloudflare account if they're a member of ogrodje.dev's, for 24 hours at a time; and only cloudflared, which checks Access' token too, and the Linear bridge reach a Canvas (NetworkPolicy
`canvas`). So Canvas puts its session key, which Terraform makes (`canvas-<name>-session`), into its own page:
nobody types it.

Adding someone: their entry in `FACTORY_USERS`, then `just infra elysium/factory apply` and `just canvas-settings`;
their MCP accounts they connect in their Canvas. Taking someone out: the same without them, which deletes their
Canvas but not its volume (`home-canvas-<name>-0`, kept until deleted by hand). Each Canvas takes about 1.6 GiB idle
of the factory node's 15, and up to 6 (the team's 8) while building.

`just canvas [name]` port-forwards a Canvas, e.g. when Access is down.

### Memory

A Canvas' agents remember what they learned, across conversations: a memory a file, on its volume, so the team's is
everyone's who works in it (a person's Canvas would have its own). OpenHands loads user skills from
`~/.openhands/skills/` into every new conversation, those without triggers whole, which `canvas-settings` uses:

- **`agent-memory.md`**, how to read and save memories (`elysium/canvas-settings/agent-memory.md`): written again on
  each run, so it's changed in the repository, not in the Canvas. It replaces OpenHands' own skill of that name, which
  kept memory in a repository's AGENTS.md;
- **`agent-memory-index.md`**, a line a memory: made once, empty, then the agents' to keep;
- **`~/.openhands/memory/<name>.md`**, the memories, read when the index says they bear on a task.

The memories aren't versioned, nor anywhere but the volume: deleting `home-canvas-0` deletes them. A new memory is in
the next conversation, not in one already running. To see or change them, ask an agent, or `kubectl exec` into the
Canvas (`ls ~/.openhands/memory`).

### Automations

A Canvas' automations (Automate) are OpenHands' own, beta: on a schedule or an event, a prompt that runs as a
conversation of its own, with the Canvas' LLM, MCP servers and secrets, or a script. They're the Canvas', on its volume,
made in its pages, not here; what one needs from the cluster is a secret `canvas-settings` gives the Canvases.

- **Daily event summary**, the team's, every day at 08:00 (Europe/Berlin, Ljubljana's time): the agent reads today's
  events through `metaos`' `list_events`, writes a few lines about them in Slovenian, and posts them to
  `DISCORD_EVENTS_DAILY_WEBHOOK`, the Discord test channel's, with mentions off; a day without events, nothing. The
  webhook is `DISCORD_EVENTS_TEST_WEBHOOK` from Secret Manager, which `set_secrets.sh` puts into `canvas-secrets`, read
  by the settings' job alone; emptied there, the next `just canvas-settings` takes it out of the Canvases, and the
  summary stops posting. Its agent holds what every Canvas agent does (`GITHUB_TOKEN`, MetaOS' staff tools) while it
  reads the organisers' own text; only its prompt keeps it to reading and posting, so it posts to the test channel only.
  MetaOS' own weekly digest and daily list are DEPLOY.md's (OG-65).

### Previews

MetaOS as an agent built it, at **`https://preview-N.ogrodje.dev`**, behind Access for the team (`factory/previews.tf`,
CLAUDE.md's Previews for how agents use them). What nuc8's tailnet previews were, here:

- **`preview/preview.sh up`** builds the boot jar and `fe/.output` where the agent works and uploads them, with
  `preview/seed.sql`, to the **previews' manager** (`elysium/previews/manager.ts`), which puts them into the agent's
  slot, or a free one, and starts its pod: the jar and the front-end on production's images, with a Postgres of its
  own, seeded once MetaOS has made its schema. In a Canvas, its secrets `PREVIEWS_URL` and `PREVIEWS_TOKEN` (set by
  `canvas-settings`) say where the manager is; on a laptop, Elysium's kubeconfig reaches it through a port-forward.
- **Done is cleared**: `preview down`, the branch's pull request merged or closed (the GitHub webhook's
  `pull_request`, which the bridge passes on), or a day nobody updated it. The pod stops; its build and database go.
- **Sign-in** is `dev` / `dev`, through the previews' own Keycloak (stock Keycloak, its data a file; realm `metaos`
  from `infra/keycloak/preview`, `just keycloak adopt|apply preview` through a port-forward). cloudflared passes each
  slot's `/auth/realms/metaos` and `/auth/resources` to it, never its console, so its tokens carry the slot's issuer.
- **Kept apart**: namespace `previews`, restricted, below the agents in priority and in a quota; the slots reach
  Keycloak's keys and Google's Cloud Storage (the dev buckets, `previews-storage` from `set_secrets.sh`), nothing else;
  only cloudflared and the Canvases reach them. The manager may only scale the slots' Deployments and read their pods.
- **Two slots** (`preview_slots`), each up to 2.25 GiB; a third is that and its address in `infra/keycloak/preview` and
  the dev buckets' CORS (`infra/gcp`).

### Elysium in GitHub and Linear

The agents are **Elysium** wherever they act, not whoever started them:

- **GitHub: the account `elysium-og`** (Elysium), a member of `ogrodje` in team `elysium`, which has Write on every
  repository: push, open pull requests, edit workflows. Not Admin, so its pull requests into MetaOS' `master` need a
  person's approval before they're merged (the ruleset `master: reviewed`). Its fine-grained token
  (`ELYSIUM_GITHUB_TOKEN`: all of ogrodje, contents, pull requests, issues, workflows and actions read/write, a year) is
  Canvas' `GITHUB_TOKEN`, and commits carry `GIT_AUTHOR_*`/`GIT_COMMITTER_*` of Elysium with elysium-og's noreply
  address. A new repository needs adding to the team. Not a GitHub App: Canvas gives a conversation its token for its
  whole run, and an App's last an hour.
- **Linear: the app "Elysium"** (Settings > API, private to workspace ogrodje, client credentials on), installed as an
  Agent: its tokens, client credentials, are asked for with `app:assignable` and `app:mentionable` as well as `read`
  and `write`, and those scopes are its install, so it's its own user, which can be @mentioned and delegated issues, with
  no seat. Its token (client credentials, 30 days) is minted from `ELYSIUM_LINEAR_CLIENT_SECRET`.
- **MetaOS: Keycloak's client `elysium`** (`infra/keycloak/realm/elysium.tf`), a service account that's staff, as
  MetaOS' own agents' `metaos-agents` is: its tokens get `mcp:tools`, and what it changes is in MetaOS' history as
  `elysium` (its tokens' `preferred_username`, which Keycloak would make `service-account-elysium`). Canvas signs in to an MCP server only with a person's OAuth, in their browser, so the bridge
  does it instead: Canvas' `metaos` server is the bridge's `/mcp/metaos`, inside the cluster only (NetworkPolicy lets
  only the Canvases reach it, the tunnel doesn't route it), which passes each request on to `https://ogrodje.si/mcp`
  with a client-credentials token it renews before it runs out. No agent holds a MetaOS credential, and none runs out
  under a long conversation. Its secret is `ELYSIUM_METAOS_CLIENT_SECRET`; without it the route is off.
- **Sentry: the personal token "Elysium Canvas MCP"** of the Sentry organization `ogrodje`'s owner (User Settings >
  Personal Tokens): Issue & Event read and write (triage: resolve, assign, comment), Project, Team, Organization,
  Member and Alerts read, so the agents act in Sentry as its owner (the free plan has one user). Not an organization
  token (`sntrys_`), which is for CI only and which Sentry refused everything else. An internal integration, "Elysium
  Canvas MCP" (Custom Integrations), was made too, but its token was never tried. Sentry's hosted MCP server takes
  such a token as `Authorization: Sentry-Bearer ...`
  (`Bearer` is its OAuth's), which Canvas can't send, so the bridge does, as for MetaOS: Canvas' `sentry` server is the
  bridge's `/mcp/sentry`, passed on to `https://mcp.sentry.dev/mcp/ogrodje?disable-skills=project-management`, all of
  the organization's tools except those that manage projects and teams. Its token, which doesn't run out, is
  `ELYSIUM_SENTRY_TOKEN`; without it the route is off.
- **Fencer: the service account "Elysium"** (https://app.fencer.dev, Settings > Service Accounts, with Enable MCP
  access, which is off by default), bound to its organization: Fencer's hosted MCP server,
  `https://app.fencer.dev/mcp/`, which only reads (vulnerabilities, their assets, the Terraform to fix a cloud
  finding). It takes the token as a plain `Authorization: Bearer fcr_...`, which Canvas sends itself, as GitHub's, so
  not through the bridge: the token is in each Canvas' MCP settings, never an agent's secret. Its token is
  `ELYSIUM_FENCER_TOKEN` (canvas-secrets); without it no Canvas gets the server. Choose no expiration when you make
  it, or make a new one before it runs out.
- **In Canvas**, all five as MCP servers (GitHub's and Linear's hosted ones, `github` and `linear`, `metaos`,
  `sentry` and `fencer`) and
  the secrets above, set through Canvas' API by the CronJob `canvas-settings` (`factory/canvas_settings.tf`,
  `elysium/canvas-settings`): **weekly**, as Linear's token lasts 30 days, and at once with `just canvas-settings`.

To turn MetaOS on, once Keycloak has the client (CI applies `keycloak/prod` on merge to master, or
`just keycloak apply prod`):

```sh
just keycloak output prod -raw elysium_client_secret | secretspec set ELYSIUM_METAOS_CLIENT_SECRET --from-file -
infra/elysium/factory/set_secrets.sh   # the bridge gets it, and restarts
just canvas-settings                   # Canvas gets the metaos MCP server
```

Sentry's, with a personal token (User Settings > Personal Tokens > Create New Token, those permissions, copied once):

```sh
secretspec set ELYSIUM_SENTRY_TOKEN    # after `just infra gcp apply`, which makes the secret
infra/elysium/factory/set_secrets.sh   # the bridge gets it, and restarts
just canvas-settings                   # Canvas gets the sentry MCP server
```

Fencer's, with its service account's token (copied once, as it's made):

```sh
secretspec set ELYSIUM_FENCER_TOKEN    # after `just infra gcp apply`, which makes the secret
infra/elysium/factory/set_secrets.sh   # canvas-secrets gets it
just canvas-settings                   # Canvas gets the fencer MCP server
```

### The bridge: Elysium in Linear and on pull requests

Delegating a Linear issue to Elysium, or mentioning it in a comment, starts an agent session; Linear sends it to the
**Linear bridge** (`elysium/linear-bridge`, `factory/linear-bridge.tf`), what Cyrus is on nuc8, at
`hooks.ogrodje.dev/linear/webhook`, without Access (Linear can't sign in), checking Linear's signature instead.

- The session runs in the **personal Canvas of whoever started it**, by their Linear email in `FACTORY_USERS`, so with
  their MCP accounts. Someone without a Canvas is told so in the session, and nothing runs; never in someone else's,
  nor in the team's.
- The conversation has the session's ID, the issue in its title, a $10 cost ceiling, the Canvas' secrets (by
  reference, as Canvas' UI gives them: `GITHUB_TOKEN`, Elysium's git identity), and Linear's context and how
  Elysium works (a branch, a pull request titled with the issue's identifier, merge only when asked) as its first
  message. The issue moves to its team's first started state.
- **Elysium goes on where it left off on an issue.** A conversation is tagged with its issue (`linearissue`), so a
  new session on an issue Elysium worked on before in that Canvas (its look at a Sentry issue, an earlier session)
  is a fork of the newest such conversation: Canvas copies its whole history under the session's ID, with its cost
  counted afresh and the run's ceiling, in the same working directory, so what it read, found and checked out is
  there, and its pull request (`githubpr`) comes along for feedback on GitHub. The new request is its next message,
  and only what follows it is reported. Not one that's still running, which the fork's working directory would be
  shared with: then, and on an issue with none, a new conversation, told to read the issue's comments first.
- In Linear: a first thought at once, a link to the conversation (which only its Canvas' person can open), each step
  as an action, and the agent's last message as Elysium's answer. A reply in the session goes to the same
  conversation; Stop interrupts it.
- **On GitHub**, Elysium is `@elysium-og` (`@elysium` is someone else's). A pull request comment, review or review
  comment that mentions it, or changes requested on a pull request it opened, reaches the bridge through the `ogrodje`
  org webhook (`factory/github.tf`, at `hooks.ogrodje.dev/github/webhook`, signed). From someone in `FACTORY_USERS`
  (their `github` login) only: the repositories are public, so anyone else's is ignored, without a word. The bridge
  reacts 👀, goes on in the conversation the pull request came from if it's in their Canvas (a conversation is tagged
  with the pull request its answer names), or starts one there with the pull request and what was asked, and posts
  the agent's last message on the pull request, for them, with a link to the conversation.
- Three files, `bridge.ts`, `sentry-issues.ts` and `discord.ts` (below), Node's own modules only, which Node runs as
  TypeScript as they are: a ConfigMap of them on Node's own image, so nothing to build. `node --test
  elysium/linear-bridge/` tests them. It keeps no state: after a restart it reports the outcome of the conversations
  still running.

### Elysium in Discord

Elysium is a bot on Ogrodje's Discord too: the Discord application **Elysium**, its own (MetaOS' Iva is another), which
the bridge runs (`elysium/linear-bridge/discord.ts`, Node's own WebSocket and `fetch`, nothing to install). Over
Discord's Gateway, a WebSocket the bridge opens, so with no address of its own: its commands and buttons come that way
too, not to an Interactions Endpoint URL. Only for the people in `FACTORY_USERS` with their Discord user ID
(`discord`), as on GitHub: anyone else's command gets an answer only they see, and their messages are left be.

- **A task**: `/elysium task prompt:… title:…` (the title optional) makes a post in the tasks forum
  (`discord_tasks_channel_id`) and tells the asker, only them, where it is; or a new post there, its title and first
  message (and its attachments' links) the task. It runs in the asker's Canvas (the team's, while there are no personal
  ones): a new conversation, tagged with its thread (`discordthread`) and asker (`discorduser`), told who asked and how
  Elysium works, as from Linear. One that names an OG issue (`OG-123`) Elysium worked on before in that Canvas is a
  fork of that conversation, as a Linear session's is.
- **Its thread** gets a status message at once, edited as the agent works, at most every 3 seconds (the steps in
  between come together): how it's going, how many steps, the last five, **Stop** and Open in Canvas. Then the agent's
  last message, as messages of their own (Discord takes 2,000 characters a message), which mention whoever asked and
  whoever replied meanwhile, with buttons to the pull request and the preview it names. Stop is for whoever asked and
  whoever's Canvas it's in.
- **A reply in the thread**, from someone whose Canvas it's in, goes to the same conversation, with their name when
  they didn't ask; its outcome comes to the thread again. Anyone else's is left be. The bridge knows the threads by
  their conversations' tags (the newest hundred of each Canvas), so they're known after a restart too, when a
  conversation still running gets a new status message and its outcome as before.
- `/elysium status`: what's running in your Canvas, and in which threads. `/elysium previews`: the previews' slots and
  whose they are (the previews' manager's). `/elysium stop conversation:<ID>`: Stop, for one without a button.
- **Notices** in the notifications channel (`discord_notify_channel_id`), which mention nobody: MetaOS' Build and
  Deploy on master done or failed (`workflow_run`, through the org webhook), each new Sentry issue once it's in Linear
  (below), and what Elysium found when it looked into it, in short, with buttons to the Linear issue and the
  conversation.
- What fails on Discord's side is logged, and Linear's and GitHub's go on; without its token (`DISCORD_BOT_TOKEN`)
  it's off. Its calls keep to Discord's rate limits (each route's bucket, and a 429's `retry_after`), and a dropped
  Gateway connection resumes where it was, so nothing in between is missed.

Setting it up, once:

1. Discord's Developer Portal (https://discord.com/developers/applications): New Application, **Elysium**, its icon.
   Bot: Reset Token, copied once (below); **Message Content Intent** on, as it reads what's asked in the forum and the
   threads; Public Bot off. General Information's Interactions Endpoint URL stays empty: with one, Discord would send
   the commands there rather than over the Gateway.
2. OAuth2 → URL Generator: scopes `bot` and `applications.commands`, and bot permissions View Channels, Send Messages,
   Send Messages in Threads, Create Public Threads, Manage Threads, Read Message History, Embed Links and Attach Files.
   The URL it gives adds it to Ogrodje's server.
3. In the server, a forum for the tasks (e.g. `#elysium`, with no required tags, as `/elysium task` posts without) and a
   channel for the notices (e.g. `#elysium-log`), both where Elysium's role can see and write. With Developer Mode on
   (User Settings → Advanced), each one's Copy Channel ID is the default of `discord_tasks_channel_id` and
   `discord_notify_channel_id` in `factory/variables.tf`: CI applies the defaults, and the IDs aren't secret.
   `discord_guild_id` is Ogrodje's server's already.
4. Each person's Copy User ID, as `discord` in their entry of `FACTORY_USERS`:
   `{"oto": {"email": "…", "github": "…", "discord": "…"}, …}`.
5. Then:

   ```sh
   just infra gcp apply                      # makes the token's secret, the first time
   secretspec set ELYSIUM_DISCORD_BOT_TOKEN  # the bot's token
   secretspec set FACTORY_USERS              # with everyone's discord
   just infra elysium/factory apply          # or CI's, once merged: the channels, and whose Canvas is whose
   infra/elysium/factory/set_secrets.sh      # the bridge gets the token, and restarts
   ```

   Its log then says `discord`, with the guild and how many threads it knows, and `/elysium` is in the server at once
   (a guild's commands are, unlike a global one's).

### Sentry's issues in Linear

Sentry (project `metaos`) says what's broken and whether it still is; Linear (team OG) is where the team decides what's
done about it; GitHub has the fix. The bridge keeps Sentry and Linear in step (`elysium/linear-bridge/sentry-issues.ts`):

| When | Then |
|------|------|
| A new issue in Sentry | A Linear issue in OG's triage, labelled Sentry and Bug, Sentry's priority (urgent if fatal), the Sentry issue attached and its short ID in the title, and in Sentry a note with its link. At most 20 a day (`SENTRY_DAILY_LIMIT`), as Linear's free plan stops at 250 issues that aren't archived; past that, a note on the Sentry issue, and it's made once it comes back. Elysium looks into it in the team's Canvas, at most $3 (`MAX_BUDGET_PER_ANALYSIS`), changing nothing, and comments what it found |
| It's back in Sentry (regressed, escalating, or unresolved by someone) | Its Linear issue back in triage, if it was done or canceled, with a comment why; made, if it had none |
| Resolved or archived in Sentry by a person | Done or canceled in Linear, with a comment. Sentry's own resolve (auto-resolve): only a comment |
| Done in Linear | Its Sentry issues resolved, with a note |
| Canceled in Linear | Its Sentry issues archived until they escalate, so they come back if they get worse |
| MetaOS' Build and Deploy succeeded on master (`workflow_run`) | OG's issues in **Merged** whose merged pull requests that deploy has are done, so resolved in Sentry. A pull request of another repository has no deploy here: merged is done |

- **Done means live.** Linear's GitHub integration moves an issue to Merged when its pull request is merged (team OG's
  workflow), and the bridge to Done once the deploy that has it succeeds: resolving at the merge would see the old
  pods' errors and bring it back at once. A run the next one replaced still counts, as the next one has its commits.
- **People decide**: who triages delegates the issue to Elysium to fix it, takes it, or cancels it. Elysium's fix is a
  pull request that a person reviews and merges; the Canvas skill `sentry-issues` (`elysium/canvas-settings`) tells its
  agents how (read the issue with Sentry's tools, the cause first, a failing test, `Fixes OG-…` and the Sentry ID in the
  pull request, never change Sentry or the Linear issue's state).
- **No state of its own**: a Sentry issue's Linear issue is the one it's attached to (`attachmentsForURL`), and the
  day's count is how many of the label's were made since midnight UTC. What it does in Sentry it does as the
  integration, whose webhooks come back and are left be (an `application` actor that isn't Sentry itself), and every
  change only where it isn't so already, so neither side echoes the other.
- Sentry's webhooks reach it at `hooks.ogrodje.dev/sentry/webhook`, signed with the integration's client secret;
  Linear's issue changes through the app's own webhook, with its agent sessions; deploys through the org webhook
  (`factory/github.tf`). Its API calls are Sentry's (`us.sentry.io`, the organization's region), Linear's as the app
  Elysium, and GitHub's as elysium-og.

Setting it up, once:

1. Sentry, Settings > Custom Integrations > Elysium Canvas MCP: Rotate client secret and New Token, each copied once
   into Secret Manager, and to the bridge, before Sentry sends it anything (the route is off without them):

   ```sh
   just infra gcp apply                         # makes the two secrets, the first time
   secretspec set ELYSIUM_SENTRY_WEBHOOK_SECRET # the client secret
   secretspec set ELYSIUM_SENTRY_API_TOKEN      # the token
   infra/elysium/factory/set_secrets.sh         # the bridge gets them, and restarts
   ```

   Then, on the same page, Webhook URL `https://hooks.ogrodje.dev/sentry/webhook` and Webhooks: Issues (created,
   resolved, archived, unresolved); Save. Resolving and unresolving an issue there tries it.
2. Linear: team OG's Triage on; a status **Merged** (started, after In Review); its GitHub automation, "on merge", to
   Merged; and the app Elysium's webhook (Settings > API > Applications > Elysium) also for **Issues**. Closed issues
   archived after a month (team OG's settings), to stay under the 250.
3. `just canvas-settings`, for the skill (CI's apply does it too).

LiteLLM is the only thing that holds the providers' keys; Canvas has LiteLLM's key. Without a database it has no
budgets of its own yet, so the spend limits are the providers', on the workspace and the project the keys are of.

Voice input, the microphone in a Canvas' chat, is the browser's own speech recognition unless the browser is given an
OpenAI-compatible transcription endpoint, which it then sends the recording to itself. Ours is ElevenLabs' Speech to
Text (Scribe), through LiteLLM (`elevenlabs/*`, with `PROD_ELEVENLABS_API_KEY`, a key for Speech to Text only), at the
Canvas' own address, so behind its Access (`/v1/audio/transcriptions`, `factory/access.tf`). The tunnel sends that
path to a door in LiteLLM's pod (`voice`, nginx, `factory/litellm.tf`), which adds LiteLLM's key and passes nothing else
on, so no browser needs a key: Access has let only the Canvas' people that far. Each person, once a browser, in the
Canvas' Settings → Application → Voice input: the Base URL `https://agent.ogrodje.dev/v1` (or their own Canvas'), the
model `elevenlabs/scribe_v2`, and no API key. The browser keeps both, not the Canvas (an API key it would keep only for
the tab).

What the factory's pods may reach (`factory/network.tf`): Canvas the internet and LiteLLM, LiteLLM the internet on
443, both the cluster's DNS; neither the rest of the cluster, the VPC, the tailnet's addresses nor Vultr's metadata
service.

Not yet: Docker in the agents' builds (MetaOS' tests run Postgres with Testcontainers). That's Sysbox, whose
installer replaces the factory node's container runtime, and which isn't known to work on VKE's nodes yet.
