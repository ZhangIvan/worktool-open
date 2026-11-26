#!/usr/bin/env bash
# backup.sh — 在线生成数据库快照并立即校验（由 worktool-open-backup.timer 每日触发，也可手工运行）。
#
# 用的是服务端自带的 wt-backup：源库可以保持运行（已提交的 WAL 帧折入快照），生成后做
# 哈希/完整性/schema 校验；保留最近 14 天。恢复流程见 docs/ops/BACKUP-RESTORE.md。
#
# 用法: backup.sh [--keep-days N]
# 环境: WT_PREFIX   非空 = 演练前缀（沙箱自测用），路径全部落在前缀下
set -euo pipefail

PREFIX="${WT_PREFIX:-}"
DB="${WT_DB:-$PREFIX/var/lib/worktool-open/worktool.db}"
OUT_DIR="${WT_BACKUP_DIR:-$PREFIX/var/lib/worktool-open/backups}"
BACKUP_BIN="${WT_BACKUP_BIN:-$PREFIX/usr/local/bin/wt-backup}"
KEEP_DAYS=14

while [ $# -gt 0 ]; do
	case "$1" in
	--keep-days) KEEP_DAYS="$2"; shift 2 ;;
	-h | --help) sed -n '2,10p' "$0"; exit 0 ;;
	*) echo "未知参数: $1" >&2; exit 64 ;;
	esac
done

[ -x "$BACKUP_BIN" ] || { echo "FATAL: 找不到 wt-backup: $BACKUP_BIN" >&2; exit 2; }
[ -f "$DB" ] || { echo "FATAL: 数据库不存在: $DB" >&2; exit 2; }
case "$KEEP_DAYS" in '' | *[!0-9]*) echo "FATAL: --keep-days 须为整数: $KEEP_DAYS" >&2; exit 64 ;; esac
mkdir -p "$OUT_DIR"

snap="$OUT_DIR/snap-$(date -u +%Y%m%dT%H%M%SZ).db"
"$BACKUP_BIN" -db "$DB" -out "$snap"
"$BACKUP_BIN" -verify "$snap"
# 只清理本脚本命名的快照，不碰目录里的其它文件。
find "$OUT_DIR" -maxdepth 1 -type f -name 'snap-*.db' -mtime "+$KEEP_DAYS" -delete
echo "backup: $snap"
