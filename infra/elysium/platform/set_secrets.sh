#!/usr/bin/env bash
# The platform's secrets that aren't Terraform's (../../README.md, "What isn't Terraform's": it would keep a copy in
# its state): the passwords of main-cluster's roles (postgres.tf), the same as the apps use on ogrodje-one
# (k8s/set_secrets.sh), so their own secrets stay as they are. Idempotent: run it again after a password changes, and
# CNPG sets the role's (cnpg.io/reload). The first time, after the namespace pg is there and before the cluster
# (postgres.tf, at its top), whose bootstrap reads role-metaos.
#
# From the environment: secretspec.toml's secrets, from Secret Manager, which the devenv shell has (or
# `secretspec run -P default -- infra/elysium/platform/set_secrets.sh`). Into the cluster `just elysium-kubeconfig`
# wrote the kubeconfig of (ELYSIUM_KUBECONFIG, by default ~/.kube/elysium).
#   PROD_METAOS_DB_PASSWORD    the app's
#   PROD_KEYCLOAK_DB_PASSWORD  Keycloak's
#   PROD_TEMPORAL_DB_PASSWORD  Temporal's
#   PROD_UNLEASH_DB_PASSWORD   Unleash's
#   ELYSIUM_PG_BACKUPS_KEY     the key its backups go to Cloud Storage with (backups.tf, `just pg-backups-key`)
set -euo pipefail

: "${PROD_METAOS_DB_PASSWORD:?}" "${PROD_KEYCLOAK_DB_PASSWORD:?}" "${PROD_TEMPORAL_DB_PASSWORD:?}" "${PROD_UNLEASH_DB_PASSWORD:?}"
: "${ELYSIUM_PG_BACKUPS_KEY:?ELYSIUM_PG_BACKUPS_KEY: just pg-backups-key}"

export KUBECONFIG="${ELYSIUM_KUBECONFIG:-$HOME/.kube/elysium}"
[[ $(kubectl config current-context) == vke-* ]] || { echo "Not Elysium's kubeconfig: just elysium-kubeconfig" >&2; exit 1; }
NS=pg

# role <name> <password>: Secret role-<name, with dashes>, as CNPG takes a role's password, basic-auth
role() {
  kubectl create secret generic "role-${1//_/-}" -n "$NS" --type=kubernetes.io/basic-auth \
    --from-literal=username="$1" --from-literal=password="$2" --dry-run=client -o yaml |
    kubectl label --local -f - cnpg.io/reload=true -o yaml |
    kubectl apply -f -
}

role metaos "$PROD_METAOS_DB_PASSWORD"
role metaos_keycloak "$PROD_KEYCLOAK_DB_PASSWORD"
role metaos_temporal "$PROD_TEMPORAL_DB_PASSWORD"
role metaos_unleash "$PROD_UNLEASH_DB_PASSWORD"

# The backups' key (backups.tf's ObjectStore), service account metaos-pg-backups', which writes to its bucket only
kubectl create secret generic backups-gcs -n "$NS" \
  --from-literal=credentials.json="$ELYSIUM_PG_BACKUPS_KEY" --dry-run=client -o yaml | kubectl apply -f -
