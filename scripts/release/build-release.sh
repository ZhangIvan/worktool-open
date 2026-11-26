#!/usr/bin/env bash
# build-release.sh — 从当前检出组装服务端发布件，并在出包前跑一遍部署包自测。
#
# 产出（默认 local-private/build/release/）:
#   worktool-open-server-<rev>-linux-amd64.tar.gz   Linux 部署包: worktool-open-server、wt-backup、admin-ui/、kit/、REVISION、SHA256SUMS
#   wtos-windows-amd64-<rev>.exe                    Windows 单文件
#   SHA256SUMS                                      上面两件的校验和
#
# 用法: scripts/release/build-release.sh [--version v0.1.0] [--out DIR] [--skip-ui] [--skip-selftest] [--allow-dirty]
#   --version        注入 /server-version 的 version。留空 = 二进制如实上报 unknown（打标签后再传）。
#   --skip-ui        不重新构建管理台前端（要求 admin-next/dist 已是最新）
#   --skip-selftest  不跑部署包自测（不建议）
#   --allow-dirty    工作树有未提交改动时仍然出包（修订号会带 -dirty）
#
# App 的签名包不在这里：见 docs/ops/SIGNING.md（gradle assembleRelease + WORKTOOL_* 四个环境变量，或 CI）。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"   # 之后的相对路径（Dockerfile 模板、git 状态）都以仓库根为准，从任何目录调用都可以
VERSION=""
OUT="$ROOT/local-private/build/release"
SKIP_UI=0
SKIP_SELFTEST=0
ALLOW_DIRTY=0
while [ $# -gt 0 ]; do
	case "$1" in
	--version) VERSION="${2:-}"; shift 2 ;;
	--out) OUT="${2:-}"; shift 2 ;;
	--skip-ui) SKIP_UI=1; shift ;;
	--skip-selftest) SKIP_SELFTEST=1; shift ;;
	--allow-dirty) ALLOW_DIRTY=1; shift ;;
	-h | --help) sed -n '2,17p' "$0"; exit 0 ;;
	*) echo "未知参数: $1" >&2; exit 64 ;;
	esac
done

REV="$(git -C "$ROOT" rev-parse HEAD)"
SHORT="$(git -C "$ROOT" rev-parse --short HEAD)"
BUILD_TIME="$(git -C "$ROOT" log -1 --format=%cI HEAD)"
if [ -n "$(git -C "$ROOT" status --porcelain)" ]; then
	[ "$ALLOW_DIRTY" = 1 ] || { echo "工作树有未提交改动；先提交，或显式 --allow-dirty" >&2; exit 1; }
	SHORT="$SHORT-dirty"
fi

# 构建信息三个注入点与 infra/server.Dockerfile 同源；这里从 Dockerfile 取模板，避免两处各写一份。
LDFLAGS="$(WT_BUILD_VERSION="$VERSION" WT_BUILD_REVISION="$REV" WT_BUILD_TIME="$BUILD_TIME" python3 - <<'PY'
import os, re
s = open('infra/server.Dockerfile', encoding='utf-8').read()
m = re.search(r'-ldflags="([^"]+)"', s)
print(m.group(1).replace('${WT_BUILD_VERSION}', os.environ['WT_BUILD_VERSION'])
      .replace('${WT_BUILD_REVISION}', os.environ['WT_BUILD_REVISION'])
      .replace('${WT_BUILD_TIME}', os.environ['WT_BUILD_TIME']))
PY
)"

STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT
echo "==> revision $REV  version ${VERSION:-<none: reported as unknown>}"
if [ "$SKIP_UI" != 1 ]; then
	echo "==> 管理台前端（admin-next）生产构建"
	# 构建失败必须让出包失败：绝不能拿着上一轮的 dist 继续出包。
	if ! (cd "$ROOT/admin-next" && npm ci --no-audit --no-fund >"$STAGE/npm-ci.log" 2>&1 && npm run build >"$STAGE/ui.log" 2>&1); then
		echo "管理台前端构建失败（npm ci 或 vite build）:" >&2
		tail -n 15 "$STAGE/npm-ci.log" "$STAGE/ui.log" >&2 2>/dev/null || true
		exit 1
	fi
	grep -E "built in" "$STAGE/ui.log" || true
fi
[ -s "$ROOT/admin-next/dist/index.html" ] || { echo "admin-next/dist 不存在或是旧的空壳" >&2; exit 1; }

NAME="worktool-open-server-$SHORT-linux-amd64"
PKG="$STAGE/$NAME"
mkdir -p "$PKG/kit" "$OUT"

echo "==> 服务端（linux/amd64，免 CGO）与备份工具"
(cd "$ROOT/server" && CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -trimpath -ldflags="$LDFLAGS" -o "$PKG/worktool-open-server" ./cmd/server)
(cd "$ROOT/server" && CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -trimpath -o "$PKG/wt-backup" ./cmd/wt-backup)
echo "==> 服务端（windows/amd64）"
(cd "$ROOT/server" && CGO_ENABLED=0 GOOS=windows GOARCH=amd64 go build -trimpath -ldflags="$LDFLAGS" -o "$OUT/wtos-windows-amd64-$SHORT.exe" ./cmd/server)

cp -R "$ROOT/admin-next/dist" "$PKG/admin-ui"
cp "$ROOT"/infra/prod/* "$PKG/kit/"
# 已安装修订号：install.sh 把它传给 check.sh --expect-revision，验收时核对「跑的就是这个版本」。
printf '%s\n' "$REV" >"$PKG/REVISION"
(cd "$PKG" && sha256sum worktool-open-server wt-backup >SHA256SUMS)

if [ "$SKIP_SELFTEST" != 1 ]; then
	echo "==> 部署包自测（infra/prod/selftest.sh）"
	bash "$ROOT/infra/prod/selftest.sh" --bundle "$PKG"
fi

tar -C "$STAGE" -czf "$OUT/$NAME.tar.gz" "$NAME"
rm -rf "$OUT/$NAME"
cp -R "$PKG" "$OUT/$NAME"
(cd "$OUT" && sha256sum "$NAME.tar.gz" "wtos-windows-amd64-$SHORT.exe" >"SHA256SUMS-$SHORT")
echo "==> 完成"
(cd "$OUT" && cat "SHA256SUMS-$SHORT")
