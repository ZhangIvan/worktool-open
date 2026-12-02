#!/bin/bash
# run-admin-capture-e2e.sh — start the PRODUCTION server binary with the capture-observation flags enabled and run
# admin-capture-e2e.mjs against it (the enabled-state companion of run-admin-actions-e2e.sh, which keeps the
# production-default flags where the capture face is 503/disabled).
#
# mode=capture (default): flags per message-observations-v1.txt "Startup" + the robot registry a grant's trusted owner
#   requires: -enable-query-retention -enable-message-observations -message-observation-policy incoming-text-snapshot-24h-v1
#   -enable-robot-registry -enable-combined-d2-registry   (X11: the combination is refused without the explicit flag)
# mode=disabled: retention on but the capture flag off (-enable-query-retention only) — the third server state the page
#   must render as "off" (all capture endpoints answer 200 there, so the 503-based detection never fires).
# No device is involved: the script pairs a never-connecting device through the public pairing API, registers and
# binds a robot, and binds a type-11 receiver to the in-process loopback receiver, all through the admin API.
#
# usage: run-admin-capture-e2e.sh <repo> <server-bin> <pw-dir> <work-dir(tmpfs)> <evidence-dir> [port] [cb-port] [mode]
# env:   PLAYWRIGHT_BROWSERS_PATH / LD_LIBRARY_PATH / TMPDIR for the headless browser are the caller's job.
set -euo pipefail
REPO="${1:?repo}"; BIN="${2:?server binary}"; PW="${3:?dir with node_modules/playwright}"; WORK="${4:?work dir (tmpfs)}"; OUT="${5:?evidence dir}"
PORT="${6:-8473}"; CBPORT="${7:-18474}"; MODE="${8:-capture}"
mkdir -p "$WORK" "$OUT"
[ -x "$BIN" ] || { echo "FATAL: server binary not executable: $BIN"; exit 2; }
[ -d "$REPO/admin-next/dist/assets" ] || { echo "FATAL: admin-next/dist not built"; exit 2; }
# No global -callback-url (production default: deliver per-robot bindings only). The signing secret is set so that
# deliveries are not held pending for a missing secret.
case "$MODE" in
  capture)  FLAGS=(-enable-query-retention -enable-message-observations -message-observation-policy incoming-text-snapshot-24h-v1
                   -enable-robot-registry -enable-combined-d2-registry) ;;
  disabled) FLAGS=(-enable-query-retention) ;;
  *) echo "usage: mode = capture|disabled"; exit 2 ;;
esac
ARGS=(-listen "127.0.0.1:$PORT" -db "$WORK/e2e-capture-$MODE.db" -admin-ui "$REPO/admin-next/dist" -callback-secret "e2e-throwaway-secret" "${FLAGS[@]}")
AT="$("$BIN" "${ARGS[@]}" -issue-admin-token 2>>"$OUT/server.log" | sed -n 's/^ADMIN_TOKEN=//p')"
APT="$("$BIN" "${ARGS[@]}" -issue-approver-token 2>>"$OUT/server.log" | sed -n 's/^APPROVER_TOKEN=//p')"
[ -n "$AT" ] && [ -n "$APT" ] || { echo "FATAL: token issuance failed"; tail -n 5 "$OUT/server.log"; exit 1; }
"$BIN" "${ARGS[@]}" >>"$OUT/server.log" 2>&1 < /dev/null &
SRV=$!
trap 'kill $SRV 2>/dev/null || true' EXIT
for _ in $(seq 1 60); do curl -sf --max-time 2 "http://127.0.0.1:$PORT/healthz" >/dev/null 2>&1 && break; sleep 0.25; done
curl -s --max-time 3 "http://127.0.0.1:$PORT/readyz" | grep -q '"readiness":"ready"' || { echo "FATAL: server not ready"; tail -n 5 "$OUT/server.log"; exit 1; }
if [ "$MODE" = capture ]; then
  grep -q "X11 combined mode active" "$OUT/server.log" || { echo "FATAL: server did not boot in the X11 combined mode (capture flags not applied?)"; tail -n 5 "$OUT/server.log"; exit 1; }
fi
echo "server ready: binary=$BIN port=$PORT ui=$REPO/admin-next/dist mode=$MODE flags: ${FLAGS[*]}"
# ESM resolves `playwright` from the script's own directory: run the copy inside $PW (same as admin-e2e.mjs).
cp "$REPO/test/e2e/admin-next/admin-capture-e2e.mjs" "$PW/admin-capture-e2e.mjs"
cd "$PW"
RC=0
WT_BASE="http://127.0.0.1:$PORT" WT_AT="$AT" WT_APT="$APT" WT_CB_PORT="$CBPORT" WT_MODE="$MODE" \
WT_SRC="$REPO/admin-next/src" WT_OUT="$OUT" node "$PW/admin-capture-e2e.mjs" || RC=$?
echo "e2e rc=$RC"
exit $RC
