#!/usr/bin/env bash
# Offline checks of the same entry point used on a device. No remote or write-capable adb command is available.
set -euo pipefail
script="$(dirname "$0")/lab-acceptance-env.sh"
export WT_ADB=mock_adb WT_SSH=mock_ssh WT_APKSIGNER=mock_signer
export WT_BASELINE="$script" WT_APK="$0" WT_MAIN_TOKEN=fixture
unset WT_MAIN_TOKEN_FILE
export MOCK_HASH
MOCK_HASH=$(sha256sum "$WT_BASELINE" | cut -d' ' -f1)
mock_adb() {
  case "$*" in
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
  "occupied|echo \$HOME"|"no-owner|echo \$HOME") echo /home/fixture ;;
  "occupied|bash -s"|"no-owner|bash -s") bash -s ;;
  *) echo UNEXPECTED_SSH >&2; return 98 ;;
  esac
}
ss() { [[ "${MOCK_REMOTE:-}" == occupied ]] || return 98; echo "test-listener"; }
mkdir() { echo UNEXPECTED_MKDIR >&2; return 98; }
export -f mock_adb mock_signer mock_ssh ss mkdir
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
echo 'lab preflight: eight offline cases passed'
