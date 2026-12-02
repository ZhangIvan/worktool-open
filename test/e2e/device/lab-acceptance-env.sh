#!/usr/bin/env bash
# lab-acceptance-env.sh -- 一条命令搭/拆「真机指令验收环境」：.53 临时服务端（候选件二进制）+ 测试机 lab 验收包配对。
#
#   bash test/e2e/device/lab-acceptance-env.sh preflight  # 仅读取签名、设备 APK 摘要和恢复配置是否就绪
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
#   WT_EXPECTED_DEVICE（默认 .53 的 RIG78 身份）；WT_PYTHON（可选，本地 Python 3）
#   WT_APKSIGNER（可选，默认 apksigner）；up/down 需要 WT_MAIN_TOKEN 或 WT_MAIN_TOKEN_FILE 以便恢复配对
#   WT_ENV_FILE(/dev/shm/wt-acceptance.env)  令牌只写进这个文件（600），绝不回显。注意 /dev/shm 不跨 bash 调用保留。
set -euo pipefail
PORT="${WT_PORT:-18465}"; HOST="${WT_HOST:-192.168.5.53}"
ENV_FILE="${WT_ENV_FILE:-/dev/shm/wt-acceptance.env}"
CERT=/srv/worktool-open/server/certs
EXPECTED_DEVICE="${WT_EXPECTED_DEVICE:-}"
if [[ -z "$EXPECTED_DEVICE" && "$HOST" == 192.168.5.53 ]]; then EXPECTED_DEVICE=lab-40b9b02443801ecd; fi
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) LOCAL_PYTHON="${WT_PYTHON:-python}"; MAIN_HELPER=$(cygpath -am "$(dirname "${BASH_SOURCE[0]}")/lab_main_pairing.py") ;;
  *) LOCAL_PYTHON="${WT_PYTHON:-python3}"; MAIN_HELPER="$(dirname "${BASH_SOURCE[0]}")/lab_main_pairing.py" ;;
esac
# 仓库 lab CA：写进 env 文件让 acceptance.py 以它为信任锚做严格校验（主机名仍按 WT_BASE 校验），不再关闭 TLS 校验。
LAB_CA="$(cd "$(dirname "$MAIN_HELPER")/../../../android/app/src/labDebug/res/raw" 2>/dev/null && pwd -P)/ca_lab.crt"
main_api() {
  [[ "$EXPECTED_DEVICE" =~ ^[a-zA-Z0-9._-]{1,128}$ ]] || fail "需要指定有效 WT_EXPECTED_DEVICE"
  "$LOCAL_PYTHON" -IB "$MAIN_HELPER" "$HOST" "$EXPECTED_DEVICE" "$@"
}
LABPKG=cn.worktool.open.lab; SVC="$LABPKG/cn.worktool.open.core.accessibility.WorkToolAccessibilityService"
fail() { echo "FATAL: $*" >&2; exit 2; }

installed_hash() {
  local path digest
  path=$($WT_ADB shell pm path "$LABPKG" | tr -d '\r')
  [[ "$path" =~ ^package:(/data/app/[a-zA-Z0-9_./~=+-]+/base\.apk)$ ]] || return 1
  digest=$($WT_ADB shell sha256sum "${BASH_REMATCH[1]}" | cut -d' ' -f1 | tr -d '\r')
  [[ "$digest" =~ ^[[:xdigit:]]{64}$ ]] || return 1
  printf '%s' "$digest"
}

signer() {
  local cert
  cert=$("${WT_APKSIGNER:-apksigner}" verify --print-certs "$1" | sed -nE 's/^Signer #[0-9]+ certificate SHA-256 digest: ([a-f0-9]{64})\r?$/\1/p') || return 1
  [[ "$cert" =~ ^[a-f0-9]{64}$ ]] || return 1
  printf '%s' "$cert"
}

restore_inputs() {
  [[ -f "${WT_BASELINE:-}" && -r "$WT_BASELINE" && -s "$WT_BASELINE" ]] || fail "缺少可读的基线 APK"
  if [[ -z "${WT_MAIN_TOKEN:-}" ]]; then
    [[ -f "${WT_MAIN_TOKEN_FILE:-}" && -r "$WT_MAIN_TOKEN_FILE" && -s "$WT_MAIN_TOKEN_FILE" ]] || fail "缺少主实例恢复凭据"
  fi
}

case "${1:-}" in
preflight|up|down|status) ;;
*) fail "usage: $0 preflight|up|status|down" ;;
esac
: "${WT_ADB:?WT_ADB}"
if [[ "$1" != status && "$EXPECTED_DEVICE" == lab-40b9b02443801ecd ]]; then
  serial=$($WT_ADB shell getprop ro.serialno | tr -d '\r')
  [[ "$serial" == abe422c6 ]] || fail "ADB 物理设备与 RIG78 不符"
fi
case "$1" in
preflight|up)
  [[ -s "${WT_APK:-}" && -s "${WT_BASELINE:-}" ]] || fail "需要候选 lab 和基线 APK"
  base_hash=$(sha256sum "$WT_BASELINE" | cut -d' ' -f1)
  current_hash=$(installed_hash) || fail "无法读取设备基线 APK 摘要"
  [[ "$current_hash" == "$base_hash" ]] || fail "设备与恢复 APK 的 SHA-256 不一致"
  baseline_cert=$(signer "$WT_BASELINE") || fail "无法验证基线证书"
  candidate_cert=$(signer "$WT_APK") || fail "无法验证候选证书"
  [[ "$candidate_cert" == "$baseline_cert" ]] || fail "候选 lab 与设备基线签名不一致"
  restore_inputs
  main_state=$(main_api online) || fail "主实例认证或指定设备在线核验失败"
  [[ "$main_state" =~ ^[0-9]+:[a-f0-9]{64}$ ]] || fail "主实例会话状态格式错误"
  if [[ "$1" == preflight ]]; then echo "lab preflight passed"; exit 0; fi
  ;;
down) restore_inputs ;;
esac
: "${WT_SSH:?WT_SSH}"
RHOME=$($WT_SSH 'echo $HOME' | tr -d "\r")
PREFIX="${WT_PREFIX:-$RHOME/wt-capacc-ivans}"
# The remote shell receives these values in command strings. Limit mutable state to a single task directory.
if [[ ! "$RHOME" =~ ^/home/[a-zA-Z0-9_-]+$ || ! "$PORT" =~ ^[0-9]{1,5}$ ]] || (( 10#$PORT < 1 || 10#$PORT > 65535 || 10#$PORT == 8463 )); then
  fail "主目录或验收端口无效"
fi
if [[ ! "$PREFIX" =~ ^(/dev/shm|/home/[a-zA-Z0-9_-]+)/wt-capacc-[a-zA-Z0-9._-]+$ ]] ||
   [[ "${PREFIX%/*}" != "$RHOME" && "${PREFIX%/*}" != /dev/shm ]]; then fail "验收前缀不在专用范围内"; fi
TOK="$PREFIX/b/admin.tok"; APT="$PREFIX/b/approver.tok"
if [[ "$1" == up ]]; then
  BIN="${WT_BIN:-$(ls -1 "$(dirname "$0")/../../../local-private/build/release"/worktool-open-server-*-linux-amd64/worktool-open-server 2>/dev/null | sort | tail -1)}"
  [[ -x "$BIN" ]] || fail "候选二进制不存在（设 WT_BIN）"
fi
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
  [[ "$n" =~ ^[1-9][0-9]*$ ]] || fail "未确认设备到指定实例的连接"
}
issue_code() {  # $1 = token  $2 = base url → prints pairing code
  $WT_SSH "curl -sk -m 10 -X POST -H \"Authorization: Bearer $1\" -H 'Content-Type: application/json' $2/api/v1/admin/pairing-codes" \
    | "$LOCAL_PYTHON" -c 'import sys,json
try: print(json.load(sys.stdin).get("pairingCode",""))
except Exception: print("")' | tr -d '\r\n'
}

prefix_guard() {
  cat <<EOF
set -eu
PFX="$PREFIX"
[ "\$(realpath -e -- "\$PFX")" = "\$PFX" ] && [ -O "\$PFX" ] &&
  [ ! -L "\$PFX/.worktool-acceptance" ] &&
  [ "\$(cat "\$PFX/.worktool-acceptance")" = '$PREFIX:$PORT' ] || { echo '验收前缀归属无法确认' >&2; exit 2; }
EOF
}

case "${1:-}" in
up)
  # Existing ports or directories may belong to another task, even under the same Unix account.
  $WT_SSH "bash -s" <<EOF
set -eu
listeners=\$(ss -H -ltn 'sport = :$PORT')
[ -z "\$listeners" ] || { echo '验收端口已占用' >&2; exit 2; }
umask 077
mkdir -m 700 -- "$PREFIX" || { echo '验收前缀已占用' >&2; exit 2; }
printf '%s\n' '$PREFIX:$PORT' > "$PREFIX/.worktool-acceptance"
printf '%s %s\n' '$EXPECTED_DEVICE' '$main_state' > "$PREFIX/.main-before"
mkdir -- "$PREFIX/b"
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
  DEV=$($WT_SSH "curl -sk -m 10 -H \"Authorization: Bearer \$(cat $TOK)\" https://127.0.0.1:$PORT/api/v1/admin/devices" | "$LOCAL_PYTHON" -c 'import sys,json
d=json.load(sys.stdin); ids=[x["deviceId"] for x in d.get("devices",[]) if x.get("online")]; print(ids[0] if len(ids)==1 else "")' | tr -d '\r')
  [[ "$DEV" == "$EXPECTED_DEVICE" ]] || fail "验收实例在线设备与预期不一致"
  [[ -s "$LAB_CA" ]] || fail "仓库 lab CA 缺失：$LAB_CA（acceptance.py 需要 WT_CA 做严格 TLS 校验）"
  # adb 传输序列也显式写进 env：acceptance.py 的 pre/post 钩子据此 -s，服务端目标设备与 ADB 目标设备都留痕。
  # 恰好一条 "device" 才自动取；同一手机 USB+网络两条传输时无法唯一确定，必须显式 WT_ADB_SERIAL（别把两条连接计成两台设备）。
  ADB_SERIAL="${WT_ADB_SERIAL:-}"
  if [[ -z "$ADB_SERIAL" ]]; then
    ADB_SERIAL=$($WT_ADB devices | tr -d '\r' | awk 'NF==2 && $2=="device"{print $1}')
    [[ "$ADB_SERIAL" =~ ^[A-Za-z0-9._:-]{1,128}$ ]] || fail "adb 传输序列不唯一或缺失（${ADB_SERIAL:-无}），请显式 WT_ADB_SERIAL"
  fi
  ( umask 077
    printf 'export WT_BASE=https://%s:%s\nexport WT_DEV=%s\nexport WT_CA=%q\nexport WT_ADB_SERIAL=%q\n' "$HOST" "$PORT" "$DEV" "$LAB_CA" "$ADB_SERIAL"
    echo "export WT_AT='$($WT_SSH "cat $TOK" | tr -d '\r\n')'"
    echo "export WT_APT='$($WT_SSH "cat $APT" | tr -d '\r\n')'" ) > "$ENV_FILE"
  echo "env → $ENV_FILE: $(grep -c export "$ENV_FILE") exports; $(grep WT_DEV= "$ENV_FILE")"
  ;;
status)
  $WT_SSH "echo \"server: listen=\$(ss -ltn 2>/dev/null | grep -cE ':$PORT\b') prefix=\$([ -e $PREFIX ] && echo present || echo none) load=\$(uptime | sed 's/.*load average://')\""
  echo "device: lab-apk=$($WT_ADB shell "su -c 'sha256sum \$(pm path $LABPKG | cut -d: -f2)'" 2>/dev/null | tr -d '\r' | cut -c1-8) tcp:$PORT=$($WT_ADB shell "su -c 'ss -tn state established 2>/dev/null | grep -c \"$HOST\\]:$PORT\"'" | tr -d '\r') focus=$($WT_ADB shell dumpsys window 2>/dev/null | tr -d '\r' | grep -E 'mCurrentFocus' | head -1 | grep -oE '[a-z.]+/[a-zA-Z0-9._$]+')"
  ;;
down)
  saved=$($WT_SSH 'bash -s' <<EOF
$(prefix_guard)
[ -f "\$PFX/.main-before" ] && [ ! -L "\$PFX/.main-before" ] || exit 2
cat "\$PFX/.main-before"
EOF
  ) || fail "验收前缀归属无法确认或缺少切换前主实例快照"
  before=$(main_api registered) || fail "主实例认证或登记设备核验失败"
  [[ "$before" =~ ^[0-9]+:[a-f0-9]{64}$ ]] || fail "主实例状态格式错误"
  read -r original_device original_state <<< "$saved"
  [[ "$original_device" == "$EXPECTED_DEVICE" && "$original_state" =~ ^[0-9]+:[a-f0-9]{64}$ &&
     "${original_state#*:}" == "${before#*:}" ]] || fail "与切换前主实例设备或机器人绑定不一致"
  # Persist only a session timestamp and binding digest. An ambiguous POST must never be repeated.
  mode=$($WT_SSH 'bash -s' <<EOF
$(prefix_guard)
umask 077
record="\$PFX/.restore-started"
if (set -C; printf '%s\n' '$before' > "\$record") 2>/dev/null; then
  echo start
else
  [ -f "\$record" ] && [ ! -L "\$record" ] || exit 2
  printf 'verify:%s\n' "\$(cat "\$record")"
fi
EOF
  ) || fail "无法核对本轮恢复记录"
  if [[ "$mode" == start ]]; then
    $WT_ADB install -r "$WT_BASELINE" >/dev/null; sleep 2
    CODE=$(main_api issue) || fail "主实例配对码签发结果待对账"
    pair_device "https://$HOST:8463" "$CODE"
  elif [[ "$mode" =~ ^verify:([0-9]+:[a-f0-9]{64})$ ]]; then
    before="${BASH_REMATCH[1]}"
    echo "检测到本轮已尝试恢复，仅核验设备和主实例状态"
  else
    fail "恢复记录无效，保留前缀供核查"
  fi
  expected=$(sha256sum "$WT_BASELINE" | cut -d' ' -f1)
  actual=$(installed_hash) || fail "恢复后无法读取设备 APK 摘要"
  [[ "$actual" == "$expected" ]] || fail "恢复后 APK 摘要未确认"
  main_api online --after "$before" >/dev/null || fail "主实例尚未确认该设备的新会话和原机器人绑定"
  echo "device restored: lab-apk=$actual main-device=$EXPECTED_DEVICE"
  $WT_SSH 'bash -s' <<EOF
$(prefix_guard)
listeners=\$(ss -H -ltnp 'sport = :$PORT')
if [ -n "\$listeners" ]; then
  pid=\$(printf '%s\n' "\$listeners" | grep -oE 'pid=[0-9]+' | cut -d= -f2 | sort -u)
  [[ "\$pid" =~ ^[0-9]+$ ]] && [ "\$(readlink "/proc/\$pid/exe")" = "\$PFX/b/wtos" ] &&
    [ "\$(readlink "/proc/\$pid/cwd")" = "\$PFX/b" ] || { echo '监听进程归属无法确认' >&2; exit 2; }
  kill "\$pid"
  for i in {1..20}; do [ ! -d "/proc/\$pid" ] && break; sleep 0.25; done
  [ ! -d "/proc/\$pid" ] || { echo '验收进程尚未退出' >&2; exit 2; }
fi
listeners=\$(ss -H -ltn 'sport = :$PORT')
[ -z "\$listeners" ] || exit 2
rm -rf -- "\$PFX"
[ ! -e "\$PFX" ] || exit 2
echo "验收前缀已移除，验收端口已释放"
EOF
  rm -f "$ENV_FILE"
  ;;
*) echo "usage: $0 up|status|down" >&2; exit 2;;
esac
