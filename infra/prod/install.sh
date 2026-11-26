#!/usr/bin/env bash
# install.sh — WorkTool-Open 生产部署包：安装 / 升级 / 回滚 / 令牌 / 日常操作。
#
# 用法:
#   sudo bash install.sh install [--bundle DIR] [--port 443] [--domain NAME] [--external-callbacks]
#   sudo bash install.sh upgrade [--bundle DIR]     换新版本；启动或验收不过自动回滚（含数据库）
#   sudo bash install.sh rollback                   回到上一版二进制与管理台前端（并还原升级前快照）
#   sudo bash install.sh issue-tokens               签发管理令牌与审批令牌（只显示一次）
#   sudo bash install.sh start | stop | restart | status | check
#   sudo bash install.sh uninstall [--yes]
#   bash install.sh print-execstart                 打印启动命令与环境文件路径
#
# 发布包目录布局（--bundle；缺省 = 本脚本所在目录的上一级，且其中须含 kit/）:
#   worktool-open-server   wt-backup   admin-ui/   kit/（本脚本及同目录文件）   SHA256SUMS   REVISION
#
# 部署参数（端口、域名、外网回调放行、已安装修订号）在 install 时写入 /etc/worktool-open/deploy.conf，
# 之后的 upgrade / rollback / start / check 都从它读回，不必重复传参。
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
DEPLOY_CONF="$ETC/deploy.conf"
STATE="$PREFIX/var/lib/worktool-open"
UPGRADE_SNAP_DIR="$STATE/upgrade-backups"
UNIT_DIR="$PREFIX/etc/systemd/system"
LOG="$STATE/server.log"
PIDFILE="$STATE/worktool-open.pid"
TOKENS_FILE="${WT_TOKENS_FILE:-$PREFIX/root/worktool-open-tokens.txt}"

MODE=""
BUNDLE=""
PORT="${WT_PORT:-}"   # 演练/自动化可经环境变量传端口；等价于 --port
PORT_GIVEN=0
[ -n "$PORT" ] && PORT_GIVEN=1
DOMAIN=""
EXTERNAL_CB=""
EXTERNAL_GIVEN=0
NO_START="${WT_NO_START:-0}"
ASSUME_YES=0
CHECK_URL=""
CHECK_INSECURE_FALLBACK=0
ENVARGS=()
SNAP=""

log() { printf '%s\n' "$*"; }
die() { printf 'FATAL: %s\n' "$*" >&2; exit 1; }
is_prefix() { [ -n "$PREFIX" ]; }
have_systemd() { ! is_prefix && [ -d /run/systemd/system ]; }
gen_secret() { od -An -N32 -tx1 /dev/urandom | tr -d ' \n'; }

usage() { sed -n '2,22p' "$0"; }

while [ $# -gt 0 ]; do
	case "$1" in
	install | upgrade | rollback | issue-tokens | start | stop | restart | status | check | uninstall | print-execstart)
		MODE="$1"; shift ;;
	--bundle) BUNDLE="${2:-}"; shift 2 ;;
	--port) PORT="${2:-}"; PORT_GIVEN=1; shift 2 ;;
	--domain) DOMAIN="${2:-}"; shift 2 ;;
	--external-callbacks) EXTERNAL_CB=1; EXTERNAL_GIVEN=1; shift ;;
	--no-external-callbacks) EXTERNAL_CB=0; EXTERNAL_GIVEN=1; shift ;;
	--no-start) NO_START=1; shift ;;
	--check-url) CHECK_URL="${2:-}"; shift 2 ;;
	--yes | -y) ASSUME_YES=1; shift ;;
	-h | --help) usage; exit 0 ;;
	*) echo "未知参数: $1" >&2; usage >&2; exit 64 ;;
	esac
done
[ -n "$MODE" ] || { usage >&2; exit 64; }
[ -z "$PORT" ] || case "$PORT" in *[!0-9]*) die "--port 须为整数: $PORT" ;; esac

# ---- 部署参数：命令行优先，其次 install 时落盘的 deploy.conf ----
load_deploy_conf() {
	[ -f "$DEPLOY_CONF" ] || return 0
	local key value
	while IFS='=' read -r key value || [ -n "$key" ]; do
		case "$key" in
		PORT) [ "$PORT_GIVEN" = 1 ] || PORT="$value" ;;
		DOMAIN) [ -n "$DOMAIN" ] || DOMAIN="$value" ;;
		EXTERNAL_CALLBACKS) [ "$EXTERNAL_GIVEN" = 1 ] || EXTERNAL_CB="$value" ;;
		esac
	done <"$DEPLOY_CONF"
	return 0
}
load_deploy_conf
PORT="${PORT:-443}"
case "$PORT" in '' | *[!0-9]*) die "--port 须为整数: $PORT" ;; esac

save_deploy_conf() {
	mkdir -p "$ETC"
	{
		echo "# 由 install.sh 维护；upgrade/rollback/start/check 从这里读回部署参数。手工改端口/域名后请重跑 install。"
		echo "PORT=$PORT"
		echo "DOMAIN=${DOMAIN:-}"
		echo "EXTERNAL_CALLBACKS=${EXTERNAL_CB:-0}"
		if [ -f "$OPT/REVISION" ]; then echo "REVISION=$(cat "$OPT/REVISION")"; fi
	} >"$DEPLOY_CONF.tmp"
	chmod 0644 "$DEPLOY_CONF.tmp"
	mv "$DEPLOY_CONF.tmp" "$DEPLOY_CONF"
}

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

# kit 的来源：优先发布包里的 kit/；否则用本脚本所在目录——但如果那就是已安装的 $OPT/kit，
# 则拒绝（否则会先删掉自己再从空目录复制，把 kit 清空）。2026-11-26 独立审计发现。
kit_source() {
	if [ -d "$BUNDLE/kit" ] && [ -f "$BUNDLE/kit/install.sh" ]; then KIT_SRC="$BUNDLE/kit"; return 0; fi
	if [ "$(cd "$KIT_DIR" && pwd)" = "$(cd "$OPT" 2>/dev/null && pwd)/kit" ]; then
		die "正在从已安装的 kit 目录运行：请用发布包目录里的 kit/install.sh，或加 --bundle 指向含 kit/ 的发布包（否则会把已安装的 kit 清空）"
	fi
	KIT_SRC="$KIT_DIR"
}

stage_files() {
	kit_source
	mkdir -p "$PREFIX/usr/local/bin" "$OPT" "$STATE"
	install -m 0755 "$BUNDLE/worktool-open-server" "$BIN.new"
	install -m 0755 "$BUNDLE/wt-backup" "$BACKUP_BIN.new"
	rm -rf "$UI_DIR.new"
	cp -R "$BUNDLE/admin-ui" "$UI_DIR.new"
	rm -rf "$OPT/kit.new"
	mkdir -p "$OPT/kit.new"
	cp -R "$KIT_SRC"/. "$OPT/kit.new/"
	[ -f "$OPT/kit.new/check.sh" ] && [ -f "$OPT/kit.new/install.sh" ] || die "kit 来源不完整: $KIT_SRC"
	if [ -f "$BUNDLE/REVISION" ]; then cp "$BUNDLE/REVISION" "$OPT/REVISION.new"; fi
}

# 上一版二进制、前端与备份工具留作 .prev，供升级失败时回滚。
promote_files() {
	if [ -f "$BIN" ]; then cp -p "$BIN" "$BIN.prev"; fi
	mv "$BIN.new" "$BIN"
	if [ -f "$BACKUP_BIN" ]; then cp -p "$BACKUP_BIN" "$BACKUP_BIN.prev"; fi
	mv "$BACKUP_BIN.new" "$BACKUP_BIN"
	if [ -d "$UI_DIR" ]; then rm -rf "$UI_DIR.prev"; mv "$UI_DIR" "$UI_DIR.prev"; fi
	mv "$UI_DIR.new" "$UI_DIR"
	if [ -d "$OPT/kit" ]; then rm -rf "$OPT/kit.prev"; mv "$OPT/kit" "$OPT/kit.prev"; fi
	mv "$OPT/kit.new" "$OPT/kit"
	if [ -f "$OPT/REVISION.new" ]; then
		[ -f "$OPT/REVISION" ] && cp -p "$OPT/REVISION" "$OPT/REVISION.prev"
		mv "$OPT/REVISION.new" "$OPT/REVISION"
	fi
	return 0
}

rollback_files() {
	[ -f "$BIN.prev" ] || die "没有可回滚的上一版二进制（$BIN.prev 不存在）"
	mv -f "$BIN.prev" "$BIN"
	[ -f "$BACKUP_BIN.prev" ] && mv -f "$BACKUP_BIN.prev" "$BACKUP_BIN"
	if [ -d "$UI_DIR.prev" ]; then rm -rf "$UI_DIR"; mv "$UI_DIR.prev" "$UI_DIR"; fi
	if [ -d "$OPT/kit.prev" ]; then rm -rf "$OPT/kit"; mv "$OPT/kit.prev" "$OPT/kit"; fi
	[ -f "$OPT/REVISION.prev" ] && mv -f "$OPT/REVISION.prev" "$OPT/REVISION"
	return 0
}

own_state() {
	# 状态目录归服务用户：首次 systemd 启动之前（例如先签发令牌）服务用户也要能建库。
	if ! is_prefix; then chown -R "$SERVICE:$SERVICE" "$STATE"; fi
}

write_env() {
	mkdir -p "$ETC"
	if [ -f "$ENV_FILE" ]; then
		# 已有配置：端口变化写回；外网回调放行不替用户改（只提示）。
		local cur_port cur_cb
		cur_port="$(sed -n 's#^WT_LISTEN=.*:#\1#p' "$ENV_FILE" | head -1)"
		cur_cb="$(sed -n 's#^WT_ALLOW_NONLOOPBACK_CALLBACK=#\1#p' "$ENV_FILE" | head -1)"
		if [ -n "$cur_port" ] && [ "$cur_port" != "$PORT" ]; then
			sed -i "s#^WT_LISTEN=.*#WT_LISTEN=:$PORT#" "$ENV_FILE"
			log "监听端口已由 :$cur_port 改为 :$PORT（已写入 $ENV_FILE）"
		fi
		if [ "$EXTERNAL_GIVEN" = 1 ] && [ "${EXTERNAL_CB:-0}" != "${cur_cb:-0}" ]; then
			log "提示：--external-callbacks / --no-external-callbacks 与现有配置不同，未应用。"
			log "      如需修改，请手工把 $ENV_FILE 里的 WT_ALLOW_NONLOOPBACK_CALLBACK 改为 ${EXTERNAL_CB:-0} 后 restart。"
			EXTERNAL_CB="${cur_cb:-0}"
		else
			EXTERNAL_CB="${cur_cb:-${EXTERNAL_CB:-0}}"
		fi
		return 0
	fi
	sed \
		-e "s#^WT_LISTEN=.*#WT_LISTEN=:$PORT#" \
		-e "s#^WT_TLS_CERT=.*#WT_TLS_CERT=$TLS_DIR/fullchain.pem#" \
		-e "s#^WT_TLS_KEY=.*#WT_TLS_KEY=$TLS_DIR/privkey.pem#" \
		-e "s#^WT_DB=.*#WT_DB=$STATE/worktool.db#" \
		-e "s#^WT_ALLOW_NONLOOPBACK_CALLBACK=.*#WT_ALLOW_NONLOOPBACK_CALLBACK=${EXTERNAL_CB:-0}#" \
		-e "s#__GENERATED_BY_INSTALL__#$(gen_secret)#" \
		"$KIT_SRC/server.env.example" >"$ENV_FILE.tmp"
	chmod 0600 "$ENV_FILE.tmp"
	mv "$ENV_FILE.tmp" "$ENV_FILE"
	if ! is_prefix; then chown "root:$SERVICE" "$ENV_FILE"; chmod 0640 "$ENV_FILE"; fi
}

install_units() {
	have_systemd || return 0
	mkdir -p "$UNIT_DIR"
	install -m 0644 "$OPT/kit/$SERVICE.service" "$UNIT_DIR/$SERVICE.service"
	install -m 0644 "$OPT/kit/$SERVICE-backup.service" "$UNIT_DIR/$SERVICE-backup.service"
	install -m 0644 "$OPT/kit/$SERVICE-backup.timer" "$UNIT_DIR/$SERVICE-backup.timer"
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

# systemctl restart 在单元起不来（例如二进制不可执行、架构不对）时同步返回非零：
# 必须把它作为「启动失败」交给调用方走回滚，而不是让 set -e 直接终止脚本。
srv_start() {
	load_env
	if have_systemd; then systemctl restart "$SERVICE" || return 1; return 0; fi
	is_prefix || die "本机没有运行 systemd；可改用 WT_PREFIX 做演练前缀安装"
	# 没有 systemd 的 restart 语义：必须先停掉在跑的实例，否则升级后应答健康检查的仍是旧进程
	#（部署包自测首跑时正是这里让一个「起不来」的版本被判成了升级成功）。
	srv_stop
	mkdir -p "$STATE"
	# 演练模式下后台启动不会同步失败；起不来的版本由调用方的 wait_ready 判定。
	nohup setsid env -i "${ENVARGS[@]}" PATH="$PATH" "$BIN" -admin-ui "$UI_DIR" >>"$LOG" 2>&1 </dev/null &
	echo $! >"$PIDFILE"
}

srv_stop() {
	# 停不下（例如单元未加载）不视为致命：调用方要么继续回滚，要么本就想确保它停了。
	if have_systemd; then systemctl stop "$SERVICE" || true; return 0; fi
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

# 验收地址：优先 --check-url；其次已知域名；否则回退到本机并跳过证书校验。
# **本函数只返回状态、绝不 exit**：它在 `if ! run_check` 里被调用，直接退出会让回滚分支走不到
#（2026-11-26 独立审计发现：生产上不带 --domain 的 upgrade 因此必然 FATAL 且新版未经验收就留在网上）。
check_args() {
	CHECK_INSECURE_FALLBACK=0
	if [ -n "$CHECK_URL" ]; then CHECK_ARGS=(--base "$CHECK_URL"); is_prefix && CHECK_ARGS+=(--insecure); return 0; fi
	if [ -n "$DOMAIN" ]; then CHECK_ARGS=(--base "https://$DOMAIN"); return 0; fi
	CHECK_ARGS=(--base "https://127.0.0.1:$PORT" --insecure)
	CHECK_INSECURE_FALLBACK=1
	return 0
}

run_check() {
	check_args
	if [ "$CHECK_INSECURE_FALLBACK" = 1 ] && ! is_prefix; then
		log "警告：未配置域名，验收只做了本机存活检查（跳过证书校验）。"
		log "      证书链与域名解析未被验证；请重跑 install --domain YOUR_DOMAIN 以启用完整验收。"
	fi
	local extra=()
	if [ -s "$TOKENS_FILE" ]; then extra+=(--admin-token-file "$TOKENS_FILE"); fi
	if [ -s "$OPT/REVISION" ]; then extra+=(--expect-revision "$(cat "$OPT/REVISION")"); fi
	"$KIT_DIR/check.sh" "${CHECK_ARGS[@]}" ${extra[@]+"${extra[@]}"} || {
		log "check.sh 输出见上；日志: journalctl -u $SERVICE -n 50（演练: $LOG）"
		return 1
	}
}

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
  sudo bash $KIT_DIR/install.sh start

  前提: 域名的 A/AAAA 记录已指向本机，防火墙/安全组放行 80 与 ${PORT}。
EOF
}

# ---- 升级前数据库快照 / 回滚时还原 ----
# 新版本一旦跑了数据库迁移，旧二进制会以「future schema version」拒绝启动：只回滚二进制等于服务停摆。
pre_upgrade_snapshot() {
	SNAP=""
	[ -f "$STATE/worktool.db" ] || return 0
	mkdir -p "$UPGRADE_SNAP_DIR"
	chmod 0700 "$UPGRADE_SNAP_DIR"
	own_state
	# 文件名带进程号：同一秒内的第二次升级（或并行调用）不得撞名——备份工具拒绝覆盖，撞名会让升级被误中止。
	SNAP="$UPGRADE_SNAP_DIR/pre-$(date -u +%Y%m%dT%H%M%SZ)-$$.db"
	# 快照用服务用户身份做：文件归服务用户，回滚还原后服务才能写。
	if is_prefix; then
		"$BACKUP_BIN" -db "$STATE/worktool.db" -out "$SNAP" && "$BACKUP_BIN" -verify "$SNAP"
	else
		(cd "$STATE" && runuser -u "$SERVICE" -- "$BACKUP_BIN" -db "$STATE/worktool.db" -out "$SNAP") &&
			(cd "$STATE" && runuser -u "$SERVICE" -- "$BACKUP_BIN" -verify "$SNAP")
	fi || { rm -f "$SNAP"; SNAP=""; return 1; }
	# 只保留最近 5 份升级前快照。
	{ ls -1t "$UPGRADE_SNAP_DIR"/pre-*.db 2>/dev/null || true; } | tail -n +6 | while read -r old; do rm -f "$old"; done
	return 0
}

restore_snapshot() {
	local snap="${1:-$SNAP}"
	[ -n "$snap" ] && [ -f "$snap" ] || return 0
	local failed="$STATE/worktool.failed-$(date -u +%Y%m%dT%H%M%SZ).db"
	[ -f "$STATE/worktool.db" ] && mv "$STATE/worktool.db" "$failed"
	rm -f "$STATE/worktool.db-wal" "$STATE/worktool.db-shm"
	if is_prefix; then
		"$BACKUP_BIN" -restore "$snap" -to "$STATE/worktool.db"
	else
		(cd "$STATE" && runuser -u "$SERVICE" -- "$BACKUP_BIN" -restore "$snap" -to "$STATE/worktool.db")
	fi || { rm -f "$STATE/worktool.db"; [ -f "$failed" ] && mv "$failed" "$STATE/worktool.db"; die "还原升级前快照失败，已把升级后的库放回原处"; }
	log "数据库已还原到升级前快照（升级后的库保留为 $failed 供排查）"
}

# 升级失败的标准善后：停服 → 还原数据库 → 还原文件 → 起服 → 等就绪。
rollback_after_failed_upgrade() {
	local why="$1"
	log "$why —— 回滚到上一版"
	srv_stop || true
	restore_snapshot
	rollback_files
	save_deploy_conf
	if ! srv_start; then die "回滚后上一版也无法启动，需要人工介入（数据库快照在 $UPGRADE_SNAP_DIR）"; fi
	wait_ready "https://127.0.0.1:$PORT" 30 || die "回滚后仍未就绪，需要人工介入（数据库快照在 $UPGRADE_SNAP_DIR）"
	die "升级失败（$why），已回滚到上一版（服务已恢复）"
}

do_install() {
	need_root
	resolve_bundle
	ensure_user
	if ! is_prefix && [ ! -f "$ENV_FILE" ] && [ -z "$DOMAIN" ] && [ -z "$CHECK_URL" ] && [ "$NO_START" != 1 ]; then
		die "首次安装必须提供 --domain（验收要按域名校验证书）；只落文件不启动可加 --no-start"
	fi
	fresh=0
	[ -f "$ENV_FILE" ] || fresh=1
	stage_files
	write_env
	save_deploy_conf
	promote_files
	own_state
	install_units
	log "已安装: $BIN"
	log "        $UI_DIR"
	log "        $ENV_FILE"
	log "        $DEPLOY_CONF"
	if ! certs_present; then
		log ""
		log "文件与配置已就位，但还没有证书 —— 服务未启动。"
		print_acme
		exit 0
	fi
	if [ "$NO_START" = 1 ]; then log "按要求未启动（--no-start）。"; exit 0; fi
	if have_systemd; then systemctl enable "$SERVICE" "$SERVICE-backup.timer" >/dev/null 2>&1 || true; fi
	if ! srv_start; then die "启动失败，看日志: journalctl -u $SERVICE -n 50（演练: $LOG）"; fi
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
	# 先快照再动任何文件：快照做不了就不升级。
	if ! pre_upgrade_snapshot; then die "升级前数据库快照失败，未做任何改动"; fi
	stage_files
	promote_files
	own_state
	install_units
	if [ -n "$SNAP" ]; then log "升级前数据库快照: $SNAP"; fi
	if ! srv_start; then rollback_after_failed_upgrade "新版本无法启动"; fi
	if ! wait_ready "https://127.0.0.1:$PORT" 30; then rollback_after_failed_upgrade "新版本启动后 30 秒内未就绪"; fi
	if ! run_check; then rollback_after_failed_upgrade "部署后验收未通过"; fi
	save_deploy_conf
	log "升级完成并通过验收: $(sha256sum "$BIN" | cut -c1-16)…"
}

do_rollback() {
	need_root
	srv_stop || true
	# 最近一次升级前快照（若有）随二进制一起还原，避免旧二进制撞上新库结构。
	local latest=""
	latest="$(ls -1t "$UPGRADE_SNAP_DIR"/pre-*.db 2>/dev/null | head -1 || true)"
	if [ -n "$latest" ]; then restore_snapshot "$latest"; fi
	rollback_files
	save_deploy_conf
	if certs_present; then
		if ! srv_start; then die "回滚后上一版无法启动"; fi
		wait_ready "https://127.0.0.1:$PORT" 30 || die "回滚后未就绪"
		run_check || die "回滚后验收未通过"
	fi
	log "已回滚到上一版"
}

ISSUE_LOG=""
cleanup_issue_log() { [ -n "$ISSUE_LOG" ] && rm -f "$ISSUE_LOG"; return 0; }
issue_one() {
	# 令牌签发会打开数据库：数据库归服务用户所有，所以真实部署下以服务用户身份执行。
	# 标准错误留到临时日志：失败时能看到真实原因（此前被 2>/dev/null 丢掉）。
	if is_prefix; then
		(cd "$STATE" && env -i "${ENVARGS[@]}" PATH="$PATH" "$BIN" "$1" 2>>"$ISSUE_LOG")
	else
		(cd "$STATE" && runuser -u "$SERVICE" -- env -i "${ENVARGS[@]}" PATH="$PATH" "$BIN" "$1" 2>>"$ISSUE_LOG")
	fi
}

do_issue_tokens() {
	need_root
	[ -x "$BIN" ] || die "尚未安装"
	load_env
	# 服务可能从未启动过（首次装机先签发再启动）：状态目录此时必须已归服务用户。
	mkdir -p "$STATE" "$(dirname "$TOKENS_FILE")"
	own_state
	ISSUE_LOG="$(mktemp)"
	trap cleanup_issue_log EXIT
	admin="$(issue_one -issue-admin-token | awk -F= '/^ADMIN_TOKEN=/ { print; exit }' || true)"
	approver="$(issue_one -issue-approver-token | awk -F= '/^APPROVER_TOKEN=/ { print; exit }' || true)"
	if [ -z "$admin" ] || [ -z "$approver" ]; then
		echo "签发失败，服务端输出（末 5 行）:" >&2
		tail -n 5 "$ISSUE_LOG" >&2 || true
		exit 1
	fi
	umask 077
	printf '%s\n%s\n' "$admin" "$approver" >"$TOKENS_FILE"
	chmod 0600 "$TOKENS_FILE"
	log "$admin"
	log "$approver"
	log ""
	log "两个令牌只显示这一次（库内仅存哈希），同时以 0600 权限写入了 $TOKENS_FILE——"
	log "存进密码管理器后请删除该文件。"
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
	rm -rf "$OPT" "$BIN" "$BIN.prev" "$BACKUP_BIN" "$BACKUP_BIN.prev"
	log "已移除程序文件。配置（$ETC）与数据（$STATE）保留。"
	if [ "$ASSUME_YES" = 1 ]; then
		rm -rf "$ETC" "$STATE"
		rm -f "$TOKENS_FILE"
		log "已按 --yes 删除配置、数据与令牌文件（$TOKENS_FILE）。"
	else
		log "确认不再需要时手工删除: rm -rf $ETC $STATE $TOKENS_FILE"
	fi
}

case "$MODE" in
install) do_install ;;
upgrade) do_upgrade ;;
rollback) do_rollback ;;
issue-tokens) do_issue_tokens ;;
start)
	certs_present || die "没有证书（$TLS_DIR）"
	if ! srv_start; then die "启动失败，看日志: journalctl -u $SERVICE -n 50（演练: $LOG）"; fi
	wait_ready "https://127.0.0.1:$PORT" || die "启动后未就绪"
	run_check
	;;
stop) srv_stop ;;
restart)
	srv_stop
	if ! srv_start; then die "重启失败，看日志: journalctl -u $SERVICE -n 50（演练: $LOG）"; fi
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
