# The way in for ogrodje.si (../README.md, Ingress): a Cloudflare Tunnel of ogrodje.si's Cloudflare account and the
# cloudflared that runs it (tunnel.tf). A stack of its own, apart from elysium/platform, as its Cloudflare token is the
# account owner's and expires: when it has, only this stack waits for a new one, never Postgres'. The tunnel itself
# runs on its own credential, which doesn't expire. Applied by hand, `just infra elysium/tunnel <command>`.
terraform {
  required_version = ">= 1.9"

  required_providers {
    vultr = {
      source  = "vultr/vultr"
      version = "~> 2.33"
    }
    kubernetes = {
      source  = "hashicorp/kubernetes"
      version = "~> 3.5"
    }
    cloudflare = {
      source  = "cloudflare/cloudflare"
      version = "~> 5.29"
    }
  }

  # Under elysium/, which CI's service account can't read (../../gcp/ci.tf): it holds the tunnel's connector token
  backend "gcs" {
    bucket = "ogrodje-metaos-tfstate"
    prefix = "elysium/tunnel"
  }
}

provider "vultr" {}

# ogrodje.si's account, with ELYSIUM_TUNNEL_CLOUDFLARE_API_TOKEN, which the justfile passes as CLOUDFLARE_API_TOKEN
provider "cloudflare" {}

# The cluster by its label, and its kubeconfig from Vultr, as an admin's, as elysium/platform and elysium/factory find it
data "vultr_kubernetes" "elysium" {
  filter {
    name   = "label"
    values = ["elysium"]
  }
}

data "vultr_kubernetes_kubeconfig" "elysium" {
  cluster_id = data.vultr_kubernetes.elysium.id
}

locals {
  kubeconfig = yamldecode(base64decode(data.vultr_kubernetes_kubeconfig.elysium.kube_config))
  # VKE's kubeconfig signs in with a token, not a client certificate
  kube = {
    host  = local.kubeconfig.clusters[0].cluster.server
    ca    = base64decode(local.kubeconfig.clusters[0].cluster["certificate-authority-data"])
    token = local.kubeconfig.users[0].user.token
  }

  # cloudflared runs on the platform node (../cluster/vke.tf), beside what it sends requests to
  pool = "platform"
}

provider "kubernetes" {
  host                   = local.kube.host
  cluster_ca_certificate = local.kube.ca
  token                  = local.kube.token
}
