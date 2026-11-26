#!/usr/bin/env bash
# install.sh — WorkTool-Open 生产部署包：安装 / 升级 / 回滚 / 令牌 / 日常操作。
#
# 用法:
#   sudo bash install.sh install [--bundle DIR] [--port 443] [--domain NAME] [--external-callbacks]
#   sudo bash install.sh upgrade [--bundle DIR]     换新版本；启动后健康检查不过自动回滚
#   sudo bash install.sh rollback                   回到上一版二进制与管理台前端
#   sudo bash install.sh issue-tokens               签发管理令牌与审批令牌（只显示一次）
#   sudo bash install.sh start | stop | restart | status | check
#   sudo bash install.sh uninstall [--yes]
#   bash install.sh print-execstart                 打印启动命令与环境文件路径
#
# 发布包目录布局（--bundle；缺省 = 本脚本所在目录的上一级）:
#   worktool-open-server   wt-backup   admin-ui/   kit/（本脚本及同目录文件）   SHA256SUMS
#
# 演练前缀（沙箱自测用）: 设 WT_PREFIX=/某个目录 时不建用户、不用 systemd，
# 全部文件落在前缀下，进程用 pid 文件管理。真实部署不要设它。
set -euo pipefail

SERVICE=worktool-open
KIT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PREFIX="${WT_PREFIX:-}"
BIN="$PREFIX/usr/local/bin/worktool-open-server"
BACKUP_BIN="$PREFIX/usr/local/bin/wt-backup"
OPT="$PREFIX/opt/worktool-open"
UI_DIR="$OPT/admin-ui"
ETC="$PREFIX/etc/worktool-open"
TLS_DIR="$ETC/tls"
ENV_FILE="$ETC/server.env"
STATE="$PREFIX/var/lib/worktool-open"
UNIT_DIR="$PREFIX/etc/systemd/system"
LOG="$STATE/server.log"
PIDFILE="$STATE/worktool-open.pid"
TOKENS_FILE="${WT_TOKENS_FILE:-$PREFIX/root/worktool-open-tokens.txt}"

MODE=""
BUNDLE=""
PORT="${WT_PORT:-443}"
DOMAIN="${WT_DOMAIN:-}"
EXTERNAL_CB="${WT_EXTERNAL_CALLBACKS:-0}"
NO_START="${WT_NO_START:-0}"
ASSUME_YES=0
CHECK_URL=""
ENVARGS=()

log() { printf '%s\n' "$*"; }
die() { printf 'FATAL: %s\n' "$*" >&2; exit 1; }
is_prefix() { [ -n "$PREFIX" ]; }
have_systemd() { ! is_prefix && [ -d /run/systemd/system ]; }
gen_secret() { od -An -N32 -tx1 /dev/urandom | tr -d ' \n'; }

usage() { sed -n '2,20p' "$0"; }

while [ $# -gt 0 ]; do
	case "$1" in
	install | upgrade | rollback | issue-tokens | start | stop | restart | status | check | uninstall | print-execstart)
		MODE="$1"; shift ;;
	--bundle) BUNDLE="${2:-}"; shift 2 ;;
	--port) PORT="${2:-}"; shift 2 ;;
	--domain) DOMAIN="${2:-}"; shift 2 ;;
	--external-callbacks) EXTERNAL_CB=1; shift ;;
	--no-start) NO_START=1; shift ;;
	--check-url) CHECK_URL="${2:-}"; shift 2 ;;
	--yes | -y) ASSUME_YES=1; shift ;;
	-h | --help) usage; exit 0 ;;
	*) echo "未知参数: $1" >&2; usage >&2; exit 64 ;;
	esac
done
[ -n "$MODE" ] || { usage >&2; exit 64; }
case "$PORT" in '' | *[!0-9]*) die "--port 须为整数: $PORT" ;; esac

need_root() {
	is_prefix && return 0
	[ "$(id -u)" = 0 ] || die "请以 root 运行（或用 WT_PREFIX 做演练前缀安装）"
}

ensure_user() {
	is_prefix && return 0
	getent group "$SERVICE" >/dev/null || groupadd --system "$SERVICE"
	if ! getent passwd "$SERVICE" >/dev/null; then
		nologin="$(command -v nologin || echo /usr/sbin/nologin)"
		useradd --system --gid "$SERVICE" --home-dir "/var/lib/$SERVICE" --no-create-home --shell "$nologin" "$SERVICE"
	fi
}

resolve_bundle() {
	if [ -z "$BUNDLE" ]; then
		parent="$(cd "$KIT_DIR/.." && pwd)"
		if [ -x "$parent/worktool-open-server" ] && [ -d "$parent/admin-ui" ]; then BUNDLE="$parent"; else BUNDLE="$KIT_DIR"; fi
	fi
	BUNDLE="$(cd "$BUNDLE" 2>/dev/null && pwd)" || die "--bundle 目录不存在: $BUNDLE"
	[ -x "$BUNDLE/worktool-open-server" ] || die "发布包里没有 worktool-open-server: $BUNDLE"
	[ -x "$BUNDLE/wt-backup" ] || die "发布包里没有 wt-backup: $BUNDLE"
	[ -d "$BUNDLE/admin-ui" ] || die "发布包里没有 admin-ui/: $BUNDLE"
	if [ -f "$BUNDLE/SHA256SUMS" ]; then
		(cd "$BUNDLE" && sha256sum --quiet -c SHA256SUMS) || die "发布包校验和不符（SHA256SUMS）"
	fi
}

stage_files() {
	mkdir -p "$PREFIX/usr/local/bin" "$OPT" "$STATE"
	install -m 0755 "$BUNDLE/worktool-open-server" "$BIN.new"
	install -m 0755 "$BUNDLE/wt-backup" "$BACKUP_BIN"
	rm -rf "$UI_DIR.new"
	cp -R "$BUNDLE/admin-ui" "$UI_DIR.new"
	rm -rf "$OPT/kit"
	mkdir -p "$OPT/kit"
	cp -R "$KIT_DIR"/. "$OPT/kit/"
}

# 上一版二进制与前端留作 .prev，供升级失败时回滚。
promote_files() {
	if [ -f "$BIN" ]; then cp -p "$BIN" "$BIN.prev"; fi
	mv "$BIN.new" "$BIN"
	if [ -d "$UI_DIR" ]; then rm -rf "$UI_DIR.prev"; mv "$UI_DIR" "$UI_DIR.prev"; fi
	mv "$UI_DIR.new" "$UI_DIR"
}

rollback_files() {
	[ -f "$BIN.prev" ] || die "没有可回滚的上一版二进制（$BIN.prev 不存在）"
	mv -f "$BIN.prev" "$BIN"
	if [ -d "$UI_DIR.prev" ]; then rm -rf "$UI_DIR"; mv "$UI_DIR.prev" "$UI_DIR"; fi
}

write_env() {
	[ -f "$ENV_FILE" ] && return 0
	mkdir -p "$ETC"
	sed \
		-e "s#^WT_LISTEN=.*#WT_LISTEN=:$PORT#" \
		-e "s#^WT_TLS_CERT=.*#WT_TLS_CERT=$TLS_DIR/fullchain.pem#" \
		-e "s#^WT_TLS_KEY=.*#WT_TLS_KEY=$TLS_DIR/privkey.pem#" \
		-e "s#^WT_DB=.*#WT_DB=$STATE/worktool.db#" \
		-e "s#^WT_ALLOW_NONLOOPBACK_CALLBACK=.*#WT_ALLOW_NONLOOPBACK_CALLBACK=$EXTERNAL_CB#" \
		-e "s#__GENERATED_BY_INSTALL__#$(gen_secret)#" \
		"$KIT_DIR/server.env.example" >"$ENV_FILE.tmp"
	chmod 0600 "$ENV_FILE.tmp"
	mv "$ENV_FILE.tmp" "$ENV_FILE"
	if ! is_prefix; then chown "root:$SERVICE" "$ENV_FILE"; chmod 0640 "$ENV_FILE"; fi
}

install_units() {
	have_systemd || return 0
	mkdir -p "$UNIT_DIR"
	install -m 0644 "$KIT_DIR/$SERVICE.service" "$UNIT_DIR/$SERVICE.service"
	install -m 0644 "$KIT_DIR/$SERVICE-backup.service" "$UNIT_DIR/$SERVICE-backup.service"
	install -m 0644 "$KIT_DIR/$SERVICE-backup.timer" "$UNIT_DIR/$SERVICE-backup.timer"
	systemctl daemon-reload
}

load_env() {
	[ -f "$ENV_FILE" ] || die "缺少配置文件 $ENV_FILE（先执行 install）"
	ENVARGS=()
	while IFS= read -r line || [ -n "$line" ]; do
		case "$line" in '' | '#'*) ;; *=*) ENVARGS+=("$line") ;; esac
	done <"$ENV_FILE"
}

certs_present() { [ -s "$TLS_DIR/fullchain.pem" ] && [ -s "$TLS_DIR/privkey.pem" ]; }

srv_start() {
	load_env
	if have_systemd; then systemctl restart "$SERVICE"; return 0; fi
	is_prefix || die "本机没有运行 systemd；可改用 WT_PREFIX 做演练前缀安装"
	# 没有 systemd 的 restart 语义：必须先停掉在跑的实例，否则升级后应答健康检查的仍是旧进程
	#（部署包自测首跑时正是这里让一个「起不来」的版本被判成了升级成功）。
	srv_stop
	mkdir -p "$STATE"
	nohup setsid env -i "${ENVARGS[@]}" PATH="$PATH" "$BIN" -admin-ui "$UI_DIR" >>"$LOG" 2>&1 </dev/null &
	echo $! >"$PIDFILE"
}

srv_stop() {
	if have_systemd; then systemctl stop "$SERVICE"; return 0; fi
	if [ -f "$PIDFILE" ]; then
		pid="$(cat "$PIDFILE" 2>/dev/null || true)"
		if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
			kill "$pid"
			for _ in $(seq 1 20); do kill -0 "$pid" 2>/dev/null || break; sleep 0.5; done
			kill -0 "$pid" 2>/dev/null && kill -9 "$pid" || true
		fi
		rm -f "$PIDFILE"
	fi
}

srv_status() {
	if have_systemd; then systemctl --no-pager --lines=0 status "$SERVICE"; return 0; fi
	if [ -f "$PIDFILE" ] && kill -0 "$(cat "$PIDFILE")" 2>/dev/null; then
		log "运行中（pid $(cat "$PIDFILE")，演练前缀模式）"
	else
		log "未运行"
		return 3
	fi
}

wait_ready() {
	url="$1" tries="${2:-60}"
	for _ in $(seq 1 "$tries"); do
		c="$(curl -sS --insecure -m 3 -o /dev/null -w '%{http_code}' "$url/readyz" 2>/dev/null || true)"
		[ "$c" = 200 ] && return 0
		sleep 1
	done
	return 1
}

# 验收地址：优先 --check-url；其次 --domain；否则本机（仅演练前缀下允许跳过证书校验）。
check_args() {
	CHECK_ARGS=(--base "${CHECK_URL:-https://${DOMAIN:-localhost}:$PORT}")
	if [ -z "$CHECK_URL" ] && [ -z "$DOMAIN" ]; then
		is_prefix || die "生产验收必须能按域名校验证书：请加 --domain，或显式 --check-url"
		CHECK_ARGS+=(--insecure)
	fi
	if [ -s "$TOKENS_FILE" ]; then CHECK_ARGS+=(--admin-token-file "$TOKENS_FILE"); fi
}

run_check() { check_args; "$KIT_DIR/check.sh" "${CHECK_ARGS[@]}"; }

print_acme() {
	cat <<EOF
  下一步 —— 签发公信证书（以 acme.sh + Let's Encrypt 为例；换别的 ACME 客户端亦可）:

  # 1) 安装 ACME 客户端（也可用发行版软件源里的 acme 客户端 / certbot）
  curl https://get.acme.sh | sh -s email=you@example.com

  # 2) 签发。standalone 模式只在签发时临时占用 80 端口做校验；服务端监听 ${PORT}，互不冲突。
  ~/.acme.sh/acme.sh --issue --standalone -d YOUR_DOMAIN

  # 3) 把证书装到服务端目录，并让每次续期后自动重启服务端。
  ~/.acme.sh/acme.sh --install-cert -d YOUR_DOMAIN \\
    --key-file $TLS_DIR/privkey.pem \\
    --fullchain-file $TLS_DIR/fullchain.pem \\
    --reloadcmd 'chgrp $SERVICE $TLS_DIR/privkey.pem && chmod 640 $TLS_DIR/privkey.pem && systemctl restart $SERVICE'

  # 4) 启动并验收
  sudo bash $KIT_DIR/install.sh start --domain YOUR_DOMAIN

  前提: 域名的 A/AAAA 记录已指向本机，防火墙/安全组放行 80 与 ${PORT}。
EOF
}

do_install() {
	need_root
	resolve_bundle
	ensure_user
	fresh=0
	[ -f "$ENV_FILE" ] || fresh=1
	stage_files
	write_env
	promote_files
	install_units
	log "已安装: $BIN"
	log "        $UI_DIR"
	log "        $ENV_FILE"
	if ! certs_present; then
		log ""
		log "文件与配置已就位，但还没有证书 —— 服务未启动。"
		print_acme
		exit 0
	fi
	if [ "$NO_START" = 1 ]; then log "按要求未启动（--no-start）。"; exit 0; fi
	if have_systemd; then systemctl enable "$SERVICE" "$SERVICE-backup.timer" >/dev/null 2>&1 || true; fi
	srv_start
	wait_ready "https://127.0.0.1:$PORT" || die "启动后 60 秒内未就绪，看日志: journalctl -u $SERVICE -n 50（演练: $LOG）"
	run_check || die "部署后验收未通过"
	if [ "$fresh" = 1 ]; then
		log ""
		log "首次安装完成。签发管理令牌与审批令牌（只显示一次，请立即保存到密码管理器）:"
		log "  sudo bash $KIT_DIR/install.sh issue-tokens"
	fi
}

do_upgrade() {
	need_root
	[ -x "$BIN" ] || die "尚未安装（找不到 $BIN），请先 install"
	resolve_bundle
	stage_files
	promote_files
	install_units
	srv_start
	if ! wait_ready "https://127.0.0.1:$PORT" 30; then
		log "新版本启动后 30 秒内未就绪 —— 回滚到上一版"
		srv_stop
		rollback_files
		srv_start
		wait_ready "https://127.0.0.1:$PORT" 30 || die "回滚后仍未就绪，需要人工介入"
		die "升级失败，已回滚到上一版（服务已恢复）"
	fi
	if ! run_check; then
		log "部署后验收未通过 —— 回滚到上一版"
		srv_stop
		rollback_files
		srv_start
		wait_ready "https://127.0.0.1:$PORT" 30 || die "回滚后仍未就绪，需要人工介入"
		die "升级失败（验收未过），已回滚到上一版（服务已恢复）"
	fi
	log "升级完成并通过验收: $(sha256sum "$BIN" | cut -c1-16)…"
}

do_rollback() {
	need_root
	srv_stop
	rollback_files
	if certs_present; then
		srv_start
		wait_ready "https://127.0.0.1:$PORT" 30 || die "回滚后未就绪"
		run_check || die "回滚后验收未通过"
	fi
	log "已回滚到上一版"
}

issue_one() {
	# 令牌签发会打开数据库：数据库归服务用户所有，所以真实部署下以服务用户身份执行。
	if is_prefix; then
		(cd "$STATE" && env -i "${ENVARGS[@]}" PATH="$PATH" "$BIN" "$1" 2>/dev/null)
	else
		(cd "$STATE" && runuser -u "$SERVICE" -- env -i "${ENVARGS[@]}" PATH="$PATH" "$BIN" "$1" 2>/dev/null)
	fi
}

do_issue_tokens() {
	need_root
	[ -x "$BIN" ] || die "尚未安装"
	load_env
	mkdir -p "$STATE" "$(dirname "$TOKENS_FILE")"
	admin="$(issue_one -issue-admin-token | awk -F= '/^ADMIN_TOKEN=/ { print; exit }' || true)"
	approver="$(issue_one -issue-approver-token | awk -F= '/^APPROVER_TOKEN=/ { print; exit }' || true)"
	[ -n "$admin" ] && [ -n "$approver" ] || die "签发失败（看服务端输出）"
	umask 077
	printf '%s\n%s\n' "$admin" "$approver" >"$TOKENS_FILE"
	chmod 0600 "$TOKENS_FILE"
	log "$admin"
	log "$approver"
	log ""
	log "两个令牌只显示这一次（库内仅存哈希），已写入 $TOKENS_FILE。"
	log "  管理令牌   → 浏览器打开 https://YOUR_DOMAIN/admin/ 粘贴登录"
	log "  审批令牌   → 管理台「L2 审批」页使用，只用于决议；不要与业务系统共用"
}

do_uninstall() {
	need_root
	srv_stop
	if have_systemd; then
		systemctl disable "$SERVICE" "$SERVICE-backup.timer" 2>/dev/null || true
		rm -f "$UNIT_DIR/$SERVICE.service" "$UNIT_DIR/$SERVICE-backup.service" "$UNIT_DIR/$SERVICE-backup.timer"
		systemctl daemon-reload
	fi
	rm -rf "$OPT" "$BIN" "$BIN.prev" "$BACKUP_BIN"
	log "已移除程序文件。配置（$ETC）与数据（$STATE）保留。"
	if [ "$ASSUME_YES" = 1 ]; then
		rm -rf "$ETC" "$STATE"
		log "已按 --yes 删除配置与数据。"
	else
		log "确认不再需要时手工删除: rm -rf $ETC $STATE"
	fi
}

case "$MODE" in
install) do_install ;;
upgrade) do_upgrade ;;
rollback) do_rollback ;;
issue-tokens) do_issue_tokens ;;
start)
	certs_present || die "没有证书（$TLS_DIR）"
	srv_start
	wait_ready "https://127.0.0.1:$PORT" || die "启动后未就绪"
	run_check
	;;
stop) srv_stop ;;
restart)
	srv_stop
	srv_start
	wait_ready "https://127.0.0.1:$PORT" || die "重启后未就绪"
	run_check
	;;
status) srv_status ;;
check) run_check ;;
uninstall) do_uninstall ;;
print-execstart)
	printf 'EnvironmentFile=%s\n' "$ENV_FILE"
	printf 'WorkingDirectory=%s\n' "$STATE"
	printf 'ExecStart=%s -admin-ui %s\n' "$BIN" "$UI_DIR"
	;;
esac
