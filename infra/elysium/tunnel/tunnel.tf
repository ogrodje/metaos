# The way in for ogrodje.si (../README.md, Ingress): a Cloudflare Tunnel of ogrodje.si's Cloudflare account, with
# a token of that account's owner, ELYSIUM_TUNNEL_CLOUDFLARE_API_TOKEN (secretspec.toml; Cloudflare One Connector:
# cloudflared Edit, and nothing else), which the justfile hands the provider.
# cloudflared dials out to Cloudflare, so nothing on the cluster is published, and sends each request straight to its
# Service: no ingress controller (ingress-nginx is retired since March 2026), routed as ogrodje-one's Ingresses route
# (k8s/base), so a path MetaOS starts to serve on its own is a route here too.
#
# The names point here only once their DNS records are the tunnel's (../../cloudflare/dns.tf, `tunnel_cname`): until
# then it routes nothing, whatever runs behind it.

locals {
  ogrodje_si_account_id = "97a6751b5a23ea0bbd831ec44cbd8f34" # the one that has ogrodje.si
  metaos_namespace      = "metaos-prod"                      # k8s/base, as on ogrodje-one

  # MetaOS' own paths (deployment-metaos.yaml's Ingress: prefixes, and the probes exactly); the rest of ogrodje.si is the
  # front-end's (deployment-web.yaml's)
  metaos_paths = "^/((graphql|events|mcp|\\.well-known|koofr|dropbox|discord)(/.*)?|livez|readyz)$"
}

resource "cloudflare_zero_trust_tunnel_cloudflared" "ogrodje_si" {
  account_id = local.ogrodje_si_account_id
  name       = "elysium-ogrodje-si"
  # Its routes here (below), not in a file beside cloudflared
  config_src = "cloudflare"
}

# What cloudflared runs with: the tunnel's own credential, not the API token, so the tunnel keeps running when that
# expires. It lets whoever has it serve these names, so it's only in this stack's state, which CI can't read, and the
# cluster's Secret
data "cloudflare_zero_trust_tunnel_cloudflared_token" "ogrodje_si" {
  account_id = local.ogrodje_si_account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.ogrodje_si.id
}

resource "cloudflare_zero_trust_tunnel_cloudflared_config" "ogrodje_si" {
  account_id = local.ogrodje_si_account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.ogrodje_si.id

  config = {
    ingress = [
      # GraphQL, the stream of changes, MCP and its OAuth metadata, the thumbnails of Koofr's and Dropbox's pictures,
      # the probes. cloudflared passes event streams (/events, MCP's) on as they're written; Cloudflare hangs up on one
      # silent for 100 s, which their heartbeats keep from happening
      {
        hostname = "ogrodje.si"
        path     = local.metaos_paths
        service  = "http://metaos.${local.metaos_namespace}.svc.cluster.local:80"
      },
      # The pages
      {
        hostname = "ogrodje.si"
        service  = "http://metaos-web.${local.metaos_namespace}.svc.cluster.local:80"
      },
      # Keycloak
      {
        hostname = "metaos-auth.ogrodje.si"
        service  = "http://keycloak.${local.metaos_namespace}.svc.cluster.local:80"
      },
      # Anything else that reaches the tunnel
      { service = "http_status:404" },
    ]
  }
}

resource "kubernetes_namespace_v1" "tunnel" {
  metadata {
    name = "tunnel"
    labels = {
      "pod-security.kubernetes.io/enforce" = "restricted"
      "pod-security.kubernetes.io/warn"    = "restricted"
    }
  }
}

resource "kubernetes_secret_v1" "cloudflared" {
  metadata {
    name      = "cloudflared"
    namespace = kubernetes_namespace_v1.tunnel.metadata[0].name
  }

  data = {
    TUNNEL_TOKEN = data.cloudflare_zero_trust_tunnel_cloudflared_token.ogrodje_si.token
  }
}

locals {
  cloudflared_labels = { "app.kubernetes.io/name" = "cloudflared" }
}

# Two, so a restart doesn't drop the tunnel, on the platform nodes, one on each. Its version as the factory's
# (../factory/cloudflared.tf)
resource "kubernetes_deployment_v1" "cloudflared" {
  metadata {
    name      = "cloudflared"
    namespace = kubernetes_namespace_v1.tunnel.metadata[0].name
    labels    = local.cloudflared_labels
  }

  spec {
    replicas = 2

    selector {
      match_labels = local.cloudflared_labels
    }

    template {
      metadata {
        labels = local.cloudflared_labels
      }

      spec {
        automount_service_account_token = false
        node_selector                   = { "ogrodje.si/pool" = local.pool }

        # One on each platform node, so the tunnel stays up when one goes; both on one, rather than none, while the
        # other is away. Counting the pods of their own rollout only (pod-template-hash): counting the old ones too, a
        # rollout put both new ones on the node the old ones weren't on
        topology_spread_constraint {
          max_skew           = 1
          topology_key       = "kubernetes.io/hostname"
          when_unsatisfiable = "ScheduleAnyway"
          match_label_keys   = ["pod-template-hash"]
          label_selector {
            match_labels = local.cloudflared_labels
          }
        }

        security_context {
          run_as_non_root = true
          seccomp_profile {
            type = "RuntimeDefault"
          }
        }

        container {
          name  = "cloudflared"
          image = "cloudflare/cloudflared:2026.11.2"
          args  = ["tunnel", "--no-autoupdate", "--metrics", "0.0.0.0:2000", "run"]

          env_from {
            secret_ref {
              name = kubernetes_secret_v1.cloudflared.metadata[0].name
            }
          }

          port {
            name           = "metrics"
            container_port = 2000
          }

          resources {
            requests = { cpu = "50m", memory = "64Mi" }
            limits   = { memory = "256Mi" }
          }

          # runAsNonRoot here too: the provider writes the container's as false unless it's set, which overrides the
          # pod's, and the namespace's restricted level refuses it
          security_context {
            run_as_non_root            = true
            allow_privilege_escalation = false
            read_only_root_filesystem  = true
            capabilities {
              drop = ["ALL"]
            }
          }

          # Ready once it has a connection to Cloudflare
          readiness_probe {
            http_get {
              path = "/ready"
              port = "metrics"
            }
            period_seconds = 10
          }

          liveness_probe {
            http_get {
              path = "/ready"
              port = "metrics"
            }
            initial_delay_seconds = 30
            period_seconds        = 30
            failure_threshold     = 5
          }
        }
      }
    }
  }
}
