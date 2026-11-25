#!/usr/bin/env bash
# ephemeral-server.sh -- WorkTool-Open ephemeral acceptance server on a SHARED Docker host.
#
# Local half. Assembles the image payload here (static Linux server binary + TLS + admin UI),
# ships it over ssh/scp, drives infra/ephemeral/wt-remote.ps1 on the host, and proves zero
# residue by diffing the host's Docker inventory before and after. The host is never built on
# (docker import, no build cache) and nothing without the prefix is ever touched.
#
#   rootfs     local only: assemble the image payload and list it (offline self-test; needs no host)
#   baseline   snapshot the host inventory BEFORE anything else (saved to $WT_EP_EVIDENCE/before.txt)
#   deploy     rootfs.tar + wt.env -> upload -> docker import -> issue tokens -> run -> wait for /healthz
#   status     container / image / volume state, /healthz, /readyz, recent logs
#   cleanup    remove exactly the prefixed objects, snapshot again, diff (exit 1 on ANY residue)
#
# Required env:
#   WT_EP_HOST=user@host            ssh target (Windows + Docker Desktop, Linux containers)
#   WT_EP_HOST_IP=<ip>              the address the device will connect to (health probes, cert SAN)
#   WT_EP_CERT=<pem> WT_EP_KEY=<pem> TLS material whose SAN covers WT_EP_HOST_IP
# Optional env:
#   WT_EP_PREFIX        default wt-<whoami>; must match ^wt-[a-z0-9][a-z0-9-]{1,40}$ (remote validates)
#   WT_EP_PORT          default 8463 (host port; container always listens on 8463)
#   WT_EP_DEVICE        device id for -query-503-global-device (only if 503 acceptance is needed)
#   WT_EP_BIN           Linux amd64 server binary; default local-private/build/wtos-linux-amd64-<rev>
#   WT_EP_REVISION      default: git short sha of this repo (image tag)
#   WT_EP_ADMINUI       default <repo>/admin
#   WT_EP_ASKPASS       askpass script for password auth (the password never appears on a command line)
#   WT_EP_SSH_OPTS      extra ssh options, e.g. "-o PubkeyAuthentication=no -i /path/key"
#   WT_EP_EVIDENCE      default <repo>/local-private/evidence/<date>/ephemeral (git-ignored)
#   WT_EP_OPEN_PORT_FOR opt-in firewall change: "ip,cidr" allowed to reach tcp/$WT_EP_PORT inbound
#                       (Windows blocks Docker Desktop's published ports by default). Adds ONE rule
#                       named <prefix>-acceptance-<port>; removed by `cleanup`. Needs an elevated session.
#
# `deploy` prints ADMIN_TOKEN= / APPROVER_TOKEN= on stdout: redirect to a private file.
# Re-running `deploy` is safe (import and run are idempotent) but ISSUES FRESH TOKENS.
set -euo pipefail

HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
ACTION=${1:-}
case "$ACTION" in baseline|rootfs|deploy|status|cleanup) ;; *) sed -n '2,30p' "$0" | sed 's/^# \{0,1\}//'; exit 2 ;; esac

: "${WT_EP_CERT:?set WT_EP_CERT}" "${WT_EP_KEY:?set WT_EP_KEY}"
[ "$ACTION" = rootfs ] || : "${WT_EP_HOST:?set WT_EP_HOST=user@host}" "${WT_EP_HOST_IP:?set WT_EP_HOST_IP}"
PREFIX=${WT_EP_PREFIX:-wt-$(id -un 2>/dev/null || echo ephemeral)}
PORT=${WT_EP_PORT:-8463}
REVISION=${WT_EP_REVISION:-$(git -C "$REPO" rev-parse --short HEAD)}
ADMINUI=${WT_EP_ADMINUI:-$REPO/admin}
EVID=${WT_EP_EVIDENCE:-$REPO/local-private/evidence/$(date +%F)/ephemeral}
WORK=${WT_EP_WORK:-$(mktemp -d "${TMPDIR:-/tmp}/wt-ephemeral.XXXXXX")}
mkdir -p "$EVID" "$WORK"
if ! printf '%s' "$PREFIX" | grep -Eq '^wt-[a-z0-9][a-z0-9-]{1,40}$'; then
  echo "FATAL: WT_EP_PREFIX '$PREFIX' must match ^wt-[a-z0-9][a-z0-9-]{1,40}$" >&2; exit 2
fi

SSHOPTS=(-o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o ConnectTimeout=20 -o LogLevel=ERROR)
read -r -a EXTRA <<< "${WT_EP_SSH_OPTS:-}"
if [ -n "${WT_EP_ASKPASS:-}" ]; then
  export SSH_ASKPASS="$WT_EP_ASKPASS" SSH_ASKPASS_REQUIRE=force DISPLAY=${DISPLAY:-:0}
  # Windows OpenSSH answers with CRLF; strip CR so captured values (tokens) are clean.
  rssh() { setsid -w ssh "${SSHOPTS[@]}" ${EXTRA[@]+"${EXTRA[@]}"} "$WT_EP_HOST" "$@" | tr -d '\r'; }
  rscp() { setsid -w scp "${SSHOPTS[@]}" ${EXTRA[@]+"${EXTRA[@]}"} "$@"; }
else
  rssh() { ssh "${SSHOPTS[@]}" ${EXTRA[@]+"${EXTRA[@]}"} "$WT_EP_HOST" "$@" | tr -d '\r'; }
  rscp() { scp "${SSHOPTS[@]}" ${EXTRA[@]+"${EXTRA[@]}"} "$@"; }
fi

REMOTE_HOME=$(rssh 'powershell -NoProfile -Command "Write-Output $env:USERPROFILE"' | tr -d '\r')
case "$REMOTE_HOME" in *[!A-Za-z0-9._:\\-]*) echo "FATAL: unexpected remote home '$REMOTE_HOME'" >&2; exit 2 ;; esac
STAGE_WIN="${REMOTE_HOME}\\${PREFIX}-stage"
STAGE_FWD="${REMOTE_HOME//\\//}/${PREFIX}-stage"
PS_REMOTE="$STAGE_WIN\\wt-remote.ps1"

remote_ps() { # remote_ps <Action>
  local dev=() fw=()
  [ -n "${WT_EP_DEVICE:-}" ] && dev=(-Device "$WT_EP_DEVICE")
  case "${WT_EP_OPEN_PORT_FOR:-}" in *[!A-Za-z0-9.,:/*]*) echo "FATAL: WT_EP_OPEN_PORT_FOR may only contain addresses/CIDRs" >&2; exit 2 ;; esac
  [ -n "${WT_EP_OPEN_PORT_FOR:-}" ] && fw=(-OpenPortFor "$WT_EP_OPEN_PORT_FOR")
  rssh "powershell -NoProfile -ExecutionPolicy Bypass -File \"$PS_REMOTE\" -Action $1 -Prefix $PREFIX -Revision $REVISION -Stage \"$STAGE_WIN\" ${dev[*]+"${dev[*]}"} ${fw[*]+"${fw[*]}"}"
}

ship_tool() { # create the staging dir (one of the four prefixed objects) and upload the remote half
  rssh "powershell -NoProfile -Command \"New-Item -ItemType Directory -Force -Path '${STAGE_WIN}' | Out-Null\""
  rscp "$HERE/wt-remote.ps1" "$WT_EP_HOST:$STAGE_FWD/wt-remote.ps1"
}

wait_healthy() {
  local i
  for i in $(seq 1 30); do
    if curl -skf --max-time 5 -o /dev/null "https://$WT_EP_HOST_IP:$PORT/healthz" \
       && curl -sk --max-time 5 "https://$WT_EP_HOST_IP:$PORT/readyz" | grep -q '"readiness":"ready"'; then return 0; fi
    sleep 2
  done
  return 1
}

make_rootfs() { # static layout; /data is pre-owned by the runtime uid so a named volume inherits it
  python3 - "$BIN" "$WT_EP_CERT" "$WT_EP_KEY" "$ADMINUI" "$WORK/rootfs.tar" <<'PY'
import io, os, sys, tarfile
binary, cert, key, admin, out = sys.argv[1:6]
head = open(binary, 'rb').read(20)
assert head[:4] == b'\x7fELF' and head[4] == 2 and head[5] == 1, 'server binary is not a little-endian ELF64'
assert int.from_bytes(head[18:20], 'little') == 0x3e, 'server binary is not x86-64'
T = 1770000000  # fixed mtime: reproducible tar
def d(name, uid=0, gid=0, mode=0o755):
    ti = tarfile.TarInfo(name); ti.type = tarfile.DIRTYPE; ti.uid = uid; ti.gid = gid; ti.mode = mode; ti.mtime = T
    tf.addfile(ti)
def f(name, path, uid=0, gid=0, mode=0o644):
    data = open(path, 'rb').read()
    ti = tarfile.TarInfo(name); ti.size = len(data); ti.uid = uid; ti.gid = gid; ti.mode = mode; ti.mtime = T
    tf.addfile(ti, io.BytesIO(data))
with tarfile.open(out, 'w', format=tarfile.PAX_FORMAT) as tf:
    d('app'); d('app/certs'); d('app/admin')
    f('app/worktool-open-server', binary, mode=0o755)
    f('app/certs/server.crt', cert)
    f('app/certs/server.key', key, gid=65534, mode=0o640)
    for root, dirs, files in os.walk(admin):
        dirs.sort()
        rel = os.path.relpath(root, admin)
        name = 'app/admin' if rel == '.' else 'app/admin/' + rel.replace(os.sep, '/')
        if rel != '.': d(name)
        for n in sorted(files): f(name + '/' + n, os.path.join(root, n))
    d('data', uid=65534, gid=65534)
    ti = tarfile.TarInfo('data/.keep'); ti.size = 0; ti.uid = 65534; ti.gid = 65534; ti.mode = 0o644; ti.mtime = T
    tf.addfile(ti, io.BytesIO(b''))
print('rootfs entries:', sum(1 for _ in tarfile.open(out)))
PY
}

diff_inventories() {
  python3 - "$EVID/before.txt" "$EVID/after.txt" "$PREFIX" <<'PY'
import sys
before, after, prefix = sys.argv[1:4]
def parse(path):
    sec, out = None, {}
    for line in open(path, encoding='utf-8', errors='replace'):
        line = line.rstrip('\r\n')
        if line.startswith('## '):
            sec = line[3:]; out.setdefault(sec, []); continue
        if sec is None: continue
        cols = line.split('|')
        if sec == 'containers' and len(cols) >= 4:      # drop the "Exited (0) N hours ago" status field
            line = '|'.join(cols[:3] + cols[4:])
        out[sec].append(line)
    return out
b, a = parse(before), parse(after)
residue, other = [], []
if a.get('prefix-hits') != ['none']: residue.append('prefix-hits: %s' % a.get('prefix-hits'))
if a.get('stage-dir-exists') != ['False']: residue.append('stage-dir-exists: %s' % a.get('stage-dir-exists'))
for sec in sorted(set(a) | set(b)):
    if sec in ('prefix-hits', 'stage-dir-exists'): continue
    bl, al = set(b.get(sec, [])), set(a.get(sec, []))
    residue += ['%s: %s' % (sec, l) for l in sorted(al) if prefix in l]
    other += ['+ %s: %s' % (sec, l) for l in sorted(al - bl) if prefix not in l]
    other += ['- %s: %s' % (sec, l) for l in sorted(bl - al) if prefix not in l]
print('== residue of prefix %r: %s' % (prefix, 'NONE' if not residue else ''))
for r in residue: print('   LEFTOVER', r)
print('== unrelated changes during the window (other users/services; informational): %d' % len(other))
for o in other[:40]: print('   ', o)
sys.exit(1 if residue else 0)
PY
}

pick_binary() {
  if [ -n "${WT_EP_BIN:-}" ]; then BIN=$WT_EP_BIN; return; fi
  BIN="$REPO/local-private/build/wtos-linux-amd64-$REVISION"
  if [ ! -f "$BIN" ]; then
    BIN=$(ls -t "$REPO"/local-private/build/wtos-linux-amd64-* 2>/dev/null | grep -v '\.sha256$' | head -n 1 || true)
    [ -n "$BIN" ] || { echo "FATAL: no local-private/build/wtos-linux-amd64-<rev>; build it first or set WT_EP_BIN" >&2; exit 2; }
    echo "WARN: no binary for revision $REVISION; using newest: $BIN" >&2
  fi
  # Sidecar (<bin>.sha256, any text) must contain the binary's sha256 when present: proves the image
  # carries the binary that was actually built and deployed, not a stale neighbour.
  local sum; sum=$(sha256sum "$BIN" | cut -d' ' -f1)
  echo "server binary: $BIN sha256=$sum"
  if [ -f "$BIN.sha256" ] && ! grep -q "$sum" "$BIN.sha256"; then
    echo "FATAL: $BIN does not match its sidecar $BIN.sha256" >&2; exit 2
  fi
}

case "$ACTION" in
  baseline)
    ship_tool
    remote_ps Baseline | tee "$EVID/before.txt" >/dev/null
    echo "baseline saved: $EVID/before.txt ($(grep -c . "$EVID/before.txt") lines; stage dir '$STAGE_WIN' is one of the four prefixed objects)"
    grep -A6 '^## prefix-hits' "$EVID/before.txt" | head -8
    ;;
  rootfs)
    pick_binary
    make_rootfs
    python3 - "$WORK/rootfs.tar" <<'PY2'
import sys, tarfile
for m in tarfile.open(sys.argv[1]):
    print('%s %-5s %-11s %8d  %s' % (oct(m.mode), ('d' if m.isdir() else '-') + ('x' if m.mode & 0o111 else '  '), '%d:%d' % (m.uid, m.gid), m.size, m.name))
PY2
    ;;
  deploy)
    pick_binary
    make_rootfs
    # wt.env: docker --env-file format (KEY=VALUE, no quotes). Loopback callback = allowed by default;
    # nothing listens there on purpose: deliveries fail fast and stay visible in the outbox.
    printf 'WT_CALLBACK_URL=http://127.0.0.1:8464/cb\nWT_CALLBACK_SECRET=%s\n' "$(head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n')" > "$WORK/wt.env"
    ship_tool
    rscp "$WORK/rootfs.tar" "$WT_EP_HOST:$STAGE_FWD/rootfs.tar"
    rscp "$WORK/wt.env" "$WT_EP_HOST:$STAGE_FWD/wt.env"
    remote_ps Import
    remote_ps Issue
    remote_ps Run
    wait_healthy || { echo "FATAL: server did not become healthy on https://$WT_EP_HOST_IP:$PORT within 60s" >&2
                      echo "hint: Windows blocks inbound connections to published ports by default; set" >&2
                      echo "      WT_EP_OPEN_PORT_FOR=<device ip>,<this machine's lan ip> (adds one prefixed firewall rule)" >&2
                      remote_ps Status; exit 1; }
    echo "healthy: https://$WT_EP_HOST_IP:$PORT  (image $PREFIX/server:$REVISION, container $PREFIX-server, volume $PREFIX-data)"
    ;;
  status)
    remote_ps Status
    echo "== probes from here"
    curl -sk --max-time 8 "https://$WT_EP_HOST_IP:$PORT/healthz"; echo
    curl -sk --max-time 8 "https://$WT_EP_HOST_IP:$PORT/readyz"; echo
    ;;
  cleanup)
    remote_ps Cleanup | tee "$EVID/after.txt" >/dev/null
    sed -n '1,/^## docker-version/p' "$EVID/after.txt" | grep -v '^## ' | sed 's/^/   /'
    if [ ! -f "$EVID/before.txt" ]; then
      echo "WARN: no $EVID/before.txt from this tool; checking the after-snapshot alone" >&2
      grep -A3 '^## prefix-hits' "$EVID/after.txt" | head -4; grep -A1 '^## stage-dir' "$EVID/after.txt" | tail -1
    else
      diff_inventories || { echo "CLEANUP FAILED: residue left on $WT_EP_HOST" >&2; exit 1; }
      echo "CLEANUP verified: host inventory matches the baseline, nothing of '$PREFIX' remains"
    fi
    ;;
esac
rm -rf "$WORK"
