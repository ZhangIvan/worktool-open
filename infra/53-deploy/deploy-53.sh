#!/bin/bash
# deploy-53.sh -- WorkTool server (.53) safe restart / deploy. Run ON the server host as the
# service user (friend). Never edits the DB; never fabricates command outcomes.
#
#   restart only   : ssh friend@192.168.5.53 "MODE=restart bash /tmp/deploy-53.sh"
#   deploy binary  : scp wtos-linux-amd64-<rev> friend@192.168.5.53:/srv/worktool-open/server/wtos-r15
#                    ssh friend@192.168.5.53 "MODE=deploy EXPECT_SHA=<sha256> bash /tmp/deploy-53.sh"
#   optional env   : CHECKPOINT=1  run "PRAGMA wal_checkpoint(TRUNCATE)" while stopped (needs sqlite3 CLI)
#                    FORCE=1       skip the disk-space preflight (not recommended)
#                    EXTRA_ARGS="..."  append launch flags (e.g. -enable-query-514 -enable-query-508)
#
# Flow: preflight disk -> capture argv/cwd/env of the running process -> backup binary ->
#       SIGTERM (graceful shutdown, SQLite checkpoints on close) -> [swap] -> start with the
#       identical argv -> wait for /healthz + /readyz -> on failure: automatic rollback.
# Exit codes: 0 ok | 2 dir missing | 3 disk | 4 not running | 5 staged missing | 6 systemd-managed
#             7 backup failed | 8 sha mismatch | 9 rolled back | 10 rollback failed
set -u
MODE="${MODE:-restart}"; CHECKPOINT="${CHECKPOINT:-0}"; EXPECT_SHA="${EXPECT_SHA:-}"; FORCE="${FORCE:-0}"
WAIT_SECS="${WAIT_SECS:-90}"   # health wait after start; slow recoveries (huge WAL) may need 300+
case "$MODE" in restart|deploy) ;; *) echo "FATAL: MODE must be restart|deploy (got '$MODE')"; exit 2 ;; esac
# (overrides below exist for sandbox dry-runs; production uses the defaults)
SRV="${SRV:-/srv/worktool-open/server}"; BIN="${BIN:-worktool-open-server-linux-amd64}"; NEW="${NEW:-wtos-r15}"; PORT="${PORT:-8463}"; SCHEME="${SCHEME:-https}"
cd "$SRV" || { echo "FATAL: $SRV not found"; exit 2; }
# Captured argv/env hold the service environment (may include WT_* secrets): private temp files, removed on exit.
umask 077
ARGV_FILE=$(mktemp /tmp/wt-argv.XXXXXX); ENV_FILE=$(mktemp /tmp/wt-env.XXXXXX)
trap 'rm -f "$ARGV_FILE" "$ENV_FILE"' EXIT
say(){ echo "[$(date '+%H:%M:%S')] $*"; }

say "== 0. mode=$MODE checkpoint=$CHECKPOINT force=$FORCE host=$(hostname)"
# ---- 1. preflight: disk (WAL checkpoint / recovery needs headroom) ----
AVAIL_MB=$(df -Pm . | awk 'NR==2{print $4}')
WAL_B=$(stat -c %s worktool.db-wal 2>/dev/null || echo 0)
NEED_MB=$(( WAL_B / 1024 / 1024 + 1024 ))
say "disk avail=${AVAIL_MB}MB  db-wal=$((WAL_B / 1024 / 1024))MB  need>=${NEED_MB}MB"
if [ "$FORCE" != 1 ] && [ "$AVAIL_MB" -lt "$NEED_MB" ]; then
  say "FATAL: not enough disk space. Free space first (friend's business data is the main consumer), then retry."
  df -h .; exit 3
fi
free -m | sed -n '1,3p'

# ---- 2. capture the running process exactly ----
# Select the server process itself; never signal shells/tail/grep whose command line merely
# contains the pattern. A process is the server when argv[0] resolves to $BIN (ELF started as
# ./worktool-open-server-linux-amd64) or when its comm is the binary name (script/renamed argv0).
is_server(){
  local a0 c exe
  a0=$(tr '\0' '\n' < "/proc/$1/cmdline" 2>/dev/null | head -1)
  c=$(cat "/proc/$1/comm" 2>/dev/null)
  exe=$(readlink "/proc/$1/exe" 2>/dev/null)
  case "$a0" in "$BIN"|"./$BIN"|*"/$BIN") return 0;; esac
  [ "$c" = "${BIN:0:15}" ] && return 0
  case "$exe" in "$BIN"|*"/$BIN"|*"/$BIN (deleted)") return 0;; esac
  return 1
}
# SRV_PID=<pid> overrides auto-detection (wrapper-launched servers whose argv0/comm differ).
PID="${SRV_PID:-}"
if [ -n "$PID" ] && ! is_server "$PID"; then say "FATAL: SRV_PID=$PID is not the server process"; exit 4; fi
if [ -z "$PID" ]; then
  for p in $(pgrep -f -- "$BIN -listen"); do
    if is_server "$p"; then PID=$p; break; fi
  done
fi
if [ -z "$PID" ]; then say "FATAL: server process not running; start it manually (argv = first lines of server.log)"; exit 4; fi
if grep -q 'system.slice' "/proc/$PID/cgroup" 2>/dev/null; then
  say "FATAL: process is systemd-managed ($(cat /proc/$PID/cgroup)); restart via systemctl instead."; exit 6
fi
CWD=$(readlink "/proc/$PID/cwd")
tr '\0' '\n' < "/proc/$PID/cmdline" > "$ARGV_FILE"
grep -zE '^(PATH|HOME|USER|LANG|LC_ALL|TZ|GOMAXPROCS|GOGC|WT_[A-Z_]*)=' "/proc/$PID/environ" | tr '\0' '\n' > "$ENV_FILE"
mapfile -t ARGV < "$ARGV_FILE"
# EXTRA_ARGS: extra launch flags appended to the captured argv (e.g. a new query flag).
# Kept on the next restart because the relaunch argv is what gets captured then.
ORIG_ARGV=("${ARGV[@]}")   # rollback target: the argv that was running before this deploy
if [ -n "${EXTRA_ARGS:-}" ]; then
  read -r -a extra <<< "$EXTRA_ARGS"
  ARGV+=("${extra[@]}")
  say "argv(+EXTRA_ARGS): ${ARGV[*]}"
fi
ENVARGS=(); while IFS= read -r l; do [ -n "$l" ] && ENVARGS+=("$l"); done < "$ENV_FILE"
say "pid=$PID cwd=$CWD"
say "argv=$(printf "%s " "${ARGV[@]}" | sed -E "s/(-admin-token|-approver-token|-callback-secret) [^ ]+/\1 ***/g")"

# ---- helpers ----
# setsid: the server must not stay attached to this script's session/process group
# (2026-11-24: on .53 the started server remained a child of the script and the ssh
# invocation never returned; the original launcher also used setsid nohup).
# Structure matters: bash 5.3 (on .53) keeps a "( cmd & )" subshell's parent blocked in
# wait() forever (2026-11-24 reproduced with a minimal script); a plain "job & disown"
# returns immediately. exec inside the subshell makes the server a direct, disowned child.
start(){ ( cd "$CWD" && exec env -i "${ENVARGS[@]}" setsid nohup "${ARGV[@]}" >> server.log 2>&1 < /dev/null ) > /dev/null 2>&1 & disown; }
# server_healthy_now: independent re-check used before any rollback, so a probe
# hiccup can never replace a healthy new binary with the old one.
server_healthy_now(){
  # Independent re-check (not the same 3s/6s probes): longer timeouts, up to 3 tries 5s apart.
  local found="" try
  for hp in $(pgrep -f -- "$BIN -listen"); do if is_server "$hp"; then found=$hp; break; fi; done
  [ -n "$found" ] || return 1
  for try in 1 2 3; do
    if curl -sk --max-time 10 "$SCHEME://127.0.0.1:$PORT/healthz" | grep -q '"ok"' \
       && curl -sk --max-time 15 "$SCHEME://127.0.0.1:$PORT/readyz" | grep -q '"readiness":"ready"'; then return 0; fi
    [ "$try" -lt 3 ] && sleep 5
  done
  return 1
}
healthy(){
  local deadline=$((SECONDS + WAIT_SECS))
  while [ $SECONDS -lt $deadline ]; do
    if curl -sk --max-time 3 "$SCHEME://127.0.0.1:$PORT/healthz" | grep -q '"ok"'; then
      if curl -sk --max-time 6 "$SCHEME://127.0.0.1:$PORT/readyz" | grep -q '"readiness":"ready"'; then return 0; fi
    fi
    sleep 2
  done
  return 1
}
kill_server(){ for kp in $(pgrep -f -- "$BIN -listen"); do if is_server "$kp"; then kill -KILL "$kp" 2>/dev/null; fi; done; }
# Rollback always relaunches with ORIG_ARGV (2026-11-24: .53 refused
# "-enable-robot-registry" at boot; the first rollback reused the argv WITH the
# extra flag, so the "rolled back" server refused to start too and .53 stayed down).
start_with(){ ( cd "$CWD" && exec env -i "${ENVARGS[@]}" setsid nohup "$@" >> server.log 2>&1 < /dev/null ) > /dev/null 2>&1 & disown; }
rollback(){ say "ROLLBACK: restoring $BAK + original argv (no EXTRA_ARGS)"; kill_server; sleep 1; cp -p "$BAK" "$BIN" && start_with "${ORIG_ARGV[@]}"; }

# ---- 3. backup / stage ----
BAK="$BIN.bak-$(date +%Y%m%d-%H%M%S)"
cp -p "$BIN" "$BAK" || { say "FATAL: backup failed"; exit 7; }
say "backup=$BAK sha256=$(sha256sum "$BIN" | cut -c1-16)"
if [ "$MODE" = deploy ]; then
  [ -f "$NEW" ] || { say "FATAL: staged $NEW missing (scp first)"; exit 5; }
  chmod +x "$NEW"; S=$(sha256sum "$NEW" | cut -d' ' -f1)
  say "staged $NEW sha256=$S"
  if [ -n "$EXPECT_SHA" ] && [ "$S" != "$EXPECT_SHA" ]; then say "FATAL: sha256 mismatch (expect $EXPECT_SHA)"; exit 8; fi
fi

# ---- 4. graceful stop ----
say "SIGTERM -> $PID (graceful shutdown; SQLite checkpoints on close)"
kill -TERM "$PID"
for _ in $(seq 1 60); do kill -0 "$PID" 2>/dev/null || break; sleep 1; done
if kill -0 "$PID" 2>/dev/null; then say "WARN: still alive after 60s -> SIGKILL (WAL is replayed on next open)"; kill -KILL "$PID"; sleep 2; fi
ls -la worktool.db* 2>/dev/null | awk '{print "   "$5, $9}'

# ---- 5. optional checkpoint while stopped ----
if [ "$CHECKPOINT" = 1 ]; then
  if command -v sqlite3 >/dev/null 2>&1; then
    say "PRAGMA wal_checkpoint(TRUNCATE) (may take minutes on a large WAL)"
    sqlite3 worktool.db 'PRAGMA wal_checkpoint(TRUNCATE);'
  else
    say "sqlite3 CLI not installed -> skipped (server checkpoints opportunistically)"
  fi
  ls -la worktool.db* 2>/dev/null | awk '{print "   "$5, $9}'
fi

# ---- 6. swap + start + verify ----
if [ "$MODE" = deploy ]; then mv -f "$NEW" "$BIN" || { say "FATAL: could not move $NEW -> $BIN"; exit 5; }; fi
say "starting with captured argv"
start
if healthy; then
  NP=""; for p in $(pgrep -f -- "$BIN -listen"); do if is_server "$p"; then NP=$p; break; fi; done
  NP="${NP:-$(pgrep -n -f -- "$BIN -listen")}"
  LIVE_SHA=$(sha256sum "$BIN" | cut -d' ' -f1)
  if [ "$MODE" = deploy ] && [ -n "$EXPECT_SHA" ] && [ "$LIVE_SHA" != "$EXPECT_SHA" ]; then
    say "FAIL: live binary sha256=$LIVE_SHA != EXPECT_SHA (post-start mismatch)"; rollback
    if server_healthy_now; then say "ROLLED BACK: previous binary is serving again"; exit 9; fi
    say "FATAL: rollback is unhealthy too -> manual intervention required"; exit 10
  fi
  say "OK: healthz ok + readyz ready; pid=$NP sha256=${LIVE_SHA:0:16} started=$(date -u +%FT%TZ)"
  say "next: from the admin side GET /api/v1/admin/server-version and confirm revision/buildTime, then run unblock-53.py"
  exit 0
fi
if server_healthy_now; then
  say "OK(late): server is healthy on re-check (pid=$(pgrep -f -- "$BIN -listen" | head -1) sha256=$(sha256sum "$BIN" | cut -c1-16)); not rolling back"
  exit 0
fi
say "FAIL: not healthy within ${WAIT_SECS}s. Last server.log lines:"
tail -n 15 "$CWD/server.log" 2>/dev/null | cut -c1-200
say "readyz now: $(curl -sk --max-time 6 "$SCHEME://127.0.0.1:$PORT/readyz" | cut -c1-500)"
rollback
if healthy; then say "ROLLED BACK: previous binary is serving again"; exit 9; fi
say "FATAL: rollback is unhealthy too -> manual intervention required"; exit 10
