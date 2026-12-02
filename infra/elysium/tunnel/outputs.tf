# What's handy to know, none of it secret

output "tunnel_cname" {
  description = "What ogrodje.si's names point at to go through the tunnel (../../cloudflare/dns.tf): proxied CNAMEs"
  value       = "${cloudflare_zero_trust_tunnel_cloudflared.ogrodje_si.id}.cfargotunnel.com"
}
