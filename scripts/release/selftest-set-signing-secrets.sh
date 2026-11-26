#!/usr/bin/env bash
# selftest-set-signing-secrets.sh — 用一个假的 gh 验证 set-signing-secrets.ps1 的行为（不触网、不需要 GitHub）。
#
# 核对: 四个 secret 的名字与传入值（标准输入的长度与哈希）、--repo 透传、缺省仓库根目录的推导、
#       密钥内容不出现在输出里、不落任何临时文件、缺密钥文件退出 2、gh 失败退出 1。
# 用法: selftest-set-signing-secrets.sh            （需要 PATH 里有 pwsh；或用环境变量 PWSH=/path/to/pwsh）
# 说明: 沙箱/CI 在 Linux 上跑的是 PowerShell 7；脚本本身按 Windows PowerShell 5.1 的约束编写
#       （纯 ASCII、CRLF、不嵌套双引号），见 scripts/release/set-signing-secrets.ps1。
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PWSH="${PWSH:-pwsh}"
"$PWSH" -NoProfile -Command '$PSVersionTable.PSVersion.Major' >/dev/null 2>&1 || { echo "找不到 pwsh（可用 PWSH=/path/to/pwsh 指定）" >&2; exit 66; }

WORK="$(mktemp -d "${TMPDIR:-/tmp}/wt-secrets-selftest.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/repo/secrets" "$WORK/bin" "$WORK/tmp"
head -c 2726 /dev/urandom >"$WORK/repo/secrets/worktool-open.jks"
PASS='CorrectHorseBattery-Staple-0123456789'
printf '%s\r\n' "$PASS" >"$WORK/repo/secrets/keystore-pass.txt" # Windows 行尾：脚本必须去掉

# 假的 gh：记下参数、标准输入的字节数与哈希；FAKE_GH_FAIL 非空时失败。
cat >"$WORK/bin/gh" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
tmp="$(mktemp)"
cat >"$tmp"
printf '%s\t%s\t%s\n' "$*" "$(wc -c <"$tmp" | tr -d ' ')" "$(sha256sum "$tmp" | cut -c1-64)" >>"${FAKE_GH_LOG:?}"
rm -f "$tmp"
[ -z "${FAKE_GH_FAIL:-}" ]
EOF
chmod +x "$WORK/bin/gh"

run() {
	PATH="$WORK/bin:$PATH" FAKE_GH_LOG="$WORK/gh.log" TMPDIR="$WORK/tmp" DOTNET_SYSTEM_GLOBALIZATION_INVARIANT=1 \
		"$PWSH" -NoProfile -File "$HERE/set-signing-secrets.ps1" "$@" >"$WORK/out.log" 2>&1 || return $?
	return 0
}
sha_of() { printf '%s' "$1" | sha256sum | cut -c1-64; }
FAIL=0
ok() { printf '  ok    %s\n' "$1"; }
bad() { printf '  FAIL  %s\n' "$1"; FAIL=1; }
line() { awk -F'\t' -v k="$1" 'index($1, k) == 1 { print; exit }' "$WORK/gh.log"; }
check_row() { # $1=key  $2=expected args  $3=expected sha
	row="$(line "secret set $1")"
	if [ -z "$row" ]; then bad "没有调用 gh 设置 $1"; return; fi
	args="$(printf '%s' "$row" | cut -f1)"
	sha="$(printf '%s' "$row" | cut -f3)"
	[ "$args" = "$2" ] && ok "$1: 参数正确（$2）" || bad "$1: 参数不对: $args"
	[ "$sha" = "$3" ] && ok "$1: 传入值的哈希与预期一致" || bad "$1: 传入值不对（sha $sha，预期 $3）"
}

B64="$(base64 -w0 "$WORK/repo/secrets/worktool-open.jks")"
PASS_SHA="$(sha_of "$PASS")"

echo "== 1. 正常路径（显式仓库根目录 + --repo）"
: >"$WORK/gh.log"
rc=0; run -RepoRoot "$WORK/repo" -Repo owner/name || rc=$?
[ "$rc" = 0 ] && ok "退出 0" || bad "退出 $rc: $(tail -3 "$WORK/out.log" | tr '\n' ' ')"
[ "$(wc -l <"$WORK/gh.log" | tr -d ' ')" = 4 ] && ok "恰好调用 gh 四次" || bad "调用次数不对: $(wc -l <"$WORK/gh.log")"
check_row WORKTOOL_KEYSTORE_B64 "secret set WORKTOOL_KEYSTORE_B64 --repo owner/name" "$(sha_of "$B64")"
check_row WORKTOOL_STORE_PASSWORD "secret set WORKTOOL_STORE_PASSWORD --repo owner/name" "$PASS_SHA"
check_row WORKTOOL_KEY_ALIAS "secret set WORKTOOL_KEY_ALIAS --repo owner/name" "$(sha_of worktool-open)"
check_row WORKTOOL_KEY_PASSWORD "secret set WORKTOOL_KEY_PASSWORD --repo owner/name" "$PASS_SHA"
b64row="$(line "secret set WORKTOOL_KEYSTORE_B64")"
[ "$(printf '%s' "$b64row" | cut -f2)" = "${#B64}" ] && ok "密钥 base64 的字节数一致（无多余换行）" || bad "密钥 base64 字节数不一致"
pwrow="$(line "secret set WORKTOOL_STORE_PASSWORD")"
[ "$(printf '%s' "$pwrow" | cut -f2)" = "${#PASS}" ] && ok "口令字节数一致（CRLF 已去掉、无多余换行）" || bad "口令字节数不一致"
if grep -qF "$PASS" "$WORK/out.log" || grep -qF "$B64" "$WORK/out.log"; then bad "口令或密钥内容出现在输出里"; else ok "输出里没有密钥内容"; fi
# 值只经管道传给 gh：运行后临时目录里不应留下任何文件，更不能出现口令。
if [ -n "$(ls -A "$WORK/tmp" 2>/dev/null)" ]; then bad "临时目录里留下了文件: $(ls -A "$WORK/tmp" | tr '\n' ' ')"; else ok "没有落任何临时文件"; fi
if grep -rqF "$PASS" "$WORK/tmp" "$WORK/out.log" 2>/dev/null; then bad "口令出现在临时目录或输出里"; else ok "口令只经过了管道"; fi

echo "== 2. 缺省仓库根目录（按脚本自身位置推导，不带 --repo）"
mkdir -p "$WORK/repo/scripts/release"
cp "$HERE/set-signing-secrets.ps1" "$WORK/repo/scripts/release/"
: >"$WORK/gh.log"
rc=0; PATH="$WORK/bin:$PATH" FAKE_GH_LOG="$WORK/gh.log" TMPDIR="$WORK/tmp" DOTNET_SYSTEM_GLOBALIZATION_INVARIANT=1 \
	"$PWSH" -NoProfile -File "$WORK/repo/scripts/release/set-signing-secrets.ps1" >"$WORK/out.log" 2>&1 || rc=$?
[ "$rc" = 0 ] && [ "$(wc -l <"$WORK/gh.log" | tr -d ' ')" = 4 ] && ok "找到仓库根目录下的 secrets 并设置四项" || bad "退出 $rc，调用 $(wc -l <"$WORK/gh.log") 次"
[ "$(line "secret set WORKTOOL_KEY_ALIAS" | cut -f1)" = "secret set WORKTOOL_KEY_ALIAS" ] && ok "不带 --repo 时参数里没有 --repo" || bad "--repo 透传不对"

echo "== 3. 缺密钥文件 → 退出 2，且不调用 gh"
rm -f "$WORK/repo/secrets/worktool-open.jks"
: >"$WORK/gh.log"
rc=0; run -RepoRoot "$WORK/repo" || rc=$?
[ "$rc" = 2 ] && [ ! -s "$WORK/gh.log" ] && ok "退出 2，未调用 gh" || bad "退出 $rc，调用 $(wc -l <"$WORK/gh.log" | tr -d ' ') 次"

echo "== 4. gh 失败 → 退出 1，临时目录仍被删除"
head -c 2726 /dev/urandom >"$WORK/repo/secrets/worktool-open.jks"
: >"$WORK/gh.log"
rc=0; FAKE_GH_FAIL=1 run -RepoRoot "$WORK/repo" || rc=$?
[ "$rc" = 1 ] && ok "退出 1" || bad "退出 $rc"
grep -q "gh secret set failed" "$WORK/out.log" && ok "报出失败的 secret 名" || bad "没有失败信息"
if [ -n "$(ls -A "$WORK/tmp" 2>/dev/null)" ]; then bad "失败路径上留下了临时文件"; else ok "失败路径上没有留下临时文件"; fi

echo
if [ "$FAIL" = 0 ]; then echo "selftest: 全部通过"; else echo "selftest: 有未通过项"; fi
exit "$FAIL"
