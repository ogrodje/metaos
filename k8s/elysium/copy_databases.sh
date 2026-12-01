#!/usr/bin/env bash
# Production's databases, from ogrodje-one's main-cluster to Elysium's (infra/elysium/README.md, "Moving MetaOS"): each
# dropped on Elysium, made again for its role, and restored from pg_dump's archive of ogrodje-one's, streamed through
# kubectl and never on disk, in one transaction; then every table's rows counted on both sides. Only while nothing on
# Elysium uses them (the stack not there yet, or scaled to none): it refuses a database with connections.
#
#   k8s/elysium/copy_databases.sh [--live] [database...]   all five by default
#
# ogrodje-one's pg_dump is a snapshot of each database as it was when it started, and its rows are counted after: for
# the cutover, MetaOS there is stopped first, so nothing's written after it and they're the same. --live while it runs
# (the rehearsal): a table written to since has more rows there, which is said, not refused.
#
# FROM_KUBECONFIG is ogrodje-one's (over Tailscale, ~/.kube/config by default), TO_KUBECONFIG Elysium's (~/.kube/elysium,
# just elysium-kubeconfig). Both run Postgres 18.
set -euo pipefail

from=(kubectl --kubeconfig "${FROM_KUBECONFIG:-$HOME/.kube/config}" -n pg)
to=(kubectl --kubeconfig "${TO_KUBECONFIG:-$HOME/.kube/elysium}" -n pg)
[[ $("${to[@]}" config current-context) == vke-* ]] || { echo "TO_KUBECONFIG isn't Elysium's" >&2; exit 1; }
[[ $("${from[@]}" config current-context) != vke-* ]] || { echo "FROM_KUBECONFIG is Elysium's, not ogrodje-one's" >&2; exit 1; }

# Each database's owner, as on ogrodje-one (k8s/set_secrets.sh) and Elysium (infra/elysium/platform/postgres.tf)
owner() {
  case "$1" in
    metaos | metaos_keycloak | metaos_unleash) echo "$1" ;;
    metaos_temporal | metaos_temporal_visibility) echo metaos_temporal ;;
    *) echo "Not one of MetaOS's databases: $1" >&2; return 1 ;;
  esac
}

live=false
if [ "${1:-}" = --live ]; then live=true; shift; fi
databases=("$@")
[ ${#databases[@]} -gt 0 ] || databases=(metaos metaos_keycloak metaos_temporal metaos_temporal_visibility metaos_unleash)
for db in "${databases[@]}"; do owner "$db" >/dev/null; done

primary() { "$@" get pod -l cnpg.io/cluster=main-cluster,cnpg.io/instanceRole=primary -o jsonpath='{.items[0].metadata.name}'; }
src=$(primary "${from[@]}")
dst=$(primary "${to[@]}")
psql_from() { "${from[@]}" exec -i "$src" -c postgres -- psql -U postgres -v ON_ERROR_STOP=1 -Atq "$@"; }
psql_to() { "${to[@]}" exec -i "$dst" -c postgres -- psql -U postgres -v ON_ERROR_STOP=1 -Atq "$@"; }

# Every table's rows, schema.table|count, in order
counts() {
  "$1" -d "$2" <<'SQL'
SELECT format('SELECT %L || ''|'' || count(*) FROM %I.%I', schemaname || '.' || tablename, schemaname, tablename)
  FROM pg_tables WHERE schemaname NOT IN ('pg_catalog', 'information_schema') ORDER BY schemaname, tablename \gexec
SQL
}

for db in "${databases[@]}"; do
  busy=$(psql_to -d postgres -c "SELECT count(*) FROM pg_stat_activity WHERE datname = '$db' AND pid <> pg_backend_pid()")
  if [ "$busy" != 0 ]; then
    echo "$db has $busy connections on Elysium: kubectl -n metaos-prod scale deployment --all --replicas=0" >&2
    exit 1
  fi
done

for db in "${databases[@]}"; do
  role=$(owner "$db")
  echo "$db: dropping and making it again on Elysium, owned by $role"
  # main-cluster's Database resources make a missing one again, so it may be there already by the CREATE
  psql_to -d postgres <<SQL
DROP DATABASE IF EXISTS $db;
SELECT format('CREATE DATABASE %I OWNER %I', '$db', '$role')
  WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = '$db') \gexec
SQL
  echo "$db: copying"
  "${from[@]}" exec "$src" -c postgres -- pg_dump -U postgres --format=custom --dbname="$db" \
    | "${to[@]}" exec -i "$dst" -c postgres -- pg_restore -U postgres --dbname="$db" --single-transaction --exit-on-error
  if difference=$(diff <(counts psql_from "$db") <(counts psql_to "$db")); then
    echo "$db: $(counts psql_to "$db" | wc -l | tr -d ' ') tables, each with as many rows as on ogrodje-one"
  elif $live; then
    echo "$db: written to on ogrodje-one since its dump (ogrodje-one <, Elysium >):"
    echo "$difference"
  else
    echo "$db: the row counts differ (ogrodje-one <, Elysium >):" >&2
    echo "$difference" >&2
    exit 1
  fi
done
