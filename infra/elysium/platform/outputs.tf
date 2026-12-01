# What's handy to know, none of it secret

output "postgres_host" {
  description = "main-cluster's primary, where the apps connect (5432); -ro and -r are the replicas"
  value       = "${local.postgres_cluster}-rw.${local.postgres_namespace}.svc.cluster.local"
}

output "postgres_databases" {
  description = "Each database and the role that owns it"
  value       = local.postgres_databases
}
