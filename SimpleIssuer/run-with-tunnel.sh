#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ENV_FILE="${SCRIPT_DIR}/.tunnel.env"

is_allowed_env_key() {
  case "$1" in
    TUNNEL_PROVIDER|HOST|PORT|ISSUER_BASE_URL|CLOUDFLARE_TUNNEL_NAME|CLOUDFLARE_TUNNEL_TOKEN|NGROK_DOMAIN|ALLOW_UNTRUSTED_WALLETS|DATA_DIR|TRUSTED_PROXIES)
      return 0
      ;;
    *)
      return 1
      ;;
  esac
}

load_tunnel_env() {
  local file="$1"
  [ -f "$file" ] || return 0
  local line_num=0
  local raw_line key val
  while IFS= read -r raw_line || [ -n "$raw_line" ]; do
    line_num=$((line_num + 1))
    # Strip trailing CR for CRLF files and leading/trailing whitespace.
    raw_line="${raw_line%$'\r'}"
    raw_line="${raw_line#"${raw_line%%[![:space:]]*}"}"
    raw_line="${raw_line%"${raw_line##*[![:space:]]}"}"
    if [ -z "$raw_line" ] || [[ "$raw_line" == \#* ]]; then
      continue
    fi
    if [[ "$raw_line" != *=* ]]; then
      echo "Error: invalid line ${line_num} in ${file} (expected KEY=VALUE)" >&2
      exit 1
    fi
    key="${raw_line%%=*}"
    val="${raw_line#*=}"
    key="${key%"${key##*[![:space:]]}"}"
    val="${val#"${val%%[![:space:]]*}"}"
    if ! is_allowed_env_key "$key"; then
      echo "Error: unknown key '${key}' on line ${line_num} of ${file}" >&2
      exit 1
    fi
    if [ "${#val}" -ge 2 ]; then
      if [[ "$val" == \"*\" ]] || [[ "$val" == \'*\' ]]; then
        val="${val:1:${#val}-2}"
      fi
    fi
    # Explicitly set environment variables take precedence over .tunnel.env.
    if [ -z "${!key+x}" ]; then
      printf -v "$key" '%s' "$val"
    fi
  done <"$file"
}

load_tunnel_env "$ENV_FILE"

TUNNEL_PROVIDER="${TUNNEL_PROVIDER:-auto}"
HOST="${HOST:-127.0.0.1}"
PORT="${PORT:-8080}"
ISSUER_BASE_URL="${ISSUER_BASE_URL:-}"
CLOUDFLARE_TUNNEL_NAME="${CLOUDFLARE_TUNNEL_NAME:-}"
CLOUDFLARE_TUNNEL_TOKEN="${CLOUDFLARE_TUNNEL_TOKEN:-}"
NGROK_DOMAIN="${NGROK_DOMAIN:-}"

if ! [[ "$PORT" =~ ^[0-9]+$ ]] || [ "$PORT" -lt 1 ] || [ "$PORT" -gt 65535 ]; then
  echo "Error: PORT must be an integer in 1..65535 (got '$PORT')" >&2
  exit 1
fi

case "$TUNNEL_PROVIDER" in
  auto|cloudflare-named|tailscale|ngrok|cloudflare-quick) ;;
  *)
    echo "Error: invalid TUNNEL_PROVIDER '$TUNNEL_PROVIDER' (expected auto, cloudflare-named, tailscale, ngrok, or cloudflare-quick)" >&2
    exit 1
    ;;
esac

if [ -n "$ISSUER_BASE_URL" ]; then
  ISSUER_BASE_URL="${ISSUER_BASE_URL%/}"
  if ! [[ "$ISSUER_BASE_URL" =~ ^https://[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?(:[0-9]{1,5})?$ ]] || [[ "$ISSUER_BASE_URL" == *..* ]]; then
    echo "Error: ISSUER_BASE_URL must be an https:// origin without path, query, or fragment (got '$ISSUER_BASE_URL')" >&2
    exit 1
  fi
fi

validate_hostname() {
  local value="$1"
  local label="$2"
  if ! [[ "$value" =~ ^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$ ]] || [[ "$value" == *..* ]]; then
    echo "Error: invalid ${label} '${value}'" >&2
    exit 1
  fi
}

if [ -n "$NGROK_DOMAIN" ]; then
  validate_hostname "$NGROK_DOMAIN" "NGROK_DOMAIN"
fi

if [ -n "$CLOUDFLARE_TUNNEL_NAME" ]; then
  if ! [[ "$CLOUDFLARE_TUNNEL_NAME" =~ ^[A-Za-z0-9._-]+$ ]]; then
    echo "Error: invalid CLOUDFLARE_TUNNEL_NAME '$CLOUDFLARE_TUNNEL_NAME'" >&2
    exit 1
  fi
fi

if [ "$TUNNEL_PROVIDER" = "auto" ]; then
  if [ -n "$CLOUDFLARE_TUNNEL_TOKEN" ] || [ -n "$CLOUDFLARE_TUNNEL_NAME" ]; then
    TUNNEL_PROVIDER="cloudflare-named"
  elif [ -n "$NGROK_DOMAIN" ]; then
    TUNNEL_PROVIDER="ngrok"
  else
    TUNNEL_PROVIDER="cloudflare-quick"
  fi
fi

umask 077
TUNNEL_LOG="$(mktemp)"
chmod 600 "$TUNNEL_LOG"
TUNNEL_PID=""
cleanup() {
  if [ -n "$TUNNEL_PID" ]; then
    kill "$TUNNEL_PID" >/dev/null 2>&1 || true
    wait "$TUNNEL_PID" >/dev/null 2>&1 || true
  fi
  rm -f "$TUNNEL_LOG"
}
trap cleanup EXIT INT TERM

wait_for_tunnel_alive() {
  local label="$1"
  local checks="${2:-4}"
  for _ in $(seq 1 "$checks"); do
    if ! kill -0 "$TUNNEL_PID" >/dev/null 2>&1; then
      echo "Error: ${label} exited unexpectedly:" >&2
      cat "$TUNNEL_LOG" >&2
      exit 1
    fi
    sleep 0.5
  done
}

TUNNEL_URL=""
case "$TUNNEL_PROVIDER" in
  cloudflare-named)
    if ! command -v cloudflared >/dev/null 2>&1; then
      echo "Error: 'cloudflared' is not installed." >&2
      echo "Install it from https://developers.cloudflare.com/cloudflare-one/connections/connect-networks/downloads/" >&2
      exit 1
    fi
    if [ -z "$ISSUER_BASE_URL" ]; then
      echo "Error: ISSUER_BASE_URL (e.g. https://issuer.example.com) is required for cloudflare-named" >&2
      exit 1
    fi
    if [ -z "$CLOUDFLARE_TUNNEL_TOKEN" ] && [ -z "$CLOUDFLARE_TUNNEL_NAME" ]; then
      echo "Error: set CLOUDFLARE_TUNNEL_NAME or CLOUDFLARE_TUNNEL_TOKEN for cloudflare-named" >&2
      exit 1
    fi
    echo "Starting Cloudflare named tunnel for ${ISSUER_BASE_URL} -> http://127.0.0.1:${PORT} ..."
    if [ -n "$CLOUDFLARE_TUNNEL_TOKEN" ]; then
      # Pass token via environment so it does not appear in process argument lists.
      TUNNEL_TOKEN="$CLOUDFLARE_TUNNEL_TOKEN" cloudflared tunnel --no-autoupdate run >"$TUNNEL_LOG" 2>&1 &
    else
      cloudflared tunnel --no-autoupdate --url "http://127.0.0.1:${PORT}" run "$CLOUDFLARE_TUNNEL_NAME" >"$TUNNEL_LOG" 2>&1 &
    fi
    TUNNEL_PID=$!
    for _ in $(seq 1 30); do
      if ! kill -0 "$TUNNEL_PID" >/dev/null 2>&1; then
        echo "Error: cloudflared exited unexpectedly:" >&2
        cat "$TUNNEL_LOG" >&2
        exit 1
      fi
      if grep -q "Registered tunnel connection" "$TUNNEL_LOG" 2>/dev/null; then
        break
      fi
      sleep 0.5
    done
    TUNNEL_URL="$ISSUER_BASE_URL"
    ;;

  tailscale)
    if ! command -v tailscale >/dev/null 2>&1; then
      echo "Error: 'tailscale' is not installed." >&2
      echo "Install it from https://tailscale.com/download" >&2
      exit 1
    fi
    TS_STATUS_JSON="$(tailscale status --json)"
    if command -v python3 >/dev/null 2>&1; then
      TS_HOST="$(printf '%s' "$TS_STATUS_JSON" | python3 -c 'import json, sys; print((json.load(sys.stdin).get("Self") or {}).get("DNSName", "").rstrip("."))')"
    else
      TS_HOST="$(printf '%s' "$TS_STATUS_JSON" | sed -n '/"Self"[[:space:]]*:/,/}/s/.*"DNSName"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n 1 | sed 's/\.$//')"
    fi
    if [ -z "$TS_HOST" ]; then
      echo "Error: could not determine Tailscale MagicDNS hostname (is Tailscale logged in with MagicDNS enabled?)" >&2
      exit 1
    fi
    validate_hostname "$TS_HOST" "Tailscale DNSName"
    echo "Starting Tailscale Funnel at https://${TS_HOST} -> http://127.0.0.1:${PORT} ..."
    tailscale funnel "http://127.0.0.1:${PORT}" >"$TUNNEL_LOG" 2>&1 &
    TUNNEL_PID=$!
    wait_for_tunnel_alive "tailscale funnel" 4
    TUNNEL_URL="https://${TS_HOST}"
    ;;

  ngrok)
    if ! command -v ngrok >/dev/null 2>&1; then
      echo "Error: 'ngrok' is not installed." >&2
      echo "Install it from https://ngrok.com/download" >&2
      exit 1
    fi
    if [ -z "$NGROK_DOMAIN" ]; then
      echo "Error: NGROK_DOMAIN (e.g. your-domain.ngrok-free.app) is required for ngrok" >&2
      exit 1
    fi
    echo "Starting ngrok tunnel at https://${NGROK_DOMAIN} -> http://127.0.0.1:${PORT} ..."
    ngrok http --domain="$NGROK_DOMAIN" --log=stdout "http://127.0.0.1:${PORT}" >"$TUNNEL_LOG" 2>&1 &
    TUNNEL_PID=$!
    wait_for_tunnel_alive "ngrok" 4
    TUNNEL_URL="https://${NGROK_DOMAIN}"
    ;;

  cloudflare-quick)
    if ! command -v cloudflared >/dev/null 2>&1; then
      echo "Error: 'cloudflared' is not installed." >&2
      echo "Install it from https://developers.cloudflare.com/cloudflare-one/connections/connect-networks/downloads/" >&2
      exit 1
    fi
    echo "Note: Cloudflare Quick Tunnels assign a random *.trycloudflare.com hostname on each run."
    echo "To reuse a fixed hostname, configure Tailscale Funnel, a Cloudflare Named Tunnel, or an ngrok static domain in .tunnel.env (see README.md)."
    echo "Starting Cloudflare quick tunnel to http://127.0.0.1:${PORT} ..."
    cloudflared tunnel --no-autoupdate --url "http://127.0.0.1:${PORT}" >"$TUNNEL_LOG" 2>&1 &
    TUNNEL_PID=$!
    for _ in $(seq 1 60); do
      if ! kill -0 "$TUNNEL_PID" >/dev/null 2>&1; then
        echo "Error: cloudflared exited unexpectedly:" >&2
        cat "$TUNNEL_LOG" >&2
        exit 1
      fi
      TUNNEL_URL="$(grep -Eo 'https://[a-z0-9-]+\.trycloudflare\.com' "$TUNNEL_LOG" | head -n 1 || true)"
      if [ -n "$TUNNEL_URL" ]; then
        break
      fi
      sleep 0.5
    done
    if [ -z "$TUNNEL_URL" ]; then
      echo "Error: timed out waiting for trycloudflare.com URL:" >&2
      cat "$TUNNEL_LOG" >&2
      exit 1
    fi
    ;;
esac

echo "Tunnel ready: ${TUNNEL_URL}"
cd "$SCRIPT_DIR"
export HOST
export PORT
export ISSUER_BASE_URL="$TUNNEL_URL"
if [ -n "${ALLOW_UNTRUSTED_WALLETS:-}" ]; then export ALLOW_UNTRUSTED_WALLETS; fi
if [ -n "${DATA_DIR:-}" ]; then export DATA_DIR; fi
if [ -n "${TRUSTED_PROXIES:-}" ]; then export TRUSTED_PROXIES; fi
./gradlew --no-daemon run
