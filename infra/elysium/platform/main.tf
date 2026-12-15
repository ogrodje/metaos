# What MetaOS and the cluster's other apps share (../README.md, Platform). So far Postgres: the CloudNativePG operator
# and the cluster main-cluster, its roles and databases (postgres.tf) and backups (backups.tf); and a priority below
# the default, for work that can wait, e.g. Clipper's renders (priority.tf). Applied by hand, `just infra
# elysium/platform <command>`, after elysium/cluster; the roles' passwords and the backups' key go in with
# set_secrets.sh, not Terraform (../../README.md, "What isn't Terraform's"). The way in for ogrodje.si is a stack of
# its own, elysium/tunnel.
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
    helm = {
      source  = "hashicorp/helm"
      version = "~> 3.1"
    }
  }

  # Under elysium/, which CI's service account can't read (../../gcp/ci.tf)
  backend "gcs" {
    bucket = "ogrodje-metaos-tfstate"
    prefix = "elysium/platform"
  }
}

provider "vultr" {}

# The cluster by its label, not from elysium/cluster's state, and its kubeconfig from Vultr, as an admin's, as
# elysium/factory finds it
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

  # Everything here runs on the platform node (../cluster/vke.tf); the factory's is tainted for the factory alone
  pool = "platform"
}

provider "kubernetes" {
  host                   = local.kube.host
  cluster_ca_certificate = local.kube.ca
  token                  = local.kube.token
}

provider "helm" {
  kubernetes = {
    host                   = local.kube.host
    cluster_ca_certificate = local.kube.ca
    token                  = local.kube.token
  }
}
