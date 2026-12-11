#!/usr/bin/env bash
# The factory's secrets that aren't Terraform's (../../README.md, "What isn't Terraform's": it would keep a copy in its
# state): the LLM providers' keys, which only LiteLLM gets (litellm.tf), and the Linear app's, which only the Linear
# bridge gets (linear-bridge.tf). Idempotent: run it again after one changes, and what reads it restarts. After
# `just infra elysium/factory apply`, which makes the namespace.
#
# From the environment: secretspec.toml's secrets, from Secret Manager, which the devenv shell has (or
# `secretspec run -P default -- infra/elysium/factory/set_secrets.sh`). Into the cluster `just elysium-kubeconfig`
# wrote the kubeconfig of (ELYSIUM_KUBECONFIG, by default ~/.kube/elysium).
#   PROD_ANTHROPIC_API_KEY         a key of the Anthropic workspace the factory spends in, with its spend limit
#   PROD_OPENAI_API_KEY            optional, a key of the OpenAI project the factory spends in, with its budget
#   PROD_ELEVENLABS_API_KEY        optional, an ElevenLabs key for Speech to Text only: the Canvases' voice input
#   ELYSIUM_LINEAR_CLIENT_SECRET   the Linear app Elysium's client secret: the bridge's tokens
#   ELYSIUM_LINEAR_WEBHOOK_SECRET  its webhook's signing secret: what the bridge checks Linear's deliveries with
#   ELYSIUM_GITHUB_TOKEN           elysium-og's token: the bridge's 👀 and answers on pull requests
#   ELYSIUM_SENTRY_TOKEN           optional, the Sentry personal token Elysium Canvas MCP (organization ogrodje): Sentry's
#                                  MCP server for the Canvases, through the bridge
#   ELYSIUM_SENTRY_WEBHOOK_SECRET  optional, with the next: Sentry's internal integration Elysium Canvas MCP's client
#   ELYSIUM_SENTRY_API_TOKEN       secret and token: Sentry's issues as Linear's, and back, in the bridge
#   ELYSIUM_METAOS_CLIENT_SECRET   optional, Keycloak's client elysium's: MetaOS' MCP server for the Canvases, as it
#   ELYSIUM_DISCORD_BOT_TOKEN      optional, the Discord application Elysium's bot token: the bridge on Ogrodje's Discord
#                                  (../README.md, Elysium in Discord); without it, Discord is off
#   GOOGLE_STORAGE_KEY             optional, development's buckets' key (secretspec's dev): the previews' uploads
#   DISCORD_EVENTS_TEST_WEBHOOK    optional, the Discord test channel's webhook: the team Canvas' automation "Daily
#                                  event summary" posts there (canvas-secrets); without it, it stops posting
#   ELYSIUM_FENCER_TOKEN           optional, Fencer's service account Elysium's token (fcr_, MCP access on): the
#                                  Canvases' fencer MCP server (canvas-secrets); without it, they don't get one
#   VULTR_API_KEY                  the Vultr registry's read-only login, vultr-registry, which the Canvas' image is
#                                  pulled with: made once, as one lasts as long as the registry
set -euo pipefail

: "${PROD_ANTHROPIC_API_KEY:?PROD_ANTHROPIC_API_KEY: secretspec set PROD_ANTHROPIC_API_KEY}"
: "${ELYSIUM_LINEAR_CLIENT_SECRET:?ELYSIUM_LINEAR_CLIENT_SECRET: secretspec set ELYSIUM_LINEAR_CLIENT_SECRET}"
: "${ELYSIUM_LINEAR_WEBHOOK_SECRET:?ELYSIUM_LINEAR_WEBHOOK_SECRET: secretspec set ELYSIUM_LINEAR_WEBHOOK_SECRET}"
: "${ELYSIUM_GITHUB_TOKEN:?ELYSIUM_GITHUB_TOKEN: secretspec set ELYSIUM_GITHUB_TOKEN}"

export KUBECONFIG="${ELYSIUM_KUBECONFIG:-$HOME/.kube/elysium}"
NS=factory

kubectl create secret generic llm-providers -n "$NS" \
  --from-literal=ANTHROPIC_API_KEY="$PROD_ANTHROPIC_API_KEY" \
  --from-literal=OPENAI_API_KEY="${PROD_OPENAI_API_KEY:-}" \
  --from-literal=ELEVENLABS_API_KEY="${PROD_ELEVENLABS_API_KEY:-}" \
  --dry-run=client -o yaml | kubectl apply -f -

kubectl create secret generic linear-bridge-linear -n "$NS" \
  --from-literal=LINEAR_CLIENT_SECRET="$ELYSIUM_LINEAR_CLIENT_SECRET" \
  --from-literal=LINEAR_WEBHOOK_SECRET="$ELYSIUM_LINEAR_WEBHOOK_SECRET" \
  --from-literal=GITHUB_TOKEN="$ELYSIUM_GITHUB_TOKEN" \
  --from-literal=METAOS_CLIENT_SECRET="${ELYSIUM_METAOS_CLIENT_SECRET:-}" \
  --from-literal=SENTRY_MCP_TOKEN="${ELYSIUM_SENTRY_TOKEN:-}" \
  --from-literal=SENTRY_WEBHOOK_SECRET="${ELYSIUM_SENTRY_WEBHOOK_SECRET:-}" \
  --from-literal=SENTRY_API_TOKEN="${ELYSIUM_SENTRY_API_TOKEN:-}" \
  --from-literal=DISCORD_BOT_TOKEN="${ELYSIUM_DISCORD_BOT_TOKEN:-}" \
  --dry-run=client -o yaml | kubectl apply -f -

# What canvas-settings gives the Canvases, and nothing else reads (canvas_settings.tf): the Discord webhook the daily
# event summary posts to, the test channel's, as their secret (empty, the next `just canvas-settings` takes it out);
# Fencer's token, as their fencer MCP server's
kubectl create secret generic canvas-secrets -n "$NS" \
  --from-literal=DISCORD_EVENTS_DAILY_WEBHOOK="${DISCORD_EVENTS_TEST_WEBHOOK:-}" \
  --from-literal=FENCER_MCP_TOKEN="${ELYSIUM_FENCER_TOKEN:-}" \
  --dry-run=client -o yaml | kubectl apply -f -

# The previews' (previews.tf): development's buckets, which are for this, and their key, so a preview takes uploads as
# development does; never another bucket's
if [ -n "${GOOGLE_STORAGE_KEY:-}" ]; then
  kubectl create secret generic previews-storage -n previews \
    --from-literal=GOOGLE_STORAGE_KEY="$GOOGLE_STORAGE_KEY" \
    --from-literal=METAOS_STORAGE_BUCKET=ogrodje-metaos-dev \
    --from-literal=METAOS_MEDIA_BUCKET=ogrodje-metaos-public-dev \
    --dry-run=client -o yaml | kubectl apply -f -
fi

# The Vultr registry's (ams.vultrcr.com/ogrodje), read only, for the pods that run our own images: once, as Vultr
# gives a new login each time it's asked and none of them runs out
if ! kubectl get secret vultr-registry -n "$NS" >/dev/null 2>&1; then
  : "${VULTR_API_KEY:?VULTR_API_KEY: secretspec set VULTR_API_KEY}"
  vultr="Authorization: Bearer $VULTR_API_KEY"
  registry=$(curl -sSf -H "$vultr" https://api.vultr.com/v2/registries | jq -r '.registries[] | select(.name == "ogrodje") | .id')
  login=$(mktemp)
  trap 'rm -f "$login"' EXIT
  curl -sSf -X OPTIONS -H "$vultr" \
    "https://api.vultr.com/v2/registry/$registry/docker-credentials?expiry_seconds=0&read_write=false" >"$login"
  kubectl create secret generic vultr-registry -n "$NS" --type=kubernetes.io/dockerconfigjson \
    --from-file=.dockerconfigjson="$login"
fi

for deployment in litellm linear-bridge; do
  kubectl rollout restart "deployment/$deployment" -n "$NS"
done
for deployment in litellm linear-bridge; do
  kubectl rollout status "deployment/$deployment" -n "$NS" --timeout=5m
done
