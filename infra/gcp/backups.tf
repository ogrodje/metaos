# Postgres' backups: Elysium's main-cluster (../elysium/platform/backups.tf) writes its base backups and its WAL here,
# with CNPG's Barman Cloud plugin, for point-in-time recovery. Off Vultr, so losing the cluster, its volumes or the
# Vultr account doesn't lose them too. Its service account can use the files in this bucket and nothing else; its key
# is made by hand (`just pg-backups-key`), so none is in this state.
resource "google_storage_bucket" "pg_backups" {
  name                        = "ogrodje-metaos-pg-backups"
  location                    = "EUROPE-WEST3"
  storage_class               = "STANDARD"
  uniform_bucket_level_access = true
  public_access_prevention    = "enforced"
  labels                      = { app = "metaos", env = "prod", purpose = "postgres-backups" }

  # Barman deletes what's past its retention (30 days, the ObjectStore's); a file deleted, by it or by anyone with the
  # key, can still be restored for 30 days more
  soft_delete_policy {
    retention_duration_seconds = 30 * 86400
  }

  lifecycle_rule {
    action {
      type = "AbortIncompleteMultipartUpload"
    }
    condition {
      age = 7
    }
  }

  lifecycle {
    prevent_destroy = true
  }
}

resource "google_service_account" "pg_backups" {
  account_id   = "metaos-pg-backups"
  display_name = "Postgres backups"
  description  = "Elysium's main-cluster, CNPG's Barman Cloud plugin: its backups in ogrodje-metaos-pg-backups, nothing else"
}

# Its files (write, read, delete what's past retention), and the bucket's own metadata, which Barman checks the bucket
# by (storage.buckets.get, in legacyBucketReader, with listing)
resource "google_storage_bucket_iam_member" "pg_backups" {
  for_each = toset(["roles/storage.objectAdmin", "roles/storage.legacyBucketReader"])

  bucket = google_storage_bucket.pg_backups.name
  role   = each.key
  member = google_service_account.pg_backups.member
}
