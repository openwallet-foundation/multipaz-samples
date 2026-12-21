#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
HOST="${HOST:-127.0.0.1}"
PORT="${PORT:-8080}"

if ! [[ "$PORT" =~ ^[0-9]+$ ]] || [ "$PORT" -lt 1 ] || [ "$PORT" -gt 65535 ]; then
  echo "Error: PORT must be an integer in 1..65535 (got '$PORT')" >&2
  exit 1
fi

if ! command -v cloudflared >/dev/null 2>&1; then
  echo "Error: 'cloudflared' is not installed." >&2
  echo "Install it from https://developers.cloudflare.com/cloudflare-one/connections/connect-networks/downloads/" >&2
  exit 1
fi

TUNNEL_LOG="$(mktemp)"
CF_PID=""
cleanup() {
  if [ -n "$CF_PID" ]; then
    kill "$CF_PID" >/dev/null 2>&1 || true
    wait "$CF_PID" >/dev/null 2>&1 || true
  fi
  rm -f "$TUNNEL_LOG"
}
trap cleanup EXIT INT TERM

echo "Starting Cloudflare quick tunnel to http://127.0.0.1:${PORT} ..."
cloudflared tunnel --no-autoupdate --url "http://127.0.0.1:${PORT}" >"$TUNNEL_LOG" 2>&1 &
CF_PID=$!

TUNNEL_URL=""
for _ in $(seq 1 60); do
  if ! kill -0 "$CF_PID" >/dev/null 2>&1; then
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

echo "Tunnel ready: ${TUNNEL_URL}"
cd "$SCRIPT_DIR"
export HOST
export PORT
export ISSUER_BASE_URL="$TUNNEL_URL"
./gradlew --no-daemon run
