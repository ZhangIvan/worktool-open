#!/usr/bin/env bash
# lab-acceptance-env.sh -- 一条命令搭/拆「真机指令验收环境」：.53 临时服务端（候选件二进制）+ 测试机 lab 验收包配对。
#
#   bash test/e2e/device/lab-acceptance-env.sh up      # 搭建；结束后把要 source 的环境变量写进 $WT_ENV_FILE
#   bash test/e2e/device/lab-acceptance-env.sh status  # 设备/服务端状态
#   bash test/e2e/device/lab-acceptance-env.sh down    # 拆除：按「监听端口 + 属主」杀服务端、删前缀目录；设备回基线包并配对回主实例
#
# 必填环境变量：
#   WT_SSH        ssh 前缀，例: "ssh -i <key> -o BatchMode=yes -o ConnectTimeout=10 friend@192.168.5.53"
#   WT_ADB        adb 前缀（带设备号或 ANDROID_ADB_SERVER_PORT 的 wrapper），例: "/x/wt/adb.sh"
#   WT_APK        要装的 lab 验收包（acceptance 构建：-PworktoolLabCaptureTitle -PworktoolLabHost）
#   WT_BASELINE   设备基线 lab 包（down 时装回）
# 选填：
#   WT_BIN(候选件目录里最新的 worktool-open-server)  WT_PREFIX(~/wt-capacc-ivans)  WT_PORT(18465)  WT_HOST(192.168.5.53)
#   RETENTION=1（503 需要 -enable-query-retention）  WT_FILE_DOMAIN（写进 allowed_file_domains；224/210/211 的 fileUrl 前提）
#   WT_MAIN_TOKEN / WT_MAIN_TOKEN_FILE（down 时给主实例签配对码用的管理令牌）
#   WT_ENV_FILE(/dev/shm/wt-acceptance.env)  令牌只写进这个文件（600），绝不回显。注意 /dev/shm 不跨 bash 调用保留。
set -euo pipefail
PORT="${WT_PORT:-18465}"; HOST="${WT_HOST:-192.168.5.53}"
ENV_FILE="${WT_ENV_FILE:-/dev/shm/wt-acceptance.env}"
CERT=/srv/worktool-open/server/certs
LABPKG=cn.worktool.open.lab; SVC="$LABPKG/cn.worktool.open.core.accessibility.WorkToolAccessibilityService"
RHOME=$($WT_SSH 'echo $HOME' | tr -d "\r")   # 远端家目录：本地 $HOME 是沙箱的，不能直接用
PREFIX="${WT_PREFIX:-$RHOME/wt-capacc-ivans}"
: "${WT_SSH:?WT_SSH}"; : "${WT_ADB:?WT_ADB}"
TOK="$PREFIX/b/admin.tok"; APT="$PREFIX/b/approver.tok"
BIN="${WT_BIN:-$(ls -1 "$(dirname "$0")/../../../local-private/build/release"/worktool-open-server-*-linux-amd64/worktool-open-server 2>/dev/null | sort | tail -1)}"
[ -x "$BIN" ] || { echo "FATAL: 候选二进制不存在：$BIN（设 WT_BIN）" >&2; exit 2; }
FLAGS=""; [ "${RETENTION:-0}" = "1" ] && FLAGS="-enable-query-retention"

pair_device() {  # $1 = base url  $2 = pairing code
  $WT_ADB shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
  $WT_ADB shell "am start -n $LABPKG/cn.worktool.open.app.lab.LabPairingActivity" >/dev/null 2>&1 || true; sleep 3
  case "$($WT_ADB shell dumpsys window 2>/dev/null | tr -d '\r' | grep -E 'mCurrentFocus' | head -1)" in
    *com.android.settings*) $WT_ADB shell input tap 540 2198 >/dev/null; sleep 1.2;; esac
  $WT_ADB shell input keyevent KEYCODE_BACK >/dev/null 2>&1 || true; sleep 1
  $WT_ADB shell "am start -n $LABPKG/cn.worktool.open.app.lab.LabPairingActivity --es lab_prefill_host '$1' --es lab_prefill_code $2" >/dev/null 2>&1; sleep 3
  $WT_ADB shell input tap 540 643 >/dev/null
  n=0; for _ in $(seq 1 25); do
    n=$($WT_ADB shell "su -c 'ss -tn state established 2>/dev/null | grep -c \"$HOST\\]:${1##*:}\"'" | tr -d '\r' || true); n=${n:-0}
    [ "$n" -ge 1 ] && break; sleep 2
  done
  sleep 3; echo "device tcp ${1##*:}=$n"
}
issue_code() {  # $1 = token  $2 = base url → prints pairing code
  $WT_SSH "curl -sk -m 10 -X POST -H \"Authorization: Bearer $1\" -H 'Content-Type: application/json' $2/api/v1/admin/pairing-codes" \
    | python3 -c 'import sys,json
try: print(json.load(sys.stdin).get("pairingCode",""))
except Exception: print("")' | tr -d '\r\n'
}

case "${1:-}" in
up)
  # 先建目录并清掉本前缀上一轮的实例（按「监听端口 + 属主」匹配；别人的进程不碰），否则二进制会 Text file busy
  $WT_SSH "bash -s" <<EOF
set -e; mkdir -p "$PREFIX/b"
ME=\$(id -un)
for pid in \$(ss -ltnp 2>/dev/null | grep -E ":$PORT\b" | grep -oE "pid=[0-9]+" | cut -d= -f2 | sort -u); do
  [ "\$(ps -o user= -p "\$pid" | tr -d ' ')" = "\$ME" ] && kill "\$pid" 2>/dev/null && echo "stopped old \$pid" || true
done; sleep 1
EOF
  $WT_SSH "cat > $PREFIX/b/wtos" < "$BIN"
  # 起服务端 + 签两枚令牌（远端执行；本地变量展开，远端变量转义）
  $WT_SSH "bash -s" <<EOF
set -e; cd "$PREFIX/b"; chmod 700 wtos
COMMON="-db cap.db -listen 0.0.0.0:$PORT -tls-cert $CERT/server-lab.crt -tls-key $CERT/server-lab.key -callback-secret wt-acceptance-ephemeral $FLAGS"
( exec setsid nohup ./wtos \$COMMON > server.log 2>&1 < /dev/null ) > /dev/null 2>&1 & disown
# 等健康（库 WAL 初始化期间签令牌会 SQLITE_BUSY），签令牌带重试
ok=0; for i in \$(seq 1 20); do [ "\$(curl -sk -m 3 -o /dev/null -w '%{http_code}' https://127.0.0.1:$PORT/healthz)" = 200 ] && { ok=1; break; }; sleep 1; done
[ "\$ok" = 1 ] || { echo "FATAL: 服务端 20s 内未就绪"; tail -5 server.log; exit 1; }
umask 077
issue() { # \$1 admin|approver \$2 输出前缀 → 文件 \$3
  for i in 1 2 3 4 5; do
    ./wtos \$COMMON -issue-\$1-token 2>>err.log | sed -n "s/^\$2=//p" | tr -d '\n' > "\$3"; [ -s "\$3" ] && return 0; sleep 2
  done; return 1
}
issue admin ADMIN_TOKEN admin.tok; issue approver APPROVER_TOKEN approver.tok
echo "server up (health after \${i}s): admin-api=\$(curl -sk -m 8 -o /dev/null -w '%{http_code}' -H "Authorization: Bearer \$(cat admin.tok)" https://127.0.0.1:$PORT/api/v1/admin/devices)"
EOF
  if [ -n "${WT_FILE_DOMAIN:-}" ]; then
    $WT_SSH "cd $PREFIX/b && python3 -c \"import sqlite3,time; db=sqlite3.connect('cap.db'); db.execute('INSERT OR IGNORE INTO allowed_file_domains(domain,added_by,at_ms) VALUES(?,?,?)',('$WT_FILE_DOMAIN','wt-acceptance',int(time.time()*1000))); db.commit(); print('file domains:', db.execute('SELECT domain FROM allowed_file_domains').fetchall())\""
  fi
  CODE=$(issue_code "$($WT_SSH "cat $TOK" | tr -d '\r\n')" "https://127.0.0.1:$PORT")
  [ -n "$CODE" ] || { echo "FATAL: 配对码签发失败" >&2; exit 1; }
  $WT_ADB install -r "${WT_APK:?WT_APK}" >/dev/null; sleep 2
  pair_device "https://$HOST:$PORT" "$CODE"
  DEV=$($WT_SSH "curl -sk -m 10 -H \"Authorization: Bearer \$(cat $TOK)\" https://127.0.0.1:$PORT/api/v1/admin/devices" | python3 -c 'import sys,json
d=json.load(sys.stdin); print(next((x["deviceId"] for x in d.get("devices",[]) if x.get("online")), ""))' | tr -d '\r')
  ( umask 077
    printf 'export WT_BASE=https://%s:%s\nexport WT_DEV=%s\n' "$HOST" "$PORT" "$DEV"
    echo "export WT_AT='$($WT_SSH "cat $TOK" | tr -d '\r\n')'"
    echo "export WT_APT='$($WT_SSH "cat $APT" | tr -d '\r\n')'" ) > "$ENV_FILE"
  echo "env → $ENV_FILE: $(grep -c export "$ENV_FILE") exports; $(grep WT_DEV= "$ENV_FILE")"
  ;;
status)
  $WT_SSH "echo \"server: listen=\$(ss -ltn 2>/dev/null | grep -cE ':$PORT\b') prefix=\$([ -e $PREFIX ] && echo present || echo none) load=\$(uptime | sed 's/.*load average://')\""
  echo "device: lab-apk=$($WT_ADB shell "su -c 'sha256sum \$(pm path $LABPKG | cut -d: -f2)'" 2>/dev/null | tr -d '\r' | cut -c1-8) tcp:$PORT=$($WT_ADB shell "su -c 'ss -tn state established 2>/dev/null | grep -c \"$HOST\\]:$PORT\"'" | tr -d '\r') focus=$($WT_ADB shell dumpsys window 2>/dev/null | tr -d '\r' | grep -E 'mCurrentFocus' | head -1 | grep -oE '[a-z.]+/[a-zA-Z0-9._$]+')"
  ;;
down)
  $WT_SSH 'bash -s' <<EOF
ME="\$(id -un)"; PFX="$PREFIX"
for pid in \$(ss -ltnp 2>/dev/null | grep -E ":$PORT\b" | grep -oE "pid=[0-9]+" | cut -d= -f2 | sort -u); do
  owner=\$(ps -o user= -p "\$pid" | tr -d " "); args=\$(ps -o args= -p "\$pid" | cut -c1-40)
  if [ "\$owner" = "\$ME" ] && echo "\$args" | grep -qE "wtos"; then kill "\$pid" && echo "  killed \$pid [\$args]"; else echo "  NOT touched \$pid owner=\$owner"; fi
done; sleep 2
rm -rf "\$PFX"
echo "prefix=\$([ -e "\$PFX" ] && echo EXISTS || echo none) ports=\$(ss -ltn 2>/dev/null | grep -cE ':(1846[3-8])\b') main8463=\$(ss -ltn 2>/dev/null | grep -cE ':8463\b')"
EOF
  if [ -n "${WT_BASELINE:-}" ]; then
    $WT_ADB install -r "$WT_BASELINE" >/dev/null; sleep 2
    MTOK="${WT_MAIN_TOKEN:-}"; [ -z "$MTOK" ] && [ -n "${WT_MAIN_TOKEN_FILE:-}" ] && MTOK="$(tr -d '\r\n' < "$WT_MAIN_TOKEN_FILE" || true)"
    if [ -n "$MTOK" ]; then
      CODE=$(issue_code "$MTOK" "https://$HOST:8463")
      [ -n "$CODE" ] && pair_device "https://$HOST:8463" "$CODE" || echo "WARN: 主实例配对码签发失败，设备仍指向 $PORT"
    fi
    echo "device restored: lab-apk=$($WT_ADB shell "su -c 'sha256sum \$(pm path $LABPKG | cut -d: -f2)'" 2>/dev/null | tr -d '\r' | cut -c1-8) tcp-main=$($WT_ADB shell "su -c 'ss -tn state established 2>/dev/null | grep -c \"$HOST\\]:8463\"'" | tr -d '\r')"
  fi
  rm -f "$ENV_FILE"
  ;;
*) echo "usage: $0 up|status|down" >&2; exit 2;;
esac
