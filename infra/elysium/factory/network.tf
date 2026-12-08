# What the factory's pods may reach: nothing, but what each needs. The agents run whatever they're asked to, so they
# reach the internet (GitHub, the package registries) and LiteLLM, never the rest of the cluster, the VPC or Vultr's
# metadata service, where a node's secrets are.

locals {
  # The cluster (pods, services, nodes, the VPC), the tailnet's addresses and the metadata service
  private_ranges = ["10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10", "169.254.0.0/16"]
}

resource "kubernetes_network_policy_v1" "default_deny" {
  metadata {
    name      = "default-deny"
    namespace = local.namespace
  }

  spec {
    pod_selector {}
    policy_types = ["Ingress", "Egress"]
  }
}

# The cluster's DNS, for every pod here
resource "kubernetes_network_policy_v1" "dns" {
  metadata {
    name      = "dns"
    namespace = local.namespace
  }

  spec {
    pod_selector {}
    policy_types = ["Egress"]

    egress {
      to {
        namespace_selector {
          match_labels = { "kubernetes.io/metadata.name" = "kube-system" }
        }
        pod_selector {
          match_labels = { "k8s-app" = "kube-dns" }
        }
      }

      ports {
        protocol = "UDP"
        port     = "53"
      }
      ports {
        protocol = "TCP"
        port     = "53"
      }
    }
  }
}

resource "kubernetes_network_policy_v1" "canvas" {
  metadata {
    name      = "canvas"
    namespace = local.namespace
  }

  spec {
    pod_selector {
      match_labels = local.canvas_labels
    }
    policy_types = ["Ingress", "Egress"]

    # cloudflared (access.tf), the Linear bridge and the settings' job only, and `just canvas`, whose port-forward arrives on the pod's own
    # localhost: so the session key in Canvas' page reaches no one else
    ingress {
      from {
        pod_selector {
          match_labels = local.cloudflared_labels
        }
      }
      from {
        pod_selector {
          match_labels = local.linear_bridge_labels
        }
      }
      # canvas_settings.tf's job, its settings
      from {
        pod_selector {
          match_labels = local.canvas_settings_labels
        }
      }
      ports {
        protocol = "TCP"
        port     = "8000"
      }
    }

    egress {
      to {
        pod_selector {
          match_labels = local.litellm_labels
        }
      }
      ports {
        protocol = "TCP"
        port     = "4000"
      }
    }

    # MetaOS' MCP server, through the bridge, which signs in to it as Elysium (linear-bridge.tf)
    egress {
      to {
        pod_selector {
          match_labels = local.linear_bridge_labels
        }
      }
      ports {
        protocol = "TCP"
        port     = "8080"
      }
    }

    # The previews' manager (preview/preview.sh) and their slots, to check one (previews.tf)
    egress {
      to {
        namespace_selector {
          match_labels = { "kubernetes.io/metadata.name" = local.previews_namespace }
        }
        pod_selector {
          match_labels = local.previews_manager_labels
        }
      }
      ports {
        protocol = "TCP"
        port     = "8080"
      }
    }

    egress {
      to {
        namespace_selector {
          match_labels = { "kubernetes.io/metadata.name" = local.previews_namespace }
        }
        pod_selector {
          match_labels = local.preview_labels
        }
      }
      ports {
        protocol = "TCP"
        port     = "3000"
      }
    }

    # The internet, on any port: git over SSH, registries and whatever else a build reaches for
    egress {
      to {
        ip_block {
          cidr   = "0.0.0.0/0"
          except = local.private_ranges
        }
      }
    }
  }
}

resource "kubernetes_network_policy_v1" "litellm" {
  metadata {
    name      = "litellm"
    namespace = local.namespace
  }

  spec {
    pod_selector {
      match_labels = local.litellm_labels
    }
    policy_types = ["Ingress", "Egress"]

    ingress {
      from {
        pod_selector {
          match_labels = local.canvas_labels
        }
      }
      ports {
        protocol = "TCP"
        port     = "4000"
      }
    }

    # The Canvases' voice input, through the tunnel (access.tf: /v1/audio/transcriptions on a Canvas' address),
    # to the voice door only, not LiteLLM's API
    ingress {
      from {
        pod_selector {
          match_labels = local.cloudflared_labels
        }
      }
      ports {
        protocol = "TCP"
        port     = "8081"
      }
    }

    # The providers' APIs, over HTTPS
    egress {
      to {
        ip_block {
          cidr   = "0.0.0.0/0"
          except = local.private_ranges
        }
      }
      ports {
        protocol = "TCP"
        port     = "443"
      }
    }
  }
}

# cloudflared: Cloudflare's edge, on 7844 (QUIC, or HTTP/2 over TCP) and 443 (its API), Canvas, LiteLLM's voice
# door, for the Canvases' voice input, the previews, and MetaOS's Temporal's and Unleash's UIs (metaos_uis.tf)
resource "kubernetes_network_policy_v1" "cloudflared" {
  metadata {
    name      = "cloudflared"
    namespace = local.namespace
  }

  spec {
    pod_selector {
      match_labels = local.cloudflared_labels
    }
    policy_types = ["Ingress", "Egress"]

    egress {
      to {
        ip_block {
          cidr   = "0.0.0.0/0"
          except = local.private_ranges
        }
      }
      ports {
        protocol = "UDP"
        port     = "7844"
      }
      ports {
        protocol = "TCP"
        port     = "7844"
      }
      ports {
        protocol = "TCP"
        port     = "443"
      }
    }

    egress {
      to {
        pod_selector {
          match_labels = local.canvas_labels
        }
      }
      ports {
        protocol = "TCP"
        port     = "8000"
      }
    }

    egress {
      to {
        pod_selector {
          match_labels = local.litellm_labels
        }
      }
      ports {
        protocol = "TCP"
        port     = "8081"
      }
    }

    # MetaOS's Temporal's and Unleash's UIs, in metaos-prod (metaos_uis.tf)
    dynamic "egress" {
      for_each = local.metaos_uis
      content {
        to {
          namespace_selector {
            match_labels = { "kubernetes.io/metadata.name" = local.metaos_namespace }
          }
          pod_selector {
            match_labels = { app = egress.value.app }
          }
        }
        ports {
          protocol = "TCP"
          port     = tostring(egress.value.port)
        }
      }
    }

    # The previews' slots and their Keycloak (previews.tf)
    egress {
      to {
        namespace_selector {
          match_labels = { "kubernetes.io/metadata.name" = local.previews_namespace }
        }
        pod_selector {
          match_labels = local.preview_labels
        }
      }
      ports {
        protocol = "TCP"
        port     = "3000"
      }
    }

    egress {
      to {
        namespace_selector {
          match_labels = { "kubernetes.io/metadata.name" = local.previews_namespace }
        }
        pod_selector {
          match_labels = local.previews_keycloak_label
        }
      }
      ports {
        protocol = "TCP"
        port     = "8080"
      }
    }

    egress {
      to {
        pod_selector {
          match_labels = local.linear_bridge_labels
        }
      }
      ports {
        protocol = "TCP"
        port     = "8080"
      }
    }
  }
}

# The bridge: Linear's and GitHub's deliveries from cloudflared, and the Canvases' calls to MetaOS' MCP server; the
# Canvases' API, and Linear's, GitHub's, MetaOS' and its Keycloak's over HTTPS, and Discord's, its API and its
# Gateway (a WebSocket, which the bridge opens, so nothing comes in)
resource "kubernetes_network_policy_v1" "linear_bridge" {
  metadata {
    name      = "linear-bridge"
    namespace = local.namespace
  }

  spec {
    pod_selector {
      match_labels = local.linear_bridge_labels
    }
    policy_types = ["Ingress", "Egress"]

    ingress {
      from {
        pod_selector {
          match_labels = local.cloudflared_labels
        }
      }
      from {
        pod_selector {
          match_labels = local.canvas_labels
        }
      }
      ports {
        protocol = "TCP"
        port     = "8080"
      }
    }

    egress {
      to {
        pod_selector {
          match_labels = local.canvas_labels
        }
      }
      ports {
        protocol = "TCP"
        port     = "8000"
      }
    }

    # The previews' manager: a pull request closed is its preview done (previews.tf)
    egress {
      to {
        namespace_selector {
          match_labels = { "kubernetes.io/metadata.name" = local.previews_namespace }
        }
        pod_selector {
          match_labels = local.previews_manager_labels
        }
      }
      ports {
        protocol = "TCP"
        port     = "8080"
      }
    }

    egress {
      to {
        ip_block {
          cidr   = "0.0.0.0/0"
          except = local.private_ranges
        }
      }
      ports {
        protocol = "TCP"
        port     = "443"
      }
    }
  }
}
