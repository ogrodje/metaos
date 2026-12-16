# Production: https://metaos-auth.ogrodje.si, for MetaOS at https://ogrodje.si. Its state is in Cloud Storage (../../gcp), as it has the realm in it,
# with any secret that was set.
terraform {
  required_version = ">= 1.9"

  required_providers {
    keycloak = {
      source  = "keycloak/keycloak"
      version = "~> 5.10"
    }
  }

  backend "gcs" {
    bucket = "ogrodje-metaos-tfstate"
    prefix = "keycloak/prod"
  }
}

locals {
  keycloak_url = "https://metaos-auth.ogrodje.si"
}

# Signs in to realm master as an admin: KEYCLOAK_ADMIN_USERNAME and KEYCLOAK_ADMIN_PASSWORD (justfile)
provider "keycloak" {
  url       = local.keycloak_url
  realm     = "master"
  client_id = "admin-cli"
  username  = var.keycloak_admin_username
  password  = var.keycloak_admin_password
}

module "realm" {
  source = "../realm"

  metaos_mcp_url = "https://ogrodje.si/mcp"
  metaos_api_url = "https://ogrodje.si/graphql"
  metaos_ui_url  = "https://ogrodje.si"

  # Google's "Web application" OAuth client "Keycloak" (project ogrodje-metaos), and the Discord application's
  google = {
    client_id = "152555588938-nsui74mmtp8bn9d7d35l01c2krdio4ji.apps.googleusercontent.com"
  }
  discord = {
    client_id = "1561678587650768906"
  }
  google_client_secret  = var.google_client_secret
  discord_client_secret = var.discord_client_secret

  # Ogrodje's mail server, as iva@ogrodje.si (OG-61), with STARTTLS, as Hetzner blocks 25 and 465. Server, port and
  # address are secretspec.toml's KEYCLOAK_SMTP_*, so they change there (`secretspec set`), not here
  smtp = {
    host                  = var.smtp_host
    port                  = var.smtp_port
    starttls              = true
    from                  = var.smtp_email
    from_display_name     = "Iva"
    reply_to              = var.smtp_email
    reply_to_display_name = "Iva"
    username              = var.smtp_email
  }
  smtp_password = var.smtp_password
}

# Elysium's bridge's (infra/keycloak/realm/elysium.tf), into the secrets once:
# `just keycloak output prod -raw elysium_client_secret | secretspec set ELYSIUM_METAOS_CLIENT_SECRET --from-file -`
output "elysium_client_secret" {
  value     = module.realm.elysium_client_secret
  sensitive = true
}

# `just keycloak output prod -raw discord_client_secret | secretspec set PROD_METAOS_DISCORD_CLIENT_SECRET --from-file -`
output "discord_client_secret" {
  value     = module.realm.discord_client_secret
  sensitive = true
}

# The agents' (infra/keycloak/realm/agents.tf), for MetaOS's metaos-secret (k8s/set_secrets.sh):
# `just keycloak output prod -raw agents_client_secret | secretspec set PROD_METAOS_AGENTS_CLIENT_SECRET --from-file -`
output "agents_client_secret" {
  value     = module.realm.agents_client_secret
  sensitive = true
}
