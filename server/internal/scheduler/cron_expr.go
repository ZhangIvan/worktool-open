// cron 表达式解析与下次触发计算（FR-38 定时任务；任务卡 T3.2）。
//
// 5 字段标准形态（min hour dom mon dow），支持 `*`、`*/n`、`a-b`、`a-b/n`、
// 逗号列表；dow 允许 0~7（0 与 7 均为周日）。dom/dow 同时受限时按 Vixie cron
// 语义取并集（任一命中即命中）。不引入第三方依赖（go.mod 依赖钉死纪律）。
//
// 时区：以传入时间的本地时区计算（服务端统一 UTC，见 Service.Now 的 .UTC() 约定）。
package scheduler

import (
	"fmt"
	"strconv"
	"strings"
	"time"
)

// CronExpr 为已解析的 cron 表达式（位图：第 i 位 = 值 i 命中）。
type CronExpr struct {
	minute uint64 // 0~59
	hour   uint64 // 0~23
	dom    uint64 // 1~31（0 位未用）
	month  uint64 // 1~12（0 位未用）
	dow    uint64 // 0~6（7 归一为 0）
	// domRestricted / dowRestricted：Vixie 语义——两字段均为 `*` 时按交集（恒真），
	// 任一受限则 dom/dow 取并集。
	domRestricted bool
	dowRestricted bool
	raw           string
}

// ParseCron 解析 5 字段 cron 表达式。
func ParseCron(expr string) (*CronExpr, error) {
	fields := strings.Fields(expr)
	if len(fields) != 5 {
		return nil, fmt.Errorf("scheduler/cron: 表达式须为 5 字段（min hour dom mon dow），实际 %d 字段: %q", len(fields), expr)
	}
	c := &CronExpr{raw: expr}
	var err error
	if c.minute, err = parseCronField(fields[0], 0, 59, nil); err != nil {
		return nil, err
	}
	if c.hour, err = parseCronField(fields[1], 0, 23, nil); err != nil {
		return nil, err
	}
	if c.dom, err = parseCronField(fields[2], 1, 31, nil); err != nil {
		return nil, err
	}
	if c.month, err = parseCronField(fields[3], 1, 12, map[string]int{}); err != nil {
		return nil, err
	}
	if c.dow, err = parseCronField(fields[4], 0, 7, map[string]int{"sun": 0, "mon": 1, "tue": 2, "wed": 3, "thu": 4, "fri": 5, "sat": 6}); err != nil {
		return nil, err
	}
	// dow=7 归一为 0（周日）
	if c.dow&(1<<7) != 0 {
		c.dow |= 1
		c.dow &^= 1 << 7
	}
	c.domRestricted = fields[2] != "*" && fields[2] != "*/1"
	c.dowRestricted = fields[4] != "*" && fields[4] != "*/1"
	return c, nil
}

// parseCronField 解析单字段为位图；names 为可选名称映射（如 dow 的 sun~sat）。
func parseCronField(field string, min, max int, names map[string]int) (uint64, error) {
	var bits uint64
	for _, part := range strings.Split(field, ",") {
		if part == "" {
			return 0, fmt.Errorf("scheduler/cron: 字段 %q 含空片段", field)
		}
		step := 1
		rangePart := part
		if s, after, ok := strings.Cut(part, "/"); ok {
			rangePart = s
			v, err := strconv.Atoi(after)
			if err != nil || v < 1 {
				return 0, fmt.Errorf("scheduler/cron: 步长非法: %q", part)
			}
			step = v
		}
		lo, hi := min, max
		switch {
		case rangePart == "*":
			// 全域
		default:
			if l, h, ok := strings.Cut(rangePart, "-"); ok {
				lv, err := cronValue(l, names)
				if err != nil {
					return 0, fmt.Errorf("scheduler/cron: 范围下界非法: %q", rangePart)
				}
				hv, err := cronValue(h, names)
				if err != nil {
					return 0, fmt.Errorf("scheduler/cron: 范围上界非法: %q", rangePart)
				}
				lo, hi = lv, hv
			} else {
				v, err := cronValue(rangePart, names)
				if err != nil {
					return 0, fmt.Errorf("scheduler/cron: 值非法: %q", rangePart)
				}
				lo, hi = v, v
			}
		}
		if lo < min || hi > max || lo > hi {
			return 0, fmt.Errorf("scheduler/cron: 值越界（%d~%d）: %q", min, max, part)
		}
		for v := lo; v <= hi; v += step {
			bits |= 1 << uint(v)
		}
	}
	if bits == 0 {
		return 0, fmt.Errorf("scheduler/cron: 字段 %q 未命中任何值", field)
	}
	return bits, nil
}

func cronValue(s string, names map[string]int) (int, error) {
	if names != nil {
		if v, ok := names[strings.ToLower(s)]; ok {
			return v, nil
		}
	}
	v, err := strconv.Atoi(s)
	if err != nil {
		return 0, err
	}
	return v, nil
}

func (c *CronExpr) hits(bitset uint64, v int) bool { return bitset&(1<<uint(v)) != 0 }

// dayMatches 判定某日是否命中（Vixie dom/dow 并集语义）。
func (c *CronExpr) dayMatches(t time.Time) bool {
	if !c.domRestricted && !c.dowRestricted {
		return true
	}
	if c.domRestricted && c.dowRestricted {
		return c.hits(c.dom, t.Day()) || c.hits(c.dow, int(t.Weekday()))
	}
	if c.domRestricted {
		return c.hits(c.dom, t.Day())
	}
	return c.hits(c.dow, int(t.Weekday()))
}

// Next 返回 after 之后（严格大于）的下一次触发时刻；8 个日历年内无可触发时刻返回 ok=false。
// DST 语义（T3.8，docs/17 §2.4）：非 UTC 时区自动按两规则归一——不存在时刻
// 顺延至缺口终点（跳变后第一存在整分）、重复时刻取首次出现；UTC（全部既有
// 调用方）无跳变，逐字节等价于原实现（零行为变化）。
func (c *CronExpr) Next(after time.Time) (time.Time, bool) {
	next, _, ok := c.NextWithDST(after)
	return next, ok
}

// NextWithDST 为 Next 的带注解形态（T3.8）：note 为空 = 无 DST 调整；
// "skipped: …" = 计划墙钟不存在（春跳缺口）已顺延至缺口终点；
// "ambiguous: …" = 计划墙钟重复出现（秋跳）已取首次出现。note 即审计
// detail 文案（cron_dst_skipped / cron_dst_ambiguous 落库直接使用）。
func (c *CronExpr) NextWithDST(after time.Time) (time.Time, string, bool) {
	t := after
	for {
		cand, hour, minute, ok := c.nextCandidate(t)
		if !ok {
			return time.Time{}, "", false
		}
		resolved, note := resolveDSTWall(cand, hour, minute)
		if resolved.After(after) {
			return resolved, note, true
		}
		// DST 归一可能把候选拉回到 after 之前/相等（如 after 恰为缺口终点）：
		// 从归一时刻继续搜索下一候选（严格推进，收敛）。
		t = resolved
	}
}

// nextCandidate 逐日搜索原始候选（time.Date 构造——Go 对不存在墙钟的归一
// 行为不做依赖，由 resolveDSTWall 显式检测修正）。返回候选 + 命中的墙钟
// 时/分（供 DST 归一比对）。
func (c *CronExpr) nextCandidate(after time.Time) (time.Time, int, int, bool) {
	// 从下一分钟整分开始逐分搜索的上界优化版：先逐日，再在日内找 hour/minute。
	t := after.Truncate(time.Minute).Add(time.Minute)
	// 当前语法中 dom/dow 受限时取并集，最稀疏的合法日期是 2 月 29 日。
	// Gregorian 非闰世纪（如 2100）会使相邻闰日间隔 8 年；不能以 365 天
	// 代替日历年。按日期包含上界日，避免该日的扫描时分晚于边界而漏掉它。
	// 至多检查约 2923 个日期，不扩大为逐分钟扫描。
	firstDay := time.Date(t.Year(), t.Month(), t.Day(), 0, 0, 0, 0, t.Location())
	lastDay := firstDay.AddDate(8, 0, 0)
	for d := firstDay; !d.After(lastDay); d = d.AddDate(0, 0, 1) {
		if !c.hits(c.month, int(d.Month())) || !c.dayMatches(d) {
			continue
		}
		for h := 0; h < 24; h++ {
			if !c.hits(c.hour, h) {
				continue
			}
			for m := 0; m < 60; m++ {
				if !c.hits(c.minute, m) {
					continue
				}
				cand := time.Date(d.Year(), d.Month(), d.Day(), h, m, 0, 0, d.Location())
				if cand.After(after) && !cand.Before(t.Truncate(time.Minute)) {
					return cand, h, m, true
				}
			}
		}
	}
	return time.Time{}, 0, 0, false
}

// resolveDSTWall 对 time.Date 产出的候选做显式 DST 归一（docs/17 §2.4 两规则，
// 不依赖 Go 对不存在/重复墙钟的未定义归一行为）：
//   - 候选墙钟 == 请求墙钟：存在。再查 1 小时前同墙钟（秋跳重复窗口恰为 1h）
//     ——命中则候选为第二次出现，取首次（较早偏移）；否则候选即首次/唯一。
//   - 候选墙钟 ≠ 请求墙钟：落入春跳缺口。自请求墙钟逐分钟前扫至第一个存在
//     的整分（= 缺口终点，如 02:00→03:00 跳变中 02:30 → 03:00；与 Vixie cron
//     「缺口内任务在跳变后立即执行」口径一致）。
//
// UTC 与无 DST 固定偏移区走快速路径（wall 恒等请求，1h 前墙钟必不同）——
// 既有全部 UTC 调用方逐字节等价。
func resolveDSTWall(cand time.Time, hour, minute int) (time.Time, string) {
	loc := cand.Location()
	wall := cand.In(loc)
	if loc != time.UTC {
		if wall.Hour() == hour && wall.Minute() == minute {
			// 重复检测（秋跳窗口恰 1h）：任一方向同墙钟即重复。Go 对重复墙钟
			// 取哪次不做依赖——两向都查：早侧命中 → Go 取了第二次，改取首次；
			// 晚侧命中 → Go 已取首次；都不命中 → 唯一出现。
			ambiguous := func(t time.Time) bool {
				w := t.In(loc)
				return w.Hour() == hour && w.Minute() == minute
			}
			note := fmt.Sprintf("ambiguous: local %s occurs twice (%s); first occurrence taken",
				wall.Format("2006-01-02T15:04"), loc.String())
			if earlier := cand.Add(-time.Hour); ambiguous(earlier) {
				return earlier, note
			}
			if later := cand.Add(time.Hour); ambiguous(later) {
				return cand, note
			}
			return cand, ""
		}
		// 不存在时刻：自请求墙钟逐分钟前扫至第一个存在整分（缺口终点）。
		req := time.Date(wall.Year(), wall.Month(), wall.Day(), hour, minute, 0, 0, time.UTC)
		for i := 1; i <= 180; i++ { // 缺口通常 1h；3h 上界防御异常 zone 数据
			want := req.Add(time.Duration(i) * time.Minute)
			try := time.Date(want.Year(), want.Month(), want.Day(), want.Hour(), want.Minute(), 0, 0, loc)
			tw := try.In(loc)
			if tw.Hour() == want.Hour() && tw.Minute() == want.Minute() {
				return try, fmt.Sprintf("skipped: local %02d:%02d nonexistent in %s (gap); deferred to first existing minute %s",
					hour, minute, loc.String(), tw.Format("2006-01-02T15:04"))
			}
		}
		// zone 数据异常不可归一：保留 Go 归一值（不 panic、不跳过触发）。
		return cand, ""
	}
	return cand, ""
}

// String 返回原始表达式。
func (c *CronExpr) String() string { return c.raw }
