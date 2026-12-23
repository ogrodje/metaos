# Postgres: one CloudNativePG cluster, pg/main-cluster, that MetaOS' apps share, as on ogrodje-one, by the same name,
# so they connect to main-cluster-rw.pg.svc.cluster.local as they do there. Unlike there, its roles and databases are
# declared here (CNPG's managed roles and Database resources), not made by hand in SQL.
#
# The first time, the operator before the cluster, as Terraform plans a Cluster only once its CRD is there, and the
# roles' passwords between them (../README.md, Platform):
#   just infra elysium/platform apply -target=helm_release.cnpg -target=kubernetes_namespace_v1.pg
#   infra/elysium/platform/set_secrets.sh
#   just infra elysium/platform apply

locals {
  postgres_namespace = kubernetes_namespace_v1.pg.metadata[0].name
  postgres_cluster   = "main-cluster"

  # PostgreSQL's image, pinned so that a re-created cluster gets the same major version; a new minor version restarts
  # the instances one at a time, the primary last, by a switchover
  postgres_image = "ghcr.io/cloudnative-pg/postgresql:18.7-system-trixie"

  # Each app's role and the databases it owns, as k8s/set_secrets.sh made them on ogrodje-one, so the apps keep their
  # names and passwords: owning its databases, each may CREATE EXTENSION the trusted ones it needs (MetaOS' citext,
  # Temporal's btree_gin). A role's password is its Secret's, role-<name> (set_secrets.sh)
  postgres_roles = {
    metaos          = ["metaos"]
    metaos_keycloak = ["metaos_keycloak"]
    metaos_temporal = ["metaos_temporal", "metaos_temporal_visibility"]
    metaos_unleash  = ["metaos_unleash"]
  }
  postgres_databases = merge([for role, databases in local.postgres_roles : { for database in databases : database => role }]...)
}

resource "kubernetes_namespace_v1" "pg" {
  metadata {
    name = "pg"
    labels = {
      "pod-security.kubernetes.io/enforce" = "restricted"
      "pod-security.kubernetes.io/warn"    = "restricted"
    }
  }
}

# The operator, and its CRDs, which the chart has among its templates, so an upgrade upgrades them too. Upgrades one
# minor version at a time, reading CNPG's release notes first
resource "helm_release" "cnpg" {
  name             = "cnpg"
  namespace        = "cnpg-system"
  create_namespace = true
  repository       = "https://cloudnative-pg.github.io/charts"
  chart            = "cloudnative-pg"
  version          = "0.29.2" # operator 1.30.2
  wait             = true

  values = [yamlencode({
    nodeSelector = { "ogrodje.si/pool" = local.pool }
  })]
}

resource "kubernetes_manifest" "main_cluster" {
  manifest = {
    apiVersion = "postgresql.cnpg.io/v1"
    kind       = "Cluster"
    metadata = {
      name      = local.postgres_cluster
      namespace = local.postgres_namespace
    }
    spec = {
      instances = var.postgres_instances
      imageName = local.postgres_image
      # A change that restarts the instances promotes a replica first, a few seconds' break, rather than restarting the
      # primary in place, minutes on ogrodje-one (2026-10-28)
      primaryUpdateMethod = "switchover"

      # MetaOS' database and role from the start, rather than CNPG's app, which nothing would use
      bootstrap = {
        initdb = {
          database = "metaos"
          owner    = "metaos"
          secret   = { name = "role-metaos" }
        }
      }

      # Every app's role, metaos too, so each has its password from its Secret, and a new password there is the role's
      managed = {
        roles = [for role in sort(keys(local.postgres_roles)) : {
          name           = role
          ensure         = "present"
          login          = true
          passwordSecret = { name = "role-${replace(role, "_", "-")}" }
        }]
      }

      storage = {
        size = var.postgres_storage_size
        # -retain: a volume outlives its PVC, and so the cluster, should either be deleted
        storageClass = "vultr-block-storage-retain"
      }

      # Per instance. On ogrodje-one the primary used ~315 MB, at most 331 MB in a week, the replicas 80-130 MB; the
      # limit is a safeguard at ~3x that
      resources = {
        requests = { cpu = "100m", memory = "384Mi" }
        limits   = { memory = "1Gi" }
      }

      # The primary and the replica never on one node (required, not CNPG's preferred), so a node that goes takes one
      affinity = {
        nodeSelector          = { "ogrodje.si/pool" = local.pool }
        enablePodAntiAffinity = true
        podAntiAffinityType   = "required"
      }

      # Its WAL archived, and its base backups made, by the Barman Cloud plugin, into the store (backups.tf)
      plugins = [{
        name          = "barman-cloud.cloudnative-pg.io"
        isWALArchiver = true
        parameters    = { barmanObjectName = local.backups_store }
      }]
    }
  }

  wait {
    condition {
      type   = "Ready"
      status = "True"
    }
  }

  timeouts {
    create = "20m"
    update = "20m"
  }

  depends_on = [helm_release.cnpg]
}

# The databases, each owned by its role. Removing one here leaves it in Postgres (retain): dropping it is a deliberate
# `ensure = "absent"` first
resource "kubernetes_manifest" "database" {
  for_each = local.postgres_databases

  manifest = {
    apiVersion = "postgresql.cnpg.io/v1"
    kind       = "Database"
    metadata = {
      name      = replace(each.key, "_", "-")
      namespace = local.postgres_namespace
    }
    spec = {
      cluster               = { name = local.postgres_cluster }
      name                  = each.key
      owner                 = each.value
      ensure                = "present"
      databaseReclaimPolicy = "retain"
    }
  }

  wait {
    fields = { "status.applied" = "true" }
  }

  depends_on = [kubernetes_manifest.main_cluster]
}
