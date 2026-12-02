# MetaOS's operators' UIs, which were the tailnet's on ogrodje-one (k8s/base's Tailscale Ingresses, which k8s/elysium
# leaves out): Temporal's, which signs no one in, and Unleash's, which has its own users as well. On the factory's
# tunnel, behind Access, as the Canvases and the previews are, for the same people (FACTORY_USERS, a code by email), and
# cloudflared checks Access' token too. Not ogrodje.si's tunnel: that account's (Andraž's) Access isn't ours to manage.
#
#   metaos-temporal.ogrodje.dev  temporal-ui in metaos-prod (k8s/base/deployment-temporal.yaml)
#   metaos-unleash.ogrodje.dev   unleash in metaos-prod (k8s/base/deployment-unleash.yaml; UNLEASH_URL in k8s/elysium)

locals {
  metaos_namespace = "metaos-prod" # k8s/base's

  # Each UI's pods (app, their port, for the NetworkPolicy) and Service
  metaos_uis = {
    temporal = {
      hostname = "metaos-temporal.ogrodje.dev"
      app      = "temporal-ui"
      port     = 8080
      service  = "http://temporal-ui.${local.metaos_namespace}.svc.cluster.local:80"
    }
    unleash = {
      hostname = "metaos-unleash.ogrodje.dev"
      app      = "unleash"
      port     = 4242
      service  = "http://unleash.${local.metaos_namespace}.svc.cluster.local:4242"
    }
  }

  # The tunnel's routes to them (access.tf), each only with Access' token for their application
  metaos_ui_ingress = [for ui in values(local.metaos_uis) : {
    hostname = ui.hostname
    service  = ui.service
    origin_request = {
      access = {
        required  = true
        team_name = local.access_team
        aud_tag   = [cloudflare_zero_trust_access_application.metaos_uis.aud]
      }
    }
  }]
}

resource "cloudflare_zero_trust_access_policy" "metaos_uis" {
  account_id = local.cloudflare_account_id
  name       = "MetaOS's Temporal and Unleash"
  decision   = "allow"
  include    = [for n in local.names : { email = { email = local.users[n].email } }]
}

resource "cloudflare_zero_trust_access_application" "metaos_uis" {
  account_id       = local.cloudflare_account_id
  name             = "MetaOS's Temporal and Unleash"
  type             = "self_hosted"
  domain           = local.metaos_uis.temporal.hostname
  destinations     = [for ui in values(local.metaos_uis) : { type = "public", uri = ui.hostname }]
  session_duration = "24h"

  policies = [{
    id         = cloudflare_zero_trust_access_policy.metaos_uis.id
    precedence = 1
  }]
}

resource "cloudflare_dns_record" "metaos_ui" {
  for_each = local.metaos_uis

  zone_id = local.ogrodje_dev_zone_id
  name    = each.value.hostname
  type    = "CNAME"
  content = "${cloudflare_zero_trust_tunnel_cloudflared.factory.id}.cfargotunnel.com"
  proxied = true
  ttl     = 1
  comment = "MetaOS: ${each.key}'s UI on Elysium, behind Cloudflare Access (metaos: infra/elysium/factory)"
}
