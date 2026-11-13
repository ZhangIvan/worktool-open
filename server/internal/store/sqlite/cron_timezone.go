// T3.8 cron 时区/DST（docs/17-ITERATION-DESIGN.md §2，迁移 v9）：
// cron_jobs 增 timezone 列（仅命名 IANA 时区 + "UTC"，创建/更新侧校验）。
// 存储不变量：next_fire_ms/last_fire_ms 仍为绝对纪元毫秒（UTC 时刻），永不存
// 本地墙钟——DST 推进只发生在「计算下一时刻」这一步，落库后无歧义。
// 存量任务默认 'UTC'：行为零变化（现状本就全线按 UTC 计），不 reinterpret。
package sqlite

import (
	"fmt"
	"time"
)

// migrateCronTimezone v9（T3.8）：cron_jobs.timezone 列（既有库 ALTER 探测
// 补齐，新库 base schema 已含；缺列半迁移重启收敛，同 v7/v8 先例）+ 登记。
// 登记序严格相邻（v8 之后即 v9）。
func (db *DB) migrateCronTimezone() error {
	var version int
	if err := db.sql.QueryRow(`SELECT COALESCE(MAX(version),0) FROM schema_migrations`).Scan(&version); err != nil {
		return fmt.Errorf("sqlite: 读迁移版本失败: %w", err)
	}
	if version < 9 {
		var hasCol int
		if err := db.sql.QueryRow(`SELECT COUNT(*) FROM pragma_table_info('cron_jobs') WHERE name='timezone'`).Scan(&hasCol); err != nil {
			return fmt.Errorf("sqlite: 探测 cron_jobs.timezone 失败: %w", err)
		}
		if hasCol == 0 {
			if _, err := db.sql.Exec(`ALTER TABLE cron_jobs ADD COLUMN timezone TEXT NOT NULL DEFAULT 'UTC'`); err != nil {
				return fmt.Errorf("sqlite: 迁移 v9（cron_jobs.timezone）失败: %w", err)
			}
		}
		if _, err := db.sql.Exec(`INSERT INTO schema_migrations(version, applied_at) VALUES (9, ?)`, time.Now().UnixMilli()); err != nil {
			return fmt.Errorf("sqlite: 登记迁移 v9 失败: %w", err)
		}
	}
	return nil
}
