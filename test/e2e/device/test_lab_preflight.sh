#!/usr/bin/env bash
# Offline checks of the same entry point used on a device. No remote or write-capable adb command is available.
set -euo pipefail
script="$(dirname "$0")/lab-acceptance-env.sh"
export WT_PYTHON=python3 WT_ADB=mock_adb WT_SSH=mock_ssh WT_APKSIGNER=mock_signer
export WT_BASELINE="$script" WT_APK="$0" WT_MAIN_TOKEN=fixture
unset WT_MAIN_TOKEN_FILE
export MOCK_HASH
MOCK_HASH=$(sha256sum "$WT_BASELINE" | cut -d' ' -f1)
mock_adb() {
  case "$*" in
  "shell getprop ro.serialno") echo "${MOCK_SERIAL:-abe422c6}" ;;
  "shell pm path cn.worktool.open.lab") echo "package:/data/app/test/base.apk" ;;
  "shell sha256sum /data/app/test/base.apk") echo "$MOCK_HASH  /data/app/test/base.apk" ;;
  *) echo UNEXPECTED_ADB >&2; return 97 ;;
  esac
}
mock_signer() {
  local digit=1
  if [[ "$3" == "$WT_APK" ]]; then digit=${MOCK_CERT:-1}; fi
  printf 'Signer #1 certificate SHA-256 digest: %s\n' "$(printf '%064d' "$digit")"
}
mock_ssh() {
  case "${MOCK_REMOTE:-deny}|$*" in
  "occupied|echo \$HOME"|"no-owner|echo \$HOME"|"resume|echo \$HOME") echo /home/fixture ;;
  "resume|bash -s")
    local program
    program=$(cat)
    if [[ "$program" == *".restore-started"* ]]; then printf 'verify:100:%064d\n' 0
    elif [[ "$program" == *".main-before"* ]]; then printf 'lab-40b9b02443801ecd 90:%064d\n' "${MOCK_BINDING:-0}"
    elif [[ "$program" == *".worktool-acceptance"* ]]; then return 0
    else echo UNEXPECTED_SSH >&2; return 98; fi ;;
  "occupied|bash -s"|"no-owner|bash -s") bash -s ;;
  *) echo UNEXPECTED_SSH >&2; return 98 ;;
  esac
}
ss() { [[ "${MOCK_REMOTE:-}" == occupied ]] || return 98; echo "test-listener"; }
mkdir() { echo UNEXPECTED_MKDIR >&2; return 98; }
python3() {
  if [[ "${MOCK_REMOTE:-}" == resume && "$1" == -IB && "$2" == */lab_main_pairing.py ]]; then
    case "$5" in
    registered) printf '111:%064d\n' 0; return ;;
    online) [[ "$6" == --after && "$7" == "$(printf '100:%064d' 0)" && "${MOCK_ONLINE:-yes}" == yes ]]; return ;;
    esac
  fi
  if [[ "$1" == -IB && "$2" == */lab_main_pairing.py && "$3" == 192.168.5.53 &&
        "$4" == lab-40b9b02443801ecd && "$5" == online && $# == 5 ]]; then
    [[ "${MOCK_ONLINE:-yes}" == yes ]] || return 1; printf '123:%064d\n' 0; return
  fi
  echo UNEXPECTED_API >&2; return 97
}
export -f python3 mock_adb mock_signer mock_ssh ss mkdir
check() {
  local want=$1 phrase=$2 result=0 output
  shift 2
  output=$("$@" 2>&1) || result=$?
  if [[ "$result" != "$want" || "$output" != *"$phrase"* || "$output" == *UNEXPECTED_* ]]; then
    echo "Unexpected result ($result): $output" >&2
    return 1
  fi
}
check 0 'preflight passed' bash "$script" preflight
check 2 'APK 摘要' env MOCK_HASH=invalid bash "$script" up
check 2 '签名不一致' env MOCK_CERT=2 bash "$script" up
check 2 '恢复凭据' env -u WT_MAIN_TOKEN bash "$script" up
check 2 '恢复凭据' env -u WT_MAIN_TOKEN bash "$script" down
check 2 '端口已占用' env MOCK_REMOTE=occupied WT_BIN="$(command -v bash)" bash "$script" up
check 2 '归属无法确认' env MOCK_REMOTE=no-owner WT_PREFIX=/home/fixture/wt-capacc-missing bash "$script" down
check 2 '前缀不在专用范围内' env MOCK_REMOTE=no-owner WT_PREFIX=/home/fixture bash "$script" down
check 2 '在线核验失败' env MOCK_ONLINE=no bash "$script" up
check 2 '物理设备' env MOCK_SERIAL=other bash "$script" down
# No actual local cleanup or remote mutation in the resume simulation.
rm() { [[ "$*" == "-f /unused-fixture-env" ]] || { echo UNEXPECTED_RM >&2; return 98; }; }
export -f rm
check 2 '尚未确认' env MOCK_REMOTE=resume MOCK_ONLINE=no WT_ENV_FILE=/unused-fixture-env bash "$script" down
check 0 'device restored:' env MOCK_REMOTE=resume WT_ENV_FILE=/unused-fixture-env bash "$script" down
check 2 '绑定不一致' env MOCK_REMOTE=resume MOCK_BINDING=1 bash "$script" down
echo 'lab preflight: thirteen offline cases passed'
