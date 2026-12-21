# Infrastructure, in Terraform

What MetaOS runs on and with is code here, planned and applied with Terraform (devenv's; CI's is the same version).
Nothing in it is set up by hand or by a script: a change to it is a change here, planned, reviewed and applied.

| Stack                         | What                                                                                     | State                  | Applied                         |
|-------------------------------|------------------------------------------------------------------------------------------|------------------------|---------------------------------|
| [`keycloak/`](keycloak)       | Realm `metaos`: scopes, clients, sign-in providers, members and staff, sessions, email | `prod`: Cloud Storage; `dev`, `preview`: each machine's own | `prod`: CI, on merge; `dev`, `preview`: `just keycloak <command> dev` (or `preview`) |
| [`gcp/`](gcp)                 | Project `ogrodje-metaos`: both environments' Cloud Storage, Elysium's Postgres backups (`backups.tf`), the states' bucket, CI's way in, secretspec.toml's secrets in Secret Manager and who reads them (`secrets.tf`, with `METAOS_TEAM`), Fencer's read-only scanner (`fencer.tf`) | Cloud Storage          | `just infra gcp <command>`, by its owners only |
| [`cloudflare/`](cloudflare)   | Zone `ogrodje.si`, as far as MetaOS goes: its five names (the apex and www too), the zone's cache, configuration and redirect rules, Smart Tiered Caching | Cloud Storage          | CI, on merge |
| [`tailscale/`](tailscale)     | The tailnet's policy file, all of it. **Private:** never in git, never in CI (below)     | Cloud Storage          | `just infra tailscale <command>`, on a machine that has the file |
| [`elysium/`](elysium/README.md) | Elysium, the Vultr cluster MetaOS moves to, what its apps share and the software factory in it: `elysium/cluster`, `elysium/platform` (Postgres), `elysium/tunnel` (the way in), `elysium/factory` | Cloud Storage, which CI can't read | `just infra elysium/<stack> <command>`, by hand only |

## Public and private

This repository is public, so what's here is what anyone may read. Every stack but one is: names, rules, settings and
IDs that are public anyway, or say nothing an attacker could use; secrets come from the environment and are only in the
private states. The tailnet's policy file isn't: it says how the whole tailnet is put together, other projects' parts
too. So [`tailscale/`](tailscale/README.md) commits only how it's managed. The policy, `tailscale/policy.hujson`, is
kept out of git (`.gitignore`), on the machines that apply it, in Tailscale and in its state; `just tailscale-policy`
gets it from Tailscale where it's missing, and a plan without it stops and says so. CI doesn't apply it.

A new stack, or a new part of one, that would put something like that in the repository goes the same way.

## Development and production

How a stack has its environments depends on what they are:

- **Separate systems: a directory each, sharing a module.** Development's Keycloak is every developer's own, in
  compose.yml; production's is in the cluster. They differ in where they are, how Terraform signs in and where the
  state is kept, so `keycloak/dev` and `keycloak/prod` each say only that, and the realm itself is `keycloak/realm`,
  the same for both. Not workspaces: those share one backend and one way of signing in, so development's state couldn't
  stay on a developer's machine while production's is shared, and one `workspace select` forgotten applies one
  environment's values to the other.
- **One account with both: a directory, the environments in it.** Both environments' buckets are in project
  `ogrodje-metaos` (`gcp/storage`, twice: `storage_dev` and `storage_prod`). They're made with the same credentials
  and change together, so one plan shows a change to both.
- **Production only:** Cloudflare and Tailscale have no development of their own; development runs on localhost.

A new environment, e.g. staging, is a directory beside `keycloak/dev` and `keycloak/prod`, and one more of each
module where the environments share an account.

## State

Every stack's state is in the bucket `ogrodje-metaos-tfstate` (`gcp/main.tf`), under the stack's name, with
Terraform's lock beside it: versioned, the 20 latest versions of each kept, and older ones 90 days. States have secrets
in them, so only the project's owners and CI read it, and CI not Elysium's, under `elysium/`, which hold what opens
its cluster to an admin (`gcp/ci.tf`). Development's Keycloak is the exception: its state is in
`keycloak/dev/terraform.tfstate`, on the developer's machine, as the Keycloak it describes is.

## Signing in

| What                                        | Locally (`just`)                                     | CI (environment `production`; only an apply is a deployment) |
|---------------------------------------------|------------------------------------------------------|-------------------------------|
| The states, and `gcp`                       | You, in gcloud (`gcloud auth login`): `just` hands Terraform gcloud's token | `metaos-terraform-ci`, with no key (Workload Identity Federation, `gcp/ci.tf`) |
| Keycloak                                    | `KEYCLOAK_ADMIN_USERNAME`, `KEYCLOAK_ADMIN_PASSWORD`; development's is `admin` / `admin` | The same secrets |
| Cloudflare                                  | `CLOUDFLARE_API_TOKEN`: zone `ogrodje.si`, Zone Read, DNS Edit, Zone Settings Edit, Cache Rules Edit, Config Rules Edit, Single Redirect Edit | The same secret |
| Tailscale                                   | `TAILSCALE_OAUTH_CLIENT_ID`, `TAILSCALE_OAUTH_CLIENT_SECRET`: the OAuth client "MetaOS Terraform" (Trust credentials) with Policy File write, Devices Core read, Devices Routes read | Not in CI |
| Vultr (`elysium/`)                          | `VULTR_API_KEY`, its access control allowing your address; the cluster with the kubeconfig Vultr gives for it | Not in CI |

## CI

CI runs `keycloak/prod` and `cloudflare` ([`terraform.yml`](../.github/workflows/terraform.yml)), as
the deploy rolls out the app: a pull request that changes one plans it, and its merge into `master` applies it. Each
plan is in its run's summary, which is what the apply then does: a plan saved, not made again. Actions → Terraform →
Run workflow plans one by hand, and applies it with Apply ticked, e.g. after a change made outside Terraform. A
change to the workflow plans, and applies, both.

tflint checks every stack, CI's and the others, on every change to `infra/` (`.tflint.hcl`: Terraform's
recommended rules, and Google's for `gcp`); `just tflint` does the same locally, with devenv's tflint.

Four aren't CI's: `gcp` can give anyone anything in the project, so only its owners apply it, themselves;
`tailscale`'s policy file is private, so not in the repository CI checks out; `keycloak/dev` is each developer's
own; and `elysium/`'s stacks can replace the cluster's nodes, or the cluster, and their states open it to an admin. An infra change merged with an app change is applied beside the app's deploy, not before it: one the app needs
first goes in a pull request of its own.

### CI's secrets

CI loads what it needs from Google's Secret Manager (`.github/actions/secrets`, a secretspec scope), as a service
account, through Workload Identity Federation: GitHub's token for the job, exchanged for the account's, with no key
anywhere. Only the jobs of **an environment, never any of the repository's**, may (`gcp/secrets.tf`, by the subject
GitHub gives them). `production`'s run on `master` only; `review` and `elysium` have no required reviewers (since
2026-12-01), so a job of any branch runs in them at once, and whoever pushes a branch (`elysium-og` too) may read their
scopes, with a workflow or Terraform of its own. Required reviewers there (Settings → Environments) put a person in
between again:

| Environment | As | Reads | Who may use it |
|---|---|---|---|
| `production` | `metaos-ci-secrets` | scopes `registry`, `terraform` | jobs on `master` only (its branch policy): the images, `terraform.yml`'s applies |
| `production` | `metaos-ci-deploy` | scope `deploy` | jobs on `master` only: `deploy.yml`'s deploy, the one job with Elysium's deploy token |
| `review` | `metaos-ci-secrets` | scopes `registry`, `terraform` | any branch, without approval: pull requests' plans, a branch's images |
| `elysium` | `elysium-terraform-ci` | scope `elysium` | any branch, without approval: `elysium-factory.yml`, plans and applies (`elysium/README.md`, CI) |

A job picks `production` on `master` and `review` elsewhere (`${{ github.ref == 'refs/heads/master' && 'production' ||
'review' }}`). A secret CI
needs is in its scope in `secretspec.toml`, which `just infra gcp apply` then grants it. Each job loads its own: Secret
Manager's quota is 90,000 reads a minute.

GitHub holds one secret of CI's, the repository's `GRADLE_ENCRYPTION_KEY`: setup-gradle's key for Gradle's configuration
cache, which it keeps between runs in GitHub's cache, encrypted, as it holds what the build's tasks were given, their
environment too. Any pull request's run may fetch what master's runs keep there, so the key is secret; and the jobs that
gain the most, the tests (`test.yml`, `deploy.yml`'s test), are in no environment, so Secret Manager can't give it to
them. Forks' pull requests don't get it. Gradle's builds get no other secret: the image jobs unset the registry's login
and Sentry's token before building. A new key: `openssl rand -base64 16 | gh secret set GRADLE_ENCRYPTION_KEY`, after
which the caches kept with the old one are made again.

`gcp` is applied by hand, so a new scope, service account or secret of CI's is applied **before** the workflow that uses
it is merged: `deploy.yml`'s deploy on `master` signed in as `metaos-ci-deploy` before it was there (#192), and loaded
nothing. CI's secrets are optional in `secretspec.toml`, and its export passes over what it can't read, so each job
names those it can't do without (the action's `needs`), and its secrets step fails naming them, rather than a later
step failing without them.

## The first time

The states' bucket is made by a stack, so the first applies go in this order:

1. `gcp`, with its state on disk to begin with (`gcp/backend_override.tf`, not committed): `just infra gcp apply`
   takes in the buckets and service accounts `google/storage.sh` made (`gcp/imports.tf`), changing only their
   labels' and descriptions' wording, and makes the states' bucket and CI's way in. Then the state moves into the
   bucket: delete `backend_override.tf`, and in `infra/gcp`,
   `GOOGLE_OAUTH_ACCESS_TOKEN=$(gcloud auth print-access-token) terraform init -migrate-state`. Delete `imports.tf`.
2. Keycloak: `just keycloak adopt prod`, then `just keycloak plan prod` (keycloak/README.md says what the first plan
   has) and `just keycloak apply prod`.
3. `cloudflare`: `just infra cloudflare apply` takes in MetaOS's names and the zone's rules (`cloudflare/imports.tf`) and
   changes nothing. Delete `imports.tf`.
4. `tailscale`: `just infra tailscale apply` takes in the policy file as `tailscale/policy.hujson` has it
   (`just tailscale-policy`), changing nothing. Delete `imports.tf`.
5. GitHub's environment `production`: `CLOUDFLARE_API_TOKEN`, for CI.

## What isn't Terraform's

- **Sign-ins and keys:** the bot's refresh tokens (`google/refresh_token.sh`, `dropbox/refresh_token.sh`), its Patreon
  session (`patreon-gateway/login.sh`) and Koofr app password, the storage service accounts' keys (`just
  storage-key`) and Fencer's (`just fencer-key`), and the Kubernetes secrets made from them all
  (`k8s/set_secrets.sh`). Terraform would keep a copy of each in its state.
- **What has no API:** the Google OAuth clients (MetaOS's, and Keycloak's for Sign in with Google), the Discord and
  Dropbox apps, Search Console.
- **The cluster's shared pieces:** ogrodje-one's Postgres cluster `main-cluster` (MetaOS's roles and databases:
  `k8s/set_secrets.sh`) and kube-prometheus-stack, which other apps use too. Elysium's
  `main-cluster` is Terraform's (`elysium/platform`), but for its roles' passwords (`elysium/platform/set_secrets.sh`).
- **Sentry:** project `metaos` of organization `ogrodje`, its uptime check of `https://ogrodje.si/readyz` and its
  alerts, made in Sentry's pages (CLAUDE.md, Sentry): the SDKs need only its DSN.
- **The servers:** ogrodje-one (its kubelet) and low.
- **Vultr's registry's retention:** each repository keeps its two latest images (`just registry-retention`,
  infra/elysium/README.md, Images), as Vultr's Terraform provider has no retention.
- **MetaOS's own Deployments:** `k8s/base`, rolled out by `deploy.yml` with each change.
