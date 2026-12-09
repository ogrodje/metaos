# MetaOS's client scopes. Each puts a MetaOS URL into the token's audience, which MetaOS checks. Each has its roles (the
# role scope mappings): metaos-user, staff, for metaos:read and metaos:write; metaos-member, every member's, for
# metaos:account, so that /graphql takes a member's token, e.g. for `me`; and both for mcp:tools, as members use a few
# tools (OG-109), and a client registered through DCR, without full scope, puts in a token only the roles its scopes
# map: staff's would lose metaos-user without it. Those don't keep a scope out of a token: a client's default scopes
# are in every user's, so a member's token from metaos-ui has metaos:read and metaos:write too (seen on a real one).
# MetaOS decides what each may do: staff's tokens have metaos-user as well as the scope (approvedFor in Security.kt),
# members' get only their tools and what's theirs (memberFor, Members.kt).
locals {
  scopes = {
    "mcp:tools" = {
      description         = "Access to the MetaOS MCP server tools"
      consent_screen_text = "Use MetaOS tools on your behalf"
      consent_screen      = true
      mapper              = "metaos-mcp-audience"
      audience            = var.metaos_mcp_url
      roles               = [keycloak_role.metaos_user.id, keycloak_role.metaos_member.id]
    }
    "metaos:read" = {
      description         = "Read MetaOS through its GraphQL API"
      consent_screen_text = null
      consent_screen      = false
      mapper              = "metaos-api-audience"
      audience            = var.metaos_api_url
      roles               = [keycloak_role.metaos_user.id]
    }
    "metaos:account" = {
      description         = "Sign in to MetaOS through its GraphQL API, as a member"
      consent_screen_text = null
      consent_screen      = false
      mapper              = "metaos-api-audience"
      audience            = var.metaos_api_url
      roles               = [keycloak_role.metaos_member.id]
    }
    "metaos:write" = {
      description         = "Change MetaOS through its GraphQL API"
      consent_screen_text = null
      consent_screen      = false
      mapper              = "metaos-api-audience"
      audience            = var.metaos_api_url
      roles               = [keycloak_role.metaos_user.id]
    }
  }
}

resource "keycloak_openid_client_scope" "metaos" {
  for_each = local.scopes

  realm_id               = keycloak_realm.metaos.id
  name                   = each.key
  description            = each.value.description
  include_in_token_scope = true
  consent_screen_text    = each.value.consent_screen_text
}

resource "keycloak_openid_audience_protocol_mapper" "metaos" {
  for_each = local.scopes

  realm_id                   = keycloak_realm.metaos.id
  client_scope_id            = keycloak_openid_client_scope.metaos[each.key].id
  name                       = each.value.mapper
  included_custom_audience   = each.value.audience
  add_to_access_token        = true
  add_to_token_introspection = true
  add_to_id_token            = false
}

resource "keycloak_generic_role_mapper" "metaos_scope_needs_approval" {
  for_each = { for scope, about in local.scopes : scope => about.roles[0] }

  realm_id        = keycloak_realm.metaos.id
  client_scope_id = keycloak_openid_client_scope.metaos[each.key].id
  role_id         = each.value
}

# The scopes' other roles: mcp:tools's metaos-member, as members use a few tools too
resource "keycloak_generic_role_mapper" "metaos_scope_roles" {
  for_each = merge([
    for scope, about in local.scopes : { for role in slice(about.roles, 1, length(about.roles)) : "${scope} ${role}" => { scope = scope, role = role } }
  ]...)

  realm_id        = keycloak_realm.metaos.id
  client_scope_id = keycloak_openid_client_scope.metaos[each.value.scope].id
  role_id         = each.value.role
}

# MCP clients registering themselves get mcp:tools when they ask for it. metaos:read and metaos:write are metaos-ui's
# own, not realm defaults, as a client that registers itself may ask for any realm default.
resource "keycloak_realm_optional_client_scopes" "metaos" {
  realm_id = keycloak_realm.metaos.id
  optional_scopes = [
    "address", "phone", "offline_access", "microprofile-jwt", "organization",
    keycloak_openid_client_scope.metaos["mcp:tools"].name,
  ]
}
