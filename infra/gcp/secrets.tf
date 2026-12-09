# MetaOS's secrets (secretspec.toml) in Secret Manager: which there are, where they're kept and who reads them, never
# their values, which `secretspec set` and `secretspec import` write as versions, so none is in this state.
# secretspec.toml is the one list: its secrets and its scopes are read from it here, so a new secret there is a new one
# here at the next apply, and a scope it joins gives its readers it.
#
# Who reads what:
#   operators   everything, and write (Secret Manager's admins)     METAOS_TEAM's "operator"s, as themselves (ADC)
#   developers  scope dev, what the local setup needs               METAOS_TEAM's "developer"s, as themselves (ADC)
#   CI          scopes registry and terraform                       metaos-ci-secrets, from environments production
#                                                                   and review only, through Workload Identity
#   CI deploy   scope deploy                                        metaos-ci-deploy, from environment production only
#   Elysium CI  scope elysium                                       elysium-terraform-ci (ci.tf), environment elysium
#   agents      scope dev                                           metaos-agent-secrets, with a key (just secrets-key):
#                                                                   nuc8, Elysium's Canvases; never production's
# Production's cluster reads none of them: k8s/set_secrets.sh puts them into its Secrets from an operator's shell.

variable "team" {
  description = "Who reads MetaOS's secrets as themselves: {\"<email>\": \"operator\" | \"developer\"}. METAOS_TEAM (secretspec.toml), which `just infra gcp` passes, never in this public repository"
  type        = map(string)

  validation {
    condition     = alltrue([for role in values(var.team) : contains(["operator", "developer"], role)])
    error_message = "Each one is an \"operator\" or a \"developer\"."
  }
}

locals {
  spec = file("${path.module}/../../secretspec.toml")

  # A secret is a line of its own that starts with its name: `NAME = { description = ...`
  secrets = toset(flatten(regexall("(?m)^([A-Z][A-Z0-9_]*) = \\{", local.spec)))

  # A scope is `[scopes.<name>]`, then `secrets = [ "NAME", ... ]`
  scopes = {
    for scope in ["registry", "deploy", "terraform", "elysium", "dev"] : scope => toset(flatten(regexall(
      "\"([A-Z][A-Z0-9_]*)\"",
      regex("\\[scopes\\.${scope}\\]\\s*secrets\\s*=\\s*\\[([^\\]]*)\\]", local.spec)[0]
    )))
  }

  # Members by their names, not the service accounts' attributes, which a new one's plan doesn't know yet, and for_each
  # has to
  ci_member     = "serviceAccount:metaos-ci-secrets@${local.project}.iam.gserviceaccount.com"
  deploy_member = "serviceAccount:metaos-ci-deploy@${local.project}.iam.gserviceaccount.com"
  elysium_ci    = "serviceAccount:elysium-terraform-ci@${local.project}.iam.gserviceaccount.com"
  agents_member = "serviceAccount:metaos-agent-secrets@${local.project}.iam.gserviceaccount.com"
  operators     = [for email, role in var.team : "user:${email}" if role == "operator"]
  developers    = [for email, role in var.team : "user:${email}" if role == "developer"]

  readers = {
    registry  = [local.ci_member]
    deploy    = [local.deploy_member]
    terraform = [local.ci_member]
    elysium   = [local.elysium_ci]
    dev       = concat([local.agents_member], local.developers)
  }

  # Each secret's readers, as one grant each, by the scopes it's in. A scope that names a secret secretspec.toml doesn't
  # declare fails the plan, at google_secret_manager_secret.metaos[...]
  grants = merge([
    for scope, names in local.scopes : {
      for pair in setproduct(names, local.readers[scope]) : "${pair[0]} ${pair[1]}" => { secret = pair[0], member = pair[1] }
    }
  ]...)
}

# secretspec's own name for each, so `secretspec set` writes into it: it creates one with Google's automatic replication,
# anywhere, when there's none, and takes one that's there as it is. Here, in Frankfurt only, as the buckets are.
# Kept from being destroyed: a secret taken out of secretspec.toml stops the plan, as its versions would go with it.
# Delete it deliberately (`terraform state rm`, then `gcloud secrets delete`), or put it back.
resource "google_secret_manager_secret" "metaos" {
  for_each = local.secrets

  secret_id = "secretspec2--metaos--default--${each.key}"
  labels    = { app = "metaos", purpose = "secretspec" }

  replication {
    user_managed {
      replicas {
        location = "europe-west3"
      }
    }
  }

  depends_on = [google_project_service.used]

  lifecycle {
    prevent_destroy = true
  }
}

resource "google_secret_manager_secret_iam_member" "readers" {
  for_each = local.grants

  secret_id = google_secret_manager_secret.metaos[each.value.secret].id
  role      = "roles/secretmanager.secretAccessor"
  member    = each.value.member

  depends_on = [google_service_account.secrets_ci, google_service_account.deploy_ci, google_service_account.agent_secrets]
}

resource "google_project_iam_member" "secrets_operators" {
  for_each = toset(local.operators)

  project = local.project
  role    = "roles/secretmanager.admin"
  member  = each.key
}

# People's credentials, and the agents' key in a shell with GOOGLE_CLOUD_QUOTA_PROJECT (devenv.nix), bill their calls to
# this project, which takes serviceusage.services.use on it
resource "google_project_iam_member" "secrets_quota" {
  for_each = toset(concat(local.operators, local.developers, [local.agents_member]))

  project = local.project
  role    = "roles/serviceusage.serviceUsageConsumer"
  member  = each.key

  depends_on = [google_service_account.agent_secrets]
}

# CI's, from GitHub's environments production (master only) and review (any branch, without approval), by the subject
# GitHub gives such a job, as elysium-terraform-ci is (ci.tf): a job outside them can't
resource "google_service_account" "secrets_ci" {
  account_id   = "metaos-ci-secrets"
  display_name = "MetaOS secrets (CI)"
  description  = "GitHub Actions' secrets: secretspec.toml's scopes registry and terraform, from environments production and review only (infra/gcp/secrets.tf)"
}

resource "google_service_account_iam_member" "secrets_ci_github" {
  for_each = toset(["production", "review"])

  service_account_id = google_service_account.secrets_ci.name
  role               = "roles/iam.workloadIdentityUser"
  member             = "principal://iam.googleapis.com/${google_iam_workload_identity_pool.github.name}/subject/repo:ogrodje@117724002/metaos@1425356701:environment:${each.key}"
}

# The deploy's, from environment production only, so master: review's jobs, which any branch runs, never get the deploy
# token
resource "google_service_account" "deploy_ci" {
  account_id   = "metaos-ci-deploy"
  display_name = "MetaOS secrets (CI deploy)"
  description  = "GitHub Actions' deploy: secretspec.toml's scope deploy, from environment production only (infra/gcp/secrets.tf)"
}

resource "google_service_account_iam_member" "deploy_ci_github" {
  service_account_id = google_service_account.deploy_ci.name
  role               = "roles/iam.workloadIdentityUser"
  member             = "principal://iam.googleapis.com/${google_iam_workload_identity_pool.github.name}/subject/repo:ogrodje@117724002/metaos@1425356701:environment:production"
}

# The agents', with a key, as they run outside Google: nuc8's shells, Elysium's Canvases (`just secrets-key`). Terraform
# makes no key, so none is in its state
resource "google_service_account" "agent_secrets" {
  account_id   = "metaos-agent-secrets"
  display_name = "MetaOS secrets (agents)"
  description  = "Agents' machines, e.g. nuc8: secretspec.toml's scope dev only, with a key (infra/gcp/secrets.tf, just secrets-key)"
}

output "secrets_ci_service_account" {
  description = "For .github/actions/secrets' service_account, in environments production and review"
  value       = google_service_account.secrets_ci.email
}

output "secrets_deploy_service_account" {
  description = "For .github/actions/secrets' service_account in deploy.yml's deploy, in environment production"
  value       = google_service_account.deploy_ci.email
}

output "secrets_agents_service_account" {
  description = "Whose key `just secrets-key` makes"
  value       = google_service_account.agent_secrets.email
}
