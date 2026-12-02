# MetaOS's names, proxied: Cloudflare holds their certificates (the cluster has none) and caches what may be cached.
# Since 2026-12-02 they're Elysium's (infra/elysium): its Cloudflare Tunnel, which sends ogrodje.si and
# metaos-auth.ogrodje.si to MetaOS's Services there (infra/elysium/tunnel, its output tunnel_cname). Rolling back to
# ogrodje-one: CNAMEs to ogrodje-one.ogrodje.si, the apex an A record of 78.47.94.128
locals {
  elysium_tunnel = "40a5e91a-45fb-4280-9e8a-70784be1e61b.cfargotunnel.com"
}

# MetaOS's address until OG-59, which Cloudflare redirects to ogrodje.si (redirects.tf), so nothing of it reaches the
# node. Proxied, as the redirect is Cloudflare's
resource "cloudflare_dns_record" "metaos" {
  zone_id = local.zone_id
  name    = "metaos.ogrodje.si"
  type    = "CNAME"
  content = local.elysium_tunnel
  proxied = true
  ttl     = 1
}

# Keycloak
resource "cloudflare_dns_record" "metaos_auth" {
  zone_id = local.zone_id
  name    = "metaos-auth.ogrodje.si"
  type    = "CNAME"
  content = local.elysium_tunnel
  proxied = true
  ttl     = 1
}

# The public bucket of the same name (../gcp), which Google picks by the Host header
resource "cloudflare_dns_record" "media" {
  zone_id = local.zone_id
  name    = "media.ogrodje.si"
  type    = "CNAME"
  content = "c.storage.googleapis.com"
  proxied = true
  ttl     = 1
}

# ogrodje.si itself: MetaOS, since it took over from Netlify's old site (OG-59). A CNAME to the tunnel, flattened, as
# Cloudflare does at a zone's apex; it was an A record of ogrodje-one's address until the move to Elysium. Proxied, so
# Cloudflare answers with its own addresses anyway. Rolling back to Netlify: an A record of 75.2.60.5
resource "cloudflare_dns_record" "apex" {
  zone_id = local.zone_id
  name    = "ogrodje.si"
  type    = "CNAME"
  content = local.elysium_tunnel
  proxied = true
  ttl     = 1
}

# www, which Cloudflare redirects to ogrodje.si (redirects.tf), so nothing of it reaches the cluster. Proxied, as the
# redirect is Cloudflare's. Rolling back to Netlify: CNAME ogrodje.netlify.app
resource "cloudflare_dns_record" "www" {
  zone_id = local.zone_id
  name    = "www.ogrodje.si"
  type    = "CNAME"
  content = local.elysium_tunnel
  proxied = true
  ttl     = 1
}
