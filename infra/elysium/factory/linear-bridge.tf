# The bridge (elysium/linear-bridge, ../README.md "The bridge"): what Cyrus is on nuc8, for the Canvases. Linear's agent
# session events (an issue delegated to Elysium, a mention of it) reach it at hooks.ogrodje.dev/linear/webhook, and
# GitHub's on ogrodje's pull requests (a mention of @elysium-og, changes requested on Elysium's) at
# hooks.ogrodje.dev/github/webhook (access.tf, github.tf); it runs each in the personal Canvas of whoever asked, and
# reports back to where they asked. And Sentry's issues as Linear's, and back (sentry-issues.ts, ../README.md
# "Sentry's issues in Linear"): Sentry's webhooks at hooks.ogrodje.dev/sentry/webhook, Linear's issue changes and
# GitHub's deploys through the two above. And Discord (discord.ts, ../README.md "Elysium in Discord"), as the bot
# Elysium, over Discord's Gateway, which the bridge connects to, so with no address of its own: tasks in the tasks forum
# and /elysium, in its asker's Canvas by their Discord ID, and notices of deploys and Sentry's issues. Three TypeScript
# files, Node's own modules only, which Node runs as they are: so a ConfigMap of them and Node's own image, nothing to
# build.
#
# Its secrets: the Canvases' session keys and whose each is (Terraform's, below), and Linear's app's client secret and
# webhook signing secret, Sentry's integration's and the Discord bot's token (set_secrets.sh, from secretspec.toml's
# secrets).

locals {
  linear_bridge_labels = { "app.kubernetes.io/name" = "linear-bridge" }
  linear_bridge_files = {
    "bridge.ts"        = file("${path.module}/../../../elysium/linear-bridge/bridge.ts")
    "sentry-issues.ts" = file("${path.module}/../../../elysium/linear-bridge/sentry-issues.ts")
    "discord.ts"       = file("${path.module}/../../../elysium/linear-bridge/discord.ts")
  }

  # Each person's Discord user ID, where FACTORY_USERS has one (it's optional): "" without
  linear_bridge_discord = { for n in local.names : n => try(local.users[n].discord, "") }

  # Whose Canvas is whose: a request runs in its asker's, by Linear email, GitHub login or Discord user ID. With personal
  # Canvases, the team's is nobody's, so none runs there; without, it's everyone's
  linear_bridge_canvases = jsonencode([
    for name in local.canvas_names : {
      name      = name
      url       = module.canvas[name].service_url
      key       = module.canvas[name].session_key
      publicUrl = module.canvas[name].public_url
      emails    = name != "team" ? [lower(local.users[name].email)] : var.personal_canvases ? [] : [for n in local.names : lower(local.users[n].email)]
      github    = name != "team" ? [lower(local.users[name].github)] : var.personal_canvases ? [] : [for n in local.names : lower(local.users[n].github)]
      discord   = name != "team" ? compact([local.linear_bridge_discord[name]]) : var.personal_canvases ? [] : compact([for n in local.names : local.linear_bridge_discord[n]])
    }
  ])
}

resource "kubernetes_config_map_v1" "linear_bridge" {
  metadata {
    name      = "linear-bridge"
    namespace = local.namespace
  }

  data = local.linear_bridge_files
}

resource "kubernetes_secret_v1" "linear_bridge" {
  metadata {
    name      = "linear-bridge"
    namespace = local.namespace
  }

  data = {
    CANVASES              = local.linear_bridge_canvases
    LINEAR_CLIENT_ID      = "1fad2d2ffaf2bf8a19da97b44790cdff" # OAuth app "Elysium" in Linear's workspace ogrodje
    PREVIEWS_TOKEN        = random_password.previews_token.result
    GITHUB_WEBHOOK_SECRET = random_password.github_webhook.result
  }
}

resource "kubernetes_deployment_v1" "linear_bridge" {
  metadata {
    name      = "linear-bridge"
    namespace = local.namespace
    labels    = local.linear_bridge_labels
  }

  spec {
    replicas = 1

    selector {
      match_labels = local.linear_bridge_labels
    }

    template {
      metadata {
        labels = local.linear_bridge_labels
        # A new version of the code, or of the Canvases, rolls the pod
        annotations = {
          "ogrodje.si/source"   = sha256(jsonencode(local.linear_bridge_files))
          "ogrodje.si/canvases" = nonsensitive(sha256(local.linear_bridge_canvases))
          "ogrodje.si/github"   = nonsensitive(sha256(random_password.github_webhook.result))
        }
      }

      spec {
        automount_service_account_token = false
        node_selector                   = { "ogrodje.si/pool" = local.pool }

        toleration {
          key      = "ogrodje.si/pool"
          operator = "Equal"
          value    = local.pool
          effect   = "NoSchedule"
        }

        # The image's user, node
        security_context {
          run_as_user     = 1000
          run_as_group    = 1000
          run_as_non_root = true
          seccomp_profile {
            type = "RuntimeDefault"
          }
        }

        container {
          name    = "bridge"
          image   = "node:26.13.0-slim"
          command = ["node", "/app/bridge.ts"]

          port {
            name           = "http"
            container_port = 8080
          }

          env {
            name  = "PORT"
            value = "8080"
          }
          # A conversation's hard cost ceiling, in USD (the month's is Anthropic's, on the workspace)
          env {
            name  = "MAX_BUDGET_PER_RUN"
            value = "10"
          }

          # MetaOS' MCP server, which the Canvases reach through the bridge at /mcp/metaos, as Keycloak's client elysium
          # (infra/keycloak/realm/elysium.tf), whose secret is set_secrets.sh's METAOS_CLIENT_SECRET: off without it
          env {
            name  = "METAOS_MCP_URL"
            value = "https://ogrodje.si/mcp"
          }
          env {
            name  = "METAOS_TOKEN_URL"
            value = "https://metaos-auth.ogrodje.si/realms/metaos/protocol/openid-connect/token"
          }
          env {
            name  = "METAOS_CLIENT_ID"
            value = "elysium"
          }

          # Sentry's MCP server, which the Canvases reach through the bridge at /mcp/sentry, with the Sentry personal
          # token Elysium Canvas MCP (organization ogrodje), set_secrets.sh's SENTRY_MCP_TOKEN: off without it. The
          # organization's tools, without project management, which the token may not do anyway
          env {
            name  = "SENTRY_MCP_URL"
            value = "https://mcp.sentry.dev/mcp/ogrodje?disable-skills=project-management"
          }

          # Sentry's issues as Linear's, and back (sentry-issues.ts), with Sentry's internal integration Elysium Canvas MCP,
          # whose webhook secret and token are set_secrets.sh's SENTRY_WEBHOOK_SECRET and SENTRY_API_TOKEN: off without
          # them. Sentry's API in the organization's region; Linear's team OG; at most 20 new issues a day there, as
          # Linear's free plan stops at 250 that aren't archived; Elysium's look into each new one at most $3
          env {
            name  = "SENTRY_API_URL"
            value = "https://us.sentry.io"
          }
          env {
            name  = "SENTRY_ORG"
            value = "ogrodje"
          }
          env {
            name  = "LINEAR_TEAM"
            value = "OG"
          }
          env {
            name  = "SENTRY_DAILY_LIMIT"
            value = "20"
          }
          env {
            name  = "MAX_BUDGET_PER_ANALYSIS"
            value = "3"
          }
          # Discord, as the bot Elysium (../README.md, "Elysium in Discord"), with set_secrets.sh's DISCORD_BOT_TOKEN: off
          # without it. Ogrodje's guild, where its command is; the forum whose posts are tasks; the channel its notices go
          # to. Without the forum, only replies, status and previews; without the channel, no notices
          env {
            name  = "DISCORD_GUILD_ID"
            value = var.discord_guild_id
          }
          env {
            name  = "DISCORD_TASKS_CHANNEL_ID"
            value = var.discord_tasks_channel_id
          }
          env {
            name  = "DISCORD_NOTIFY_CHANNEL_ID"
            value = var.discord_notify_channel_id
          }
          # The previews' manager (previews.tf), told when a pull request of MetaOS' closes; PREVIEWS_TOKEN is below
          env {
            name  = "PREVIEWS_URL"
            value = "http://${kubernetes_service_v1.previews_manager.metadata[0].name}.${local.previews_namespace}.svc.cluster.local:8080"
          }

          env_from {
            secret_ref {
              name = kubernetes_secret_v1.linear_bridge.metadata[0].name
            }
          }

          # set_secrets.sh's: LINEAR_CLIENT_SECRET, LINEAR_WEBHOOK_SECRET, GITHUB_TOKEN, Elysium's (elysium-og's), to
          # answer on GitHub with, METAOS_CLIENT_SECRET, SENTRY_MCP_TOKEN, SENTRY_WEBHOOK_SECRET, SENTRY_API_TOKEN and
          # DISCORD_BOT_TOKEN. The bridge doesn't start without the first two
          env_from {
            secret_ref {
              name     = "linear-bridge-linear"
              optional = true
            }
          }

          volume_mount {
            name       = "app"
            mount_path = "/app"
            read_only  = true
          }

          resources {
            requests = { cpu = "50m", memory = "96Mi" }
            limits   = { memory = "256Mi" }
          }

          security_context {
            allow_privilege_escalation = false
            read_only_root_filesystem  = true
            capabilities {
              drop = ["ALL"]
            }
          }

          readiness_probe {
            http_get {
              path = "/healthz"
              port = "http"
            }
            period_seconds = 10
          }

          liveness_probe {
            http_get {
              path = "/healthz"
              port = "http"
            }
            initial_delay_seconds = 10
            period_seconds        = 30
          }
        }

        volume {
          name = "app"
          config_map {
            name = kubernetes_config_map_v1.linear_bridge.metadata[0].name
          }
        }
      }
    }
  }

  # It waits for set_secrets.sh's secret, the first time
  wait_for_rollout = false

  # set_secrets.sh restarts it with `kubectl rollout restart`, which stamps the time on it
  lifecycle {
    ignore_changes = [spec[0].template[0].metadata[0].annotations["kubectl.kubernetes.io/restartedAt"]]
  }
}

resource "kubernetes_service_v1" "linear_bridge" {
  metadata {
    name      = "linear-bridge"
    namespace = local.namespace
  }

  spec {
    selector = local.linear_bridge_labels

    port {
      name        = "http"
      port        = 8080
      target_port = "http"
    }
  }
}
