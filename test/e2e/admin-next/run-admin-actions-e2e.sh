#!/bin/bash
# run-admin-actions-e2e.sh — start the PRODUCTION server binary (production-default flags, loopback plaintext,
# -admin-ui = admin-next/dist) and run admin-actions-e2e.mjs against it. No device is involved: the script pairs a
# never-connecting device through the public pairing API so the pages get a device row and a target scope.
#
# usage: run-admin-actions-e2e.sh <repo> <server-bin> <pw-dir> <work-dir(tmpfs)> <evidence-dir> [port] [cb-port]
# env:   PLAYWRIGHT_BROWSERS_PATH / LD_LIBRARY_PATH / TMPDIR for the headless browser are the caller's job.
set -euo pipefail
REPO="${1:?repo}"; BIN="${2:?server binary}"; PW="${3:?dir with node_modules/playwright}"; WORK="${4:?work dir (tmpfs)}"; OUT="${5:?evidence dir}"
PORT="${6:-8471}"; CBPORT="${7:-18464}"
mkdir -p "$WORK" "$OUT"
[ -x "$BIN" ] || { echo "FATAL: server binary not executable: $BIN"; exit 2; }
[ -d "$REPO/admin-next/dist/assets" ] || { echo "FATAL: admin-next/dist not built"; exit 2; }
# No global -callback-url: production default is "no global receiver, deliver per-robot bindings only" (infra/prod/server.env.example).
# The signing secret is set so that deliveries are not held pending for a missing secret.
ARGS=(-listen "127.0.0.1:$PORT" -db "$WORK/e2e.db" -admin-ui "$REPO/admin-next/dist" -callback-secret "e2e-throwaway-secret")
AT="$("$BIN" "${ARGS[@]}" -issue-admin-token 2>>"$OUT/server.log" | sed -n 's/^ADMIN_TOKEN=//p')"
APT="$("$BIN" "${ARGS[@]}" -issue-approver-token 2>>"$OUT/server.log" | sed -n 's/^APPROVER_TOKEN=//p')"
[ -n "$AT" ] && [ -n "$APT" ] || { echo "FATAL: token issuance failed"; tail -n 5 "$OUT/server.log"; exit 1; }
"$BIN" "${ARGS[@]}" >>"$OUT/server.log" 2>&1 < /dev/null &
SRV=$!
trap 'kill $SRV 2>/dev/null || true' EXIT
for _ in $(seq 1 60); do curl -sf --max-time 2 "http://127.0.0.1:$PORT/healthz" >/dev/null 2>&1 && break; sleep 0.25; done
curl -s --max-time 3 "http://127.0.0.1:$PORT/readyz" | grep -q '"readiness":"ready"' || { echo "FATAL: server not ready"; tail -n 5 "$OUT/server.log"; exit 1; }
echo "server ready: binary=$BIN port=$PORT ui=$REPO/admin-next/dist"
# ESM resolves `playwright` from the script's own directory: run the copy inside $PW (same as admin-e2e.mjs).
E2E_SCRIPT="${WT_E2E_SCRIPT:-admin-actions-e2e.mjs}"
cp "$REPO/test/e2e/admin-next/$E2E_SCRIPT" "$PW/$E2E_SCRIPT"
cd "$PW"
RC=0
WT_BASE="http://127.0.0.1:$PORT" WT_AT="$AT" WT_APT="$APT" WT_CB_PORT="$CBPORT" \
WT_SRC="$REPO/admin-next/src" WT_OUT="$OUT" node "$PW/$E2E_SCRIPT" || RC=$?
echo "e2e rc=$RC"
exit $RC
