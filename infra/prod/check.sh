#!/usr/bin/env bash
# check.sh — 部署后验收：对着一个已经跑起来的服务端，逐项核对「生产形态」该成立的事实。
#
# 用法: check.sh --base https://wt.example.com [--admin-token-file FILE] [--expect-revision SHA] [--insecure]
#   --admin-token-file  含管理令牌的文件（issue-tokens 的输出）；给了才核对版本与令牌鉴权
#   --expect-revision   期望的服务端修订号（二进制 /server-version 上报的值）
#   --insecure          不校验证书（仅用于沙箱里的一次性自签证书；生产不要用）
#
# 任一项不成立即以非零退出，输出每项的实测值。接口路径来自服务端路由表：
#   /healthz /readyz（internal/api/api.go）、/admin/（-admin-ui）、
#   /api/v1/admin/server-version（internal/admin/admin.go）、
#   /api/v2/device-sessions/{id}（设备 WebSocket，internal/api/api.go）。
set -euo pipefail

BASE=""
INSECURE=""
TOKEN_FILE=""
EXPECT_REV=""
USAGE='用法: check.sh --base https://host[:port] [--admin-token-file FILE] [--expect-revision SHA] [--insecure]'

while [ $# -gt 0 ]; do
	case "$1" in
	--base) BASE="${2:-}"; shift 2 ;;
	--insecure) INSECURE="--insecure"; shift ;;
	--admin-token-file) TOKEN_FILE="${2:-}"; shift 2 ;;
	--expect-revision) EXPECT_REV="${2:-}"; shift 2 ;;
	-h | --help) sed -n '2,16p' "$0"; exit 0 ;;
	*) echo "未知参数: $1" >&2; echo "$USAGE" >&2; exit 64 ;;
	esac
done
[ -n "$BASE" ] || { echo "$USAGE" >&2; exit 64; }
BASE="${BASE%/}"

# shellcheck disable=SC2086  # $INSECURE 为空时不应产生空参数
code_of() { curl -sS $INSECURE -o /dev/null -m 10 -w '%{http_code}' "$@" 2>/dev/null || echo 000; }

FAIL=0
ok() { printf '  ok    %s\n' "$1"; }
bad() { printf '  FAIL  %s\n' "$1"; FAIL=1; }

echo "check: $BASE"

c=$(code_of "$BASE/healthz")
[ "$c" = 200 ] && ok "/healthz 200" || bad "/healthz = $c"

c=$(code_of "$BASE/readyz")
[ "$c" = 200 ] && ok "/readyz 200（数据库就绪）" || bad "/readyz = $c（服务未就绪：journalctl -u worktool-open -n 50）"

c=$(code_of "$BASE/admin/")
# shellcheck disable=SC2086
csp=$(curl -sS $INSECURE -m 10 -D - -o /dev/null "$BASE/admin/" 2>/dev/null | tr -d '\r' |
	awk 'tolower($1) == "content-security-policy:" { $1 = ""; sub(/^ +/, ""); print; exit }' || true)
if [ "$c" = 200 ] && [[ "$csp" == *"'self'"* ]] && [[ "$csp" != *"unsafe-eval"* ]] && [[ "$csp" != *"*"* ]]; then
	ok "管理台 /admin/ 200，CSP 含 'self'、无 unsafe-eval、无通配"
else
	bad "管理台: HTTP $c，CSP=[$csp]"
fi

# 设备接入端点：带 WebSocket 升级头访问一个不存在的会话。期望 101，或应用层返回的
# 404 {"error":"SESSION_NOT_FOUND"}（会话不存在）。只看状态码不够——不存在的路由同样是 404，
# 所以 4xx 时还必须看到应用自己的错误码，才能证明请求到达了设备会话处理器（2026-11-26 独立审计）。
# shellcheck disable=SC2086
ws_body="$(curl -sS $INSECURE -m 8 --http1.1 \
	-H 'Connection: Upgrade' -H 'Upgrade: websocket' -H 'Sec-WebSocket-Version: 13' \
	-H 'Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==' \
	"$BASE/api/v2/device-sessions/00000000-0000-4000-8000-000000000000" 2>/dev/null || true)"
ws_code="$(curl -sS $INSECURE -o /dev/null -m 8 --http1.1 \
	-H 'Connection: Upgrade' -H 'Upgrade: websocket' -H 'Sec-WebSocket-Version: 13' \
	-H 'Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==' \
	-w '%{http_code}' "$BASE/api/v2/device-sessions/00000000-0000-4000-8000-000000000000" 2>/dev/null || echo 000)"
case "$ws_code" in
101) ok "设备接入端点可达（握手头到达应用层，HTTP 101）" ;;
404)
	if [[ "$ws_body" == *'"error":"SESSION_NOT_FOUND"'* ]]; then
		ok "设备接入端点可达（应用层返回 SESSION_NOT_FOUND）"
	else
		bad "设备接入端点返回 404 但不是应用层的 SESSION_NOT_FOUND：$(printf '%s' "$ws_body" | cut -c1-80)"
	fi ;;
*) bad "设备接入端点异常（HTTP ${ws_code:-无响应}）——检查 TLS 与监听端口" ;;
esac

if [ -n "$TOKEN_FILE" ]; then
	if [ ! -s "$TOKEN_FILE" ]; then
		bad "令牌文件不存在或为空: $TOKEN_FILE"
	else
		# 文件里同时有 ADMIN_TOKEN= 与 APPROVER_TOKEN= 两行；这里取管理令牌。
		token=$(awk -F= '/^ADMIN_TOKEN=/ { print $2; exit }' "$TOKEN_FILE" | tr -d '\r\n')
		if [ -z "$token" ]; then
			bad "令牌文件里没有 ADMIN_TOKEN= 行"
		else
			# shellcheck disable=SC2086
			ver=$(curl -sS $INSECURE -m 10 -H "Authorization: Bearer $token" "$BASE/api/v1/admin/server-version" 2>/dev/null || true)
			c=$(code_of -H "Authorization: Bearer $token" "$BASE/api/v1/admin/server-version")
			[ "$c" = 200 ] && ok "/server-version 200（管理令牌鉴权通过）: $ver" || bad "/server-version = $c"
			if [ -n "$EXPECT_REV" ]; then
				case "$ver" in
				*"\"revision\":\"$EXPECT_REV\""*) ok "修订号与发布包一致: $EXPECT_REV" ;;
				*) bad "修订号不符: 期望 $EXPECT_REV，实际 $ver" ;;
				esac
			fi
			c=$(code_of -H "Authorization: Bearer not-a-real-token" "$BASE/api/v1/admin/server-version")
			case "$c" in
			401 | 403) ok "错误令牌被拒（HTTP $c）" ;;
			*) bad "错误令牌竟然返回 HTTP $c" ;;
			esac
		fi
	fi
fi

if [ "$FAIL" = 0 ]; then
	echo "结果: 全部通过"
else
	echo "结果: 有未通过项（见上）"
	exit 1
fi
