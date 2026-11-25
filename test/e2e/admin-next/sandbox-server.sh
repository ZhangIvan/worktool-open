#!/bin/bash
# sandbox-server.sh — start the PRODUCTION server binary with production-default flags for an E2E run.
# Every experimental flag stays OFF. TLS material and the admin UI dir are inputs.
#
# usage: sandbox-server.sh start|stop|status
# env:   REPO               repo root (required)
#        E2E_DIR            work dir (required); must contain tls/e2e.crt + tls/e2e.key (SAN: localhost)
#        WT_CALLBACK_SECRET any throwaway value (required)
#        WT_BIN             server binary (default: newest local-private/build/wtos-linux-amd64-*)
#        WT_PORT            listen port (default 8463)
#        WT_UI              admin UI dir (default <repo>/admin-next/dist)
#        WT_EXTRA_ARGS      extra launch flags (optional; none are needed for the production-default form)
set -euo pipefail
: "${REPO:?set REPO}"; : "${E2E_DIR:?set E2E_DIR}"; : "${WT_CALLBACK_SECRET:?set WT_CALLBACK_SECRET}"
PORT="${WT_PORT:-8463}"; UI="${WT_UI:-$REPO/admin-next/dist}"
if [ -z "${WT_BIN:-}" ]; then
  WT_BIN="$(ls -t "$REPO"/local-private/build/wtos-linux-amd64-* 2>/dev/null | grep -v '\.sha256$' | head -n 1 || true)"
fi
[ -n "${WT_BIN:-}" ] && [ -x "$WT_BIN" ] || { echo "FATAL: server binary not found (set WT_BIN)"; exit 2; }
NAME="${WT_BIN##*/}"; COMM="${NAME:0:15}" # process akjkkvamm names are truncated to 15 characters
# shellcheck disable=SC2206
ARGS=(-listen "127.0.0.1:$PORT" -tls-cert "$E2E_DIR/tls/e2e.crt" -tls-key "$E2E_DIR/tls/e2e.key"
      -db "$E2E_DIR/e2e.db" -admin-ui "$UI" -callback-url "http://127.0.0.1:8464/cb"
      -callback-secret "$WT_CALLBACK_SECRET" ${WT_EXTRA_ARGS:-})
case "${1:-}" in
  start)
    umask 077; mkdir -p "$E2E_DIR"
    if [ ! -s "$E2E_DIR/tokens.env" ]; then
      "$WT_BIN" "${ARGS[@]}" -issue-admin-token 2>>"$E2E_DIR/server.log" | grep '^ADMIN_TOKEN=' > "$E2E_DIR/tokens.env"
      "$WT_BIN" "${ARGS[@]}" -issue-approver-token 2>>"$E2E_DIR/server.log" | grep '^APPROVER_TOKEN=' >> "$E2E_DIR/tokens.env"
    fi
    [ -s "$E2E_DIR/tokens.env" ] || { echo "FATAL: token issuance failed"; tail -n 5 "$E2E_DIR/server.log"; exit 1; }
    cd "$E2E_DIR" && ( setsid nohup "$WT_BIN" "${ARGS[@]}" >> "$E2E_DIR/server.log" 2>&1 < /dev/null & )
    for _ in $(seq 1 40); do curl -skf --max-time 2 "https://127.0.0.1:$PORT/healthz" >/dev/null 2>&1 && break; sleep 0.25; done
    if curl -sk --max-time 3 "https://127.0.0.1:$PORT/readyz" | grep -q '"readiness":"ready"'; then
      echo "server ready (binary $NAME, port $PORT)"
    else
      echo "server NOT ready"; tail -n 5 "$E2E_DIR/server.log"; exit 1
    fi ;;
  stop)
    if pkill -x "$COMM"; then echo "server stopped"; else echo "server not running"; fi ;;
  status)
    curl -sk --max-time 3 "https://127.0.0.1:$PORT/healthz" || true; echo ;;
  *)
    echo "usage: sandbox-server.sh start|stop|status"; exit 2 ;;
esac
