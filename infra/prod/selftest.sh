#!/usr/bin/env bash
# selftest.sh — 部署包自测：在一个演练前缀里把整条链真跑一遍，不碰系统的 systemd、用户与 /etc。
#
# 覆盖: 无证书时只装文件不启动 → 放入证书 → 启动并验收（TLS、健康、管理台 CSP、设备接入端点）
#       → 签发管理/审批令牌并用令牌验收 → 数据库快照与校验
#       → 用一个「起不来」的新版本做升级，必须自动回滚且服务恢复 → 正常升级 → 停止 → 卸载。
#
# 用法: selftest.sh --bundle DIR [--work DIR] [--port N]
#   --bundle  发布包目录（worktool-open-server、wt-backup、admin-ui/、kit/、SHA256SUMS）
#   --work    演练工作目录（默认: 自动创建，结束后删除）
#   --port    演练用端口（默认 18443）
#
# 不覆盖（需要真实主机）: ACME 签发、systemd 实启与加固项的实际效果、防火墙/安全组、真机端到端。
set -euo pipefail

KIT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BUNDLE=""
WORK=""
PORT=18443
while [ $# -gt 0 ]; do
	case "$1" in
	--bundle) BUNDLE="${2:-}"; shift 2 ;;
	--work) WORK="${2:-}"; shift 2 ;;
	--port) PORT="${2:-}"; shift 2 ;;
	-h | --help) sed -n '2,15p' "$0"; exit 0 ;;
	*) echo "未知参数: $1" >&2; exit 64 ;;
	esac
done
[ -n "$BUNDLE" ] || { echo "用法: selftest.sh --bundle DIR [--work DIR] [--port N]" >&2; exit 64; }
BUNDLE="$(cd "$BUNDLE" && pwd)"
for f in worktool-open-server wt-backup admin-ui kit/install.sh kit/check.sh kit/server.env.example; do
	[ -e "$BUNDLE/$f" ] || { echo "发布包缺少: $BUNDLE/$f" >&2; exit 64; }
done
if [ -z "$WORK" ]; then WORK="$(mktemp -d)"; OWN_WORK=1; else OWN_WORK=0; mkdir -p "$WORK"; fi
# 演练包用的是本目录的脚本（保证测的就是仓库里这一份），二进制与前端取自发布包。
rm -rf "$WORK/bundle" && mkdir -p "$WORK/bundle/kit"
cp "$BUNDLE/worktool-open-server" "$BUNDLE/wt-backup" "$WORK/bundle/"
cp -R "$BUNDLE/admin-ui" "$WORK/bundle/admin-ui"
cp "$KIT_DIR"/* "$WORK/bundle/kit/"
if [ -f "$BUNDLE/SHA256SUMS" ]; then
  cp "$BUNDLE/SHA256SUMS" "$WORK/bundle/"
  (cd "$WORK/bundle" && sha256sum -c SHA256SUMS)
else
  (cd "$WORK/bundle" && sha256sum worktool-open-server wt-backup >SHA256SUMS)
fi
if [ -f "$BUNDLE/REVISION" ]; then cp "$BUNDLE/REVISION" "$WORK/bundle/"; fi

export WT_PREFIX="$WORK/prefix" WT_PORT="$PORT" WT_TOKENS_FILE="$WORK/tokens.txt"
export WT_BACKUP_DIR="$WT_PREFIX/var/lib/worktool-open/backups"
KIT="$WORK/bundle/kit"
GOOD_SHA="$(sha256sum "$WORK/bundle/worktool-open-server" | cut -d' ' -f1)"
FAIL=0
step() { printf '\n== %s\n' "$1"; }
WORK_FS="$(stat -f -c %T "$WORK" 2>/dev/null || echo unknown)"
ok() { printf '  ok    %s\n' "$1"; }
bad() { printf '  FAIL  %s\n' "$1"; FAIL=1; }
running() { [ -f "$WT_PREFIX/var/lib/worktool-open/worktool-open.pid" ] && kill -0 "$(cat "$WT_PREFIX/var/lib/worktool-open/worktool-open.pid")" 2>/dev/null; }

step "1. 无证书安装：只落文件，不启动"
rc=0; bash "$KIT/install.sh" install --bundle "$WORK/bundle" >"$WORK/1.log" 2>&1 || rc=$?
[ $rc = 0 ] && ok "install 退出 0" || bad "install 退出 $rc: $(tail -3 "$WORK/1.log" | tr '\n' ' ')"
grep -q "还没有证书" "$WORK/1.log" && ok "提示下一步（签发证书）" || bad "未提示证书步骤"
if running; then bad "没有证书却启动了进程"; else ok "未启动进程"; fi
[ -x "$WT_PREFIX/usr/local/bin/worktool-open-server" ] && ok "二进制已就位" || bad "二进制缺失"
secret="$(sed -n 's/^WT_CALLBACK_SECRET=//p' "$WT_PREFIX/etc/worktool-open/server.env")"
[[ "$secret" =~ ^[0-9a-f]{64}$ ]] && ok "回调密钥已随机生成（64 位十六进制，值不回显）" || bad "回调密钥形状不对"
grep -q '^WT_ALLOW_NONLOOPBACK_CALLBACK=0$' "$WT_PREFIX/etc/worktool-open/server.env" && ok "外网回调默认不放行（默认拒绝姿态）" || bad "外网回调默认值不对"
# 校验和清单保持原样，只往 wt-backup 末尾追加一个字节 → 必须被拒，且不得改动已安装的文件。
cp "$WORK/bundle/wt-backup" "$WORK/wt-backup.orig"
echo x >>"$WORK/bundle/wt-backup"
rc=0; bash "$KIT/install.sh" install --bundle "$WORK/bundle" >"$WORK/1b.log" 2>&1 || rc=$?
cp "$WORK/wt-backup.orig" "$WORK/bundle/wt-backup"; rm -f "$WORK/wt-backup.orig"
if [ $rc = 0 ]; then bad "校验和不符的发布包竟然被接受"; else ok "校验和不符的发布包被拒绝（退出 $rc）"; fi

step "2. 放入一张一次性证书（生产用 ACME 签发；本自测不覆盖签发）"
mkdir -p "$WT_PREFIX/etc/worktool-open/tls"
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj "/CN=localhost" \
	-addext "subjectAltName=DNS:localhost,IP:127.0.0.1" \
	-keyout "$WT_PREFIX/etc/worktool-open/tls/privkey.pem" -out "$WT_PREFIX/etc/worktool-open/tls/fullchain.pem" >/dev/null 2>&1
ok "证书已生成（公网监听 :$PORT + TLS，即生产形态）"

step "3. 启动并验收"
rc=0; bash "$KIT/install.sh" start >"$WORK/3.log" 2>&1 || rc=$?
[ $rc = 0 ] && ok "start 退出 0" || bad "start 退出 $rc: $(tail -6 "$WORK/3.log" | tr '\n' ' ')"
grep -q "结果: 全部通过" "$WORK/3.log" && ok "部署后验收全部通过" || bad "验收未全过: $(grep 'FAIL' "$WORK/3.log" | tr '\n' ' ')"
grep -q "设备接入端点可达" "$WORK/3.log" && ok "设备 WebSocket 端点可达" || bad "设备端点异常"
(ss -ltn 2>/dev/null | grep -q ":$PORT ") && ok "公网地址监听 :$PORT" || bad ":$PORT 未监听"

step "4. 签发管理令牌与审批令牌，并用令牌验收"
rc=0; bash "$KIT/install.sh" issue-tokens >"$WORK/4.log" 2>&1 || rc=$?
[ $rc = 0 ] && ok "issue-tokens 退出 0" || bad "issue-tokens 退出 $rc: $(tail -4 "$WORK/4.log" | tr '\n' ' ')"
[ "$(grep -cE '^(ADMIN_TOKEN|APPROVER_TOKEN)=[0-9a-f]{64}$' "$WORK/tokens.txt" 2>/dev/null || true)" = 2 ] && ok "令牌文件两行、各 64 位十六进制（值不回显）" || bad "令牌文件形状不对"
perm="$(stat -c %a "$WORK/tokens.txt" 2>/dev/null || echo none)"
case "$WORK_FS" in
fuse*) printf '  note  令牌文件权限：未校验（%s 在 %s 上，不保留权限位；脚本内已显式 chmod 600）\n' "$WORK" "$WORK_FS" ;;
*) [ "$perm" = 600 ] && ok "令牌文件权限 600" || bad "令牌文件权限 $perm" ;;
esac
rc=0; bash "$KIT/install.sh" check >"$WORK/4b.log" 2>&1 || rc=$?
[ $rc = 0 ] && ok "带令牌的验收通过" || bad "带令牌的验收失败: $(grep 'FAIL' "$WORK/4b.log" | tr '\n' ' ')"
grep -q "错误令牌被拒" "$WORK/4b.log" && ok "错误令牌被拒" || bad "错误令牌未被拒"

step "5. 数据库快照"
rc=0; bash "$KIT/backup.sh" >"$WORK/5.log" 2>&1 || rc=$?
[ $rc = 0 ] && ok "backup 退出 0" || bad "backup 退出 $rc: $(tail -4 "$WORK/5.log" | tr '\n' ' ')"
[ "$(ls "$WT_BACKUP_DIR"/snap-*.db 2>/dev/null | wc -l)" = 1 ] && ok "生成 1 个快照" || bad "快照数量不对"

step "6. 用一个起不来的新版本升级：必须自动回滚"
rm -rf "$WORK/bad" && cp -R "$WORK/bundle" "$WORK/bad"
printf '#!/bin/sh\necho selftest-broken-build >&2\nexit 1\n' >"$WORK/bad/worktool-open-server"
chmod 0755 "$WORK/bad/worktool-open-server"
(cd "$WORK/bad" && sha256sum worktool-open-server wt-backup >SHA256SUMS)
rc=0; bash "$KIT/install.sh" upgrade --bundle "$WORK/bad" >"$WORK/6.log" 2>&1 || rc=$?
[ $rc != 0 ] && ok "升级失败以非零退出（$rc）" || bad "坏版本升级竟然成功"
grep -q "已回滚到上一版" "$WORK/6.log" && ok "报告已回滚" || bad "未见回滚报告: $(tail -4 "$WORK/6.log" | tr '\n' ' ')"
now_sha="$(sha256sum "$WT_PREFIX/usr/local/bin/worktool-open-server" | cut -d' ' -f1)"
[ "$now_sha" = "$GOOD_SHA" ] && ok "二进制已回到原版本" || bad "回滚后二进制不是原版本"
running && ok "服务仍在运行" || bad "回滚后服务未运行"
bash "$KIT/install.sh" check >"$WORK/6b.log" 2>&1 && ok "回滚后验收通过" || bad "回滚后验收失败"

step "6b. 新版本能起来、但验收不过：同样必须回滚（并把数据库还原到升级前）"
# 用一个连不上的验收地址制造「验收失败」：新版本本身是健康的，只有验收不通过。
SNAP_BEFORE="$(ls "$WT_PREFIX/var/lib/worktool-open/upgrade-backups"/pre-*.db 2>/dev/null | wc -l | tr -d ' ')"
rc=0; bash "$KIT/install.sh" upgrade --bundle "$WORK/bundle" --check-url "https://127.0.0.1:1" >"$WORK/6b.log" 2>&1 || rc=$?
if [ $rc = 0 ]; then bad "验收不过的升级竟然成功"; else ok "验收不过的升级以非零退出（$rc）"; fi
grep -q "回滚到上一版" "$WORK/6b.log" && ok "报告已回滚" || bad "未见回滚报告: $(tail -4 "$WORK/6b.log" | tr '\n' ' ')"
if running && bash "$KIT/install.sh" check >"$WORK/6b2.log" 2>&1; then ok "回滚后服务恢复并通过验收"; else bad "回滚后服务未恢复或验收失败"; fi
SNAP_AFTER="$(ls "$WT_PREFIX/var/lib/worktool-open/upgrade-backups"/pre-*.db 2>/dev/null | wc -l | tr -d ' ')"
if [ "$SNAP_AFTER" -gt "$SNAP_BEFORE" ] 2>/dev/null; then ok "升级前数据库快照已生成（$SNAP_AFTER 份）"; else bad "升级前没有生成数据库快照"; fi

step "6c. 从「已安装的 kit 目录」运行、且发布包里没有 kit/：必须拒绝，且不清空 kit"
# 危险情形：kit 只能取自「本脚本所在目录」= 已安装的 $OPT/kit；旧脚本会先 rm -rf 它再从空目录复制。
rm -rf "$WORK/nokit" && cp -R "$WORK/bundle" "$WORK/nokit" && rm -rf "$WORK/nokit/kit"
(cd "$WORK/nokit" && sha256sum worktool-open-server wt-backup >SHA256SUMS)
rc=0; bash "$WT_PREFIX/opt/worktool-open/kit/install.sh" upgrade --bundle "$WORK/nokit" >"$WORK/6c.log" 2>&1 || rc=$?
if [ $rc = 0 ]; then bad "发布包无 kit/ 时从已安装 kit 运行的升级竟然成功"; else ok "发布包无 kit/ 时从已安装 kit 运行的升级被拒绝（退出 $rc）"; fi
grep -q "正在从已安装的 kit 目录运行" "$WORK/6c.log" && ok "拒绝原因明确（提示改用发布包里的 kit）" || bad "拒绝原因不对: $(tail -3 "$WORK/6c.log" | tr '\n' ' ')"
if [ -f "$WT_PREFIX/opt/worktool-open/kit/check.sh" ] && [ -f "$WT_PREFIX/opt/worktool-open/kit/install.sh" ] && [ -f "$WT_PREFIX/opt/worktool-open/kit/backup.sh" ]; then ok "已安装的 kit 完整（未被清空）"; else bad "已安装的 kit 被清空"; fi
if running; then ok "服务未受影响"; else bad "服务被误停"; fi

step "7. 正常升级"
rc=0; bash "$KIT/install.sh" upgrade --bundle "$WORK/bundle" >"$WORK/7.log" 2>&1 || rc=$?
[ $rc = 0 ] && ok "upgrade 退出 0" || bad "upgrade 退出 $rc: $(tail -4 "$WORK/7.log" | tr '\n' ' ')"
running && ok "服务运行中" || bad "升级后服务未运行"

step "8. 停止、卸载"
rc=0; bash "$KIT/install.sh" stop >"$WORK/8-stop.log" 2>&1 || rc=$?
if running; then bad "stop 后进程仍在"; else ok "stop 后进程已退出"; fi
(ss -ltn 2>/dev/null | grep -q ":$PORT ") && bad "stop 后端口仍被占用" || ok "端口已释放"
rc=0; bash "$KIT/install.sh" uninstall >"$WORK/8.log" 2>&1 || rc=$?
[ $rc = 0 ] && [ ! -e "$WT_PREFIX/usr/local/bin/worktool-open-server" ] && ok "程序文件已移除" || bad "卸载不干净（退出 $rc）"
[ -f "$WT_PREFIX/etc/worktool-open/server.env" ] && ok "未加 --yes 时保留配置与数据" || bad "未加 --yes 却删了配置"

printf '\n'
if [ "$FAIL" = 0 ]; then echo "selftest: 全部通过（$WORK）"; else echo "selftest: 有未通过项（日志在 $WORK）"; fi
if [ "${OWN_WORK:-0}" = 1 ]; then rm -rf "$WORK"; fi
exit "$FAIL"
