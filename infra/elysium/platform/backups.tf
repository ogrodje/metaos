# main-cluster's backups (../README.md, Postgres): CNPG's Barman Cloud plugin archives its WAL as it's written and a
# base backup every night to Cloud Storage, ogrodje-metaos-pg-backups (../../gcp/backups.tf), off Vultr, so any moment of
# the last 30 days can be restored. Its key is the Secret backups-gcs (set_secrets.sh, ELYSIUM_PG_BACKUPS_KEY).

# What the plugin and the operator talk over takes certificates, which cert-manager makes. With its CRDs, which it
# keeps up to date itself (crds.enabled)
resource "helm_release" "cert_manager" {
  name             = "cert-manager"
  namespace        = "cert-manager"
  create_namespace = true
  repository       = "https://charts.jetstack.io"
  chart            = "cert-manager"
  version          = "v1.21.3"
  wait             = true

  values = [yamlencode({
    crds            = { enabled = true }
    nodeSelector    = { "ogrodje.si/pool" = local.pool }
    webhook         = { nodeSelector = { "ogrodje.si/pool" = local.pool } }
    cainjector      = { nodeSelector = { "ogrodje.si/pool" = local.pool } }
    startupapicheck = { nodeSelector = { "ogrodje.si/pool" = local.pool } }
  })]
}

# The plugin, beside the operator, in its namespace, as it has to be. It runs as a sidecar in each instance's pod too
resource "helm_release" "barman_cloud" {
  name       = "barman-cloud"
  namespace  = helm_release.cnpg.namespace
  repository = "https://cloudnative-pg.github.io/charts"
  chart      = "plugin-barman-cloud"
  version    = "0.9.0" # plugin v0.16.0
  wait       = true

  values = [yamlencode({
    nodeSelector = { "ogrodje.si/pool" = local.pool }
  })]

  depends_on = [helm_release.cert_manager]
}

locals {
  backups_store = "main-cluster-backups"
}

# Where the backups go, and how long they're kept: the base backups and the WAL to recover any moment from them
resource "kubernetes_manifest" "backups_store" {
  manifest = {
    apiVersion = "barmancloud.cnpg.io/v1"
    kind       = "ObjectStore"
    metadata = {
      name      = local.backups_store
      namespace = local.postgres_namespace
    }
    spec = {
      retentionPolicy = "30d"
      configuration = {
        destinationPath = "gs://ogrodje-metaos-pg-backups/elysium"
        googleCredentials = {
          applicationCredentials = { name = "backups-gcs", key = "credentials.json" }
        }
        wal  = { compression = "gzip" }
        data = { compression = "gzip" }
      }
    }
  }

  depends_on = [helm_release.barman_cloud]
}

# A base backup every night at 02:00 UTC, and one as soon as this is made. It's the cluster's, so deleting the
# ScheduledBackup leaves the backups it made
resource "kubernetes_manifest" "nightly_backup" {
  manifest = {
    apiVersion = "postgresql.cnpg.io/v1"
    kind       = "ScheduledBackup"
    metadata = {
      name      = "main-cluster-nightly"
      namespace = local.postgres_namespace
    }
    spec = {
      cluster              = { name = local.postgres_cluster }
      schedule             = "0 0 2 * * *"
      immediate            = true
      backupOwnerReference = "cluster"
      method               = "plugin"
      pluginConfiguration  = { name = "barman-cloud.cloudnative-pg.io" }
    }
  }

  depends_on = [kubernetes_manifest.main_cluster]
}
