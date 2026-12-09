# Fencer (https://app.fencer.dev/a/ogrodje/), Ogrodje's security platform: its Infrastructure Scanning reads the
# project's configuration as service account fencer-scanner, with custom role FencerScannerRole, read-only (its
# permissions are the module's role_permissions.txt: Secret Manager's secrets by name and who reads them, never their
# values; no objects in buckets). Fencer's own module, pinned to v1.0.0's commit, as it says what a third party may
# read: a new version is a change here, its permissions read first. Its key isn't Terraform's (`just fencer-key`),
# and it turns on no APIs, main.tf does.
module "fencer_scanner" {
  source = "git::https://github.com/Fencer-Security/terraform-google-fencer-scanner.git?ref=ac8d23a3194d9b88da90098222d99eb486fb68ba"

  project_id  = local.project
  enable_apis = false
  create_key  = false

  depends_on = [google_project_service.used]
}

output "fencer_scanner_service_account" {
  value = module.fencer_scanner.service_account_email
}
