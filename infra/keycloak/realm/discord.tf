# Iva, MetaOS's bot in Ogrodje's Discord (CLAUDE.md, Discord), which acts as whoever used a command there: it finds
# them by their Discord sign-in (the discord identity provider's user ID) and reads their roles, through Keycloak's
# admin API, as this client's service account. It may only read users, not change them, and its tokens get into
# neither /mcp nor /graphql: they carry no MetaOS scope, and its service account isn't staff.
resource "keycloak_openid_client" "metaos_discord" {
  realm_id    = keycloak_realm.metaos.id
  client_id   = "metaos-discord"
  name        = "MetaOS Discord"
  description = "Iva, MetaOS's bot in Discord, finding who used a command by their Discord sign-in"
  enabled     = true

  access_type                  = "CONFIDENTIAL"
  standard_flow_enabled        = false
  implicit_flow_enabled        = false
  direct_access_grants_enabled = false
  service_accounts_enabled     = true
  full_scope_allowed           = true
}

# kc-admin-api, a scope of Keycloak's own, puts the admin API's address (<issuer's host>/admin/realms/metaos) into the
# token's aud, which Keycloak's admin API (26.8.2) wants there: without it, it answers 401 ("Expected audience not
# available in the token"), whatever the roles
resource "keycloak_openid_client_default_scopes" "metaos_discord" {
  realm_id       = keycloak_realm.metaos.id
  client_id      = keycloak_openid_client.metaos_discord.id
  default_scopes = ["basic", "roles", "kc-admin-api"]
}

resource "keycloak_openid_client_optional_scopes" "metaos_discord" {
  realm_id        = keycloak_realm.metaos.id
  client_id       = keycloak_openid_client.metaos_discord.id
  optional_scopes = []
}

data "keycloak_openid_client" "realm_management" {
  realm_id  = keycloak_realm.metaos.id
  client_id = "realm-management"
}

# Reading users, their identity providers' links and their roles: view-users, and query-users to search them
resource "keycloak_openid_client_service_account_role" "metaos_discord" {
  for_each                = toset(["view-users", "query-users"])
  realm_id                = keycloak_realm.metaos.id
  service_account_user_id = keycloak_openid_client.metaos_discord.service_account_user_id
  client_id               = data.keycloak_openid_client.realm_management.id
  role                    = each.key
}

