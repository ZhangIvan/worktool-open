// Package config 负责服务端启动配置的装载与校验（任务卡 T1.3）。
//
// 配置来源与优先级：内置默认值 < 环境变量（WT_*）< 命令行 flag。
//
// SR-09 断言（docs/01 需求 / docs/02-ARCHITECTURE.md §4 cmd/server 行 / docs/06 §3 ⑦）：
// 绑定地址非 loopback 且未启用 TLS 时，启动即拒绝（Validate 返回错误），
// 禁止明文监听对外地址；loopback 明文仅作为本地原型例外。
package config

import (
	"flag"
	"fmt"
	"io"
	"net"
	"strconv"
	"strings"
	"time"
)

// DefaultListen 为默认监听地址：仅 loopback（SR-09 默认形态）。
const DefaultListen = "127.0.0.1:8080"

// 环境变量名（空值视为未设置）。
const (
	EnvListen  = "WT_LISTEN"
	EnvTLSCert = "WT_TLS_CERT"
	EnvTLSKey  = "WT_TLS_KEY"

	// T2.3 新增（持久化与回调分发）。
	EnvDBPath             = "WT_DB"                         // SQLite 库文件（默认 worktool.db）
	EnvCallbackURL        = "WT_CALLBACK_URL"               // 回调接收器（默认空=禁用；仅 loopback）
	EnvCallbackSecret     = "WT_CALLBACK_SECRET"            // 回调 HMAC 密钥
	EnvAllowNonLoopbackCb = "WT_ALLOW_NONLOOPBACK_CALLBACK" // 显式放行非 loopback 回调（默认 false）

	// H-2（安全审计 TOP5）：v1 兼容 WS 面开关（默认 false = 不挂载）。
	EnvEnableV1Compat      = "WT_ENABLE_V1_COMPAT"
	EnvEnableRobotRegistry = "WT_ENABLE_ROBOT_REGISTRY"

	// X11（2026-11-13；W6 复核通过转正）：D2 × ImmutableRobotOwnership 组合模式显式
	// 声明旗标。不设置时两开关互斥 guard 原样生效；设置后允许组合启动，组合面
	// 的不兼容消费端在运行时逐项降级（带审计），不放宽任何归属校验。
	EnvEnableCombinedD2Registry = "WT_ENABLE_COMBINED_D2_REGISTRY"

	// W9 L2（告警最小面）：P0 探针失败 webhook（默认空=零行为——不构造通道、
	// 不发任何请求；生产语义与 -callback-url 默认禁用同型）。
	EnvAlertWebhookURL = "WT_ALERT_WEBHOOK_URL"
)

// Config 为服务端启动配置。
type Config struct {
	EnableQueryRetention bool
	EnableQuery239       bool
	EnableQuery514       bool
	EnableQuery508       bool
	EnableMessageCapture bool
	MessageCapturePolicy string
	Query503GlobalDevice string

	// ControlledQueryRetentionSynthetic is ephemeral acceptance only, never production.
	ControlledQueryRetentionSynthetic bool

	// EnableReliable（W11 Q2 可靠执行面）：生产可靠面显式装配开关。空 = 默认
	// 关闭（零装配零行为：不打开 reliable 库、不创建身份、不发 reliable_ready，
	// 普通通道逐字不变）。非空时值必须等于库内 recovery_authority.realm
	//（64 位小写 hex；启动装配时对库精确复验，标签不能冒充已认证 realm），
	// 且必须同时 -enable-query-retention。与 -enable-robot-registry 组合沿用
	// 既有 X11 规则，不新增例外。
	EnableReliable string

	// Listen 为 host:port 形式的监听地址。
	Listen string
	// TLSCertFile / TLSKeyFile 同时非空时视为启用 TLS。
	TLSCertFile string
	TLSKeyFile  string
	// DBPath 为 SQLite 库文件路径（嵌入式迁移，T2.3）。
	DBPath string
	// CallbackURL 为结果回调接收器（空 = 禁投递；默认仅允许 loopback）。
	CallbackURL string

	// AlertWebhookURL P0 告警 webhook（W9 L2；空 = 零行为）。
	AlertWebhookURL string
	// CallbackSecret 为回调 HMAC-SHA256 密钥。
	CallbackSecret string
	// AllowNonLoopbackCallback 显式放行非 loopback 回调接收器（默认 false，禁外网）。
	AllowNonLoopbackCallback bool
	// AdminUIDir 管理台单页 UI 目录（空 = 不伺服 /admin UI，仅 API）。
	AdminUIDir string
	// IssueAdminToken 启动即签发一枚管理面令牌并打印后退出（一次性运维入口；
	// 仅存 hash，W-M5 RBAC 车道接管完整生命周期前的最小装配路径）。
	IssueAdminToken bool
	// IssueApproverToken 启动即签发一枚审批决议令牌（approver scope）并打印后
	// 退出（P0-3 审批身份车道：决议面独立身份，与管理令牌分持——admin 令牌在
	// 决议面 403 结构性消灭自批）。
	IssueApproverToken bool
	// EnableV1Compat 挂载 v1 兼容 WS 面 /webserver/wework/{robotId}（H-2，安全
	// 审计 TOP5：robotId 即身份的弱鉴权是上游已知事实，该面**默认不挂载**，
	// 仅迁移期部署经 flag -enable-v1-compat / env WT_ENABLE_V1_COMPAT 显式开启）。
	EnableV1Compat bool
	// EnableRobotRegistry explicitly enables stable identities and immutable routing.
	EnableRobotRegistry bool
	// EnableCombinedD2Registry（X11）显式声明 D2 query retention 与
	// ImmutableRobotOwnership 的组合部署：仅放行启动组合，不删除未声明组合的
	// 互斥 guard；组合面不兼容消费端在运行时逐项降级并留审计。
	EnableCombinedD2Registry bool

	// ---- 保留期 config 化（2026-11-05，秒数旗标；默认值 = 既有硬编码窗口）----

	// RetentionOutboxDelivered outbox delivered 行保留窗（默认 7 天）。
	RetentionOutboxDelivered time.Duration
	// RetentionOutboxDead outbox dead 行保留窗（默认 30 天）。
	RetentionOutboxDead time.Duration
	// RetentionSessionClosed closed 设备会话整行保留窗（默认 30 天）。
	RetentionSessionClosed time.Duration
	// SweeperInterval 保留清理循环周期（启动即先扫一轮，不待首个 tick；默认 1h）。
	SweeperInterval time.Duration
}

// Default 返回默认配置：loopback + 明文（本地原型例外，见 SR-09）。保留期
// 窗口默认值 = store 常量同值（outbox delivered 7 天 / dead 30 天 / closed
// 会话 30 天 / 清扫周期 1h）。
func Default() Config {
	return Config{
		Listen:                   DefaultListen,
		DBPath:                   "worktool.db",
		RetentionOutboxDelivered: 7 * 24 * time.Hour,
		RetentionOutboxDead:      30 * 24 * time.Hour,
		RetentionSessionClosed:   30 * 24 * time.Hour,
		SweeperInterval:          time.Hour,
	}
}

// TLSEnabled 报告是否启用 TLS（证书与私钥须同时提供）。
func (c Config) TLSEnabled() bool {
	return c.TLSCertFile != "" && c.TLSKeyFile != ""
}

// ControlledQueryRetentionRequested can be checked before os.Environ is called.
// Any explicit true request selects isolation, even when later arguments conflict;
// Load rejects those ambiguities rather than falling back to a real environment.
func ControlledQueryRetentionRequested(argv []string) bool {
	for _, arg := range argv {
		if !strings.HasPrefix(arg, "-") {
			continue
		}
		name, value, assigned := strings.Cut(strings.TrimLeft(arg, "-"), "=")
		if name == "controlled-query-retention-synthetic" {
			if !assigned {
				return true
			}
			enabled, err := strconv.ParseBool(value)
			if err == nil && enabled {
				return true
			}
		}
	}
	return false
}

// Load 依次应用默认值、环境变量 environ（"KEY=VALUE" 形式）与命令行参数 argv，
// 最后执行 Validate（含 SR-09 断言），不合法即返回错误，由调用方启动即退出。
func Load(argv []string, environ []string) (Config, error) {
	cfg := Default()
	isolated := ControlledQueryRetentionRequested(argv)
	if isolated {
		environ = nil
	}

	for _, kv := range environ {
		k, v, ok := strings.Cut(kv, "=")
		if !ok || v == "" {
			continue
		}
		switch k {
		case EnvListen:
			cfg.Listen = v
		case EnvTLSCert:
			cfg.TLSCertFile = v
		case EnvTLSKey:
			cfg.TLSKeyFile = v
		case EnvDBPath:
			cfg.DBPath = v
		case EnvCallbackURL:
			cfg.CallbackURL = v
		case EnvAlertWebhookURL:
			cfg.AlertWebhookURL = v
		case EnvCallbackSecret:
			cfg.CallbackSecret = v
		case EnvAllowNonLoopbackCb:
			cfg.AllowNonLoopbackCallback = v == "1" || strings.EqualFold(v, "true") || strings.EqualFold(v, "yes")
		case EnvEnableRobotRegistry:
			value, err := strconv.ParseBool(v)
			if err != nil {
				return Config{}, fmt.Errorf("config: invalid WT_ENABLE_ROBOT_REGISTRY boolean")
			}
			cfg.EnableRobotRegistry = value
		case EnvEnableV1Compat:
			cfg.EnableV1Compat = v == "1" || strings.EqualFold(v, "true") || strings.EqualFold(v, "yes")
		case EnvEnableCombinedD2Registry:
			value, err := strconv.ParseBool(v)
			if err != nil {
				return Config{}, fmt.Errorf("config: invalid WT_ENABLE_COMBINED_D2_REGISTRY boolean")
			}
			cfg.EnableCombinedD2Registry = value
		}
	}
	fs := flag.NewFlagSet("server", flag.ContinueOnError)
	fs.SetOutput(io.Discard)
	fs.BoolVar(&cfg.EnableQuery514, "enable-query-514", false, "enable controlled signed514 log receipts")
	fs.BoolVar(&cfg.EnableMessageCapture, "enable-message-observations", false, "enable explicitly scoped incoming text snapshots")
	fs.StringVar(&cfg.MessageCapturePolicy, "message-observation-policy", "", "explicit incoming-text-snapshot-24h-v1 consent policy")
	fs.BoolVar(&cfg.EnableQuery508, "enable-query-508", false, "enable versioned multi-item508 results")
	fs.BoolVar(&cfg.EnableQuery239, "enable-query-239", false, "opt in new 239 attached QR retention and schema extension")
	fs.BoolVar(&cfg.EnableQueryRetention, "enable-query-retention", false, "enable persistent D2 query retention in ordinary runtime")
	fs.StringVar(&cfg.Query503GlobalDevice, "query-503-global-device", "", "explicit Lab device allowed to deliver new 503 results to the configured trusted global callback")
	fs.BoolVar(&cfg.ControlledQueryRetentionSynthetic, "controlled-query-retention-synthetic", false, "isolated ephemeral D2 acceptance only; requires -db=:memory: and numeric loopback")
	fs.StringVar(&cfg.Listen, "listen", cfg.Listen, "host:port 监听地址（默认 "+DefaultListen+"）")
	fs.StringVar(&cfg.TLSCertFile, "tls-cert", cfg.TLSCertFile, "TLS 证书 PEM 路径；与 -tls-key 同时设置即启用 TLS")
	fs.StringVar(&cfg.TLSKeyFile, "tls-key", cfg.TLSKeyFile, "TLS 私钥 PEM 路径；与 -tls-cert 同时设置即启用 TLS")
	fs.StringVar(&cfg.DBPath, "db", cfg.DBPath, "SQLite 库文件路径（默认 worktool.db，嵌入式迁移）")
	fs.StringVar(&cfg.CallbackURL, "callback-url", cfg.CallbackURL, "结果回调接收器 URL（默认空=禁投递；仅允许 loopback，禁外网）")
	fs.StringVar(&cfg.AlertWebhookURL, "alert-webhook-url", cfg.AlertWebhookURL, "P0 告警 webhook URL（W9 L2 最小面；默认空=零行为——不构造通道不发请求）")
	fs.StringVar(&cfg.CallbackSecret, "callback-secret", cfg.CallbackSecret, "回调 HMAC-SHA256 签名密钥")
	fs.BoolVar(&cfg.AllowNonLoopbackCallback, "allow-nonloopback-callback", cfg.AllowNonLoopbackCallback, "显式放行非 loopback 回调接收器（默认 false；外网回调部署侧须 TLS）")
	fs.StringVar(&cfg.AdminUIDir, "admin-ui", cfg.AdminUIDir, "管理台单页 UI 目录（默认空=仅 API；指向仓库 admin/ 即伺服 /admin/）")
	fs.BoolVar(&cfg.IssueAdminToken, "issue-admin-token", false, "签发一枚管理面令牌（打印原始值后退出；仅存 SHA-256 hash）")
	fs.BoolVar(&cfg.IssueApproverToken, "issue-approver-token", false, "签发一枚审批决议令牌（approver scope，打印原始值后退出；仅存 SHA-256 hash）")
	fs.BoolVar(&cfg.EnableV1Compat, "enable-v1-compat", cfg.EnableV1Compat, "挂载 v1 兼容 WS 面 /webserver/wework/{robotId}（默认 false；弱鉴权面仅迁移期显式开启，H-2）")
	fs.BoolVar(&cfg.EnableRobotRegistry, "enable-robot-registry", cfg.EnableRobotRegistry, "enable stable Admin robot registry and immutable ownership; persistent opt-in, no historical backfill")
	fs.BoolVar(&cfg.EnableCombinedD2Registry, "enable-combined-d2-registry", cfg.EnableCombinedD2Registry, "(X11): explicitly declare D2 query retention combined with immutable robot registry; incompatible consumers degrade per-feature at runtime with audits; without this flag the combination is still rejected")
	fs.StringVar(&cfg.EnableReliable, "enable-reliable", cfg.EnableReliable, "(W11 Q2) enable production reliable ingest plane; value must equal the database recovery authority realm (64 lowercase hex) and requires -enable-query-retention; empty (default) assembles nothing")
	// 保留期 config 化（2026-11-05）：单位 = 秒；默认值 = 既有硬编码窗口。
	var (
		retentionOutboxDeliveredSec = int64(cfg.RetentionOutboxDelivered / time.Second)
		retentionOutboxDeadSec      = int64(cfg.RetentionOutboxDead / time.Second)
		retentionSessionClosedSec   = int64(cfg.RetentionSessionClosed / time.Second)
		sweeperIntervalSec          = int64(cfg.SweeperInterval / time.Second)
	)
	fs.Int64Var(&retentionOutboxDeliveredSec, "retention-outbox-delivered", retentionOutboxDeliveredSec, "outbox delivered 行保留秒数（默认 604800=7 天）")
	fs.Int64Var(&retentionOutboxDeadSec, "retention-outbox-dead", retentionOutboxDeadSec, "outbox dead 行保留秒数（默认 2592000=30 天）")
	fs.Int64Var(&retentionSessionClosedSec, "retention-session-closed", retentionSessionClosedSec, "closed 设备会话整行保留秒数（默认 2592000=30 天）")
	fs.Int64Var(&sweeperIntervalSec, "sweeper-interval", sweeperIntervalSec, "保留清理循环周期秒数（启动即先扫一轮；默认 3600=1 小时）")
	if err := fs.Parse(argv); err != nil {
		return Config{}, fmt.Errorf("config: 解析命令行参数失败: %w", err)
	}
	if isolated && (!cfg.ControlledQueryRetentionSynthetic || fs.NArg() != 0) {
		return Config{}, fmt.Errorf("config: ambiguous isolated synthetic arguments")
	}
	cfg.RetentionOutboxDelivered = time.Duration(retentionOutboxDeliveredSec) * time.Second
	cfg.RetentionOutboxDead = time.Duration(retentionOutboxDeadSec) * time.Second
	cfg.RetentionSessionClosed = time.Duration(retentionSessionClosedSec) * time.Second
	cfg.SweeperInterval = time.Duration(sweeperIntervalSec) * time.Second
	// 保留期窗口非正数 = 误配（零窗口每轮全删/零周期忙转）→ 启动即拒绝
	//（校验在旗标换算处而非 Validate：直构 Config 的零值 Durations 不判）。
	for name, sec := range map[string]int64{
		"-retention-outbox-delivered": retentionOutboxDeliveredSec,
		"-retention-outbox-dead":      retentionOutboxDeadSec,
		"-retention-session-closed":   retentionSessionClosedSec,
		"-sweeper-interval":           sweeperIntervalSec,
	} {
		if sec <= 0 {
			return Config{}, fmt.Errorf("config: %s 须为正整数秒（收到 %d）", name, sec)
		}
	}
	if cfg.DBPath == "" {
		cfg.DBPath = "worktool.db" // 空 env/flag 回落默认
	}
	if err := cfg.Validate(); err != nil {
		return Config{}, err
	}
	return cfg, nil
}

// Validate 校验配置，包含 SR-09 断言：非 loopback 绑定且未启用 TLS → 拒绝。
// DBPath 为空在 Load 阶段兜底为默认值（Default 非空，env/flag 空值回落），
// 故此处不重复判空。
func (c Config) Validate() error {
	if c.EnableMessageCapture && (!c.EnableQueryRetention || c.CallbackSecret == "" || c.MessageCapturePolicy != "incoming-text-snapshot-24h-v1") {
		return fmt.Errorf("message observations require D2 and explicit incoming-text-snapshot-24h-v1 policy")
	}
	if (c.EnableQuery239 || c.EnableQuery514 || c.EnableQuery508) && !c.EnableQueryRetention {
		return fmt.Errorf("query239/query508/query514 requires query retention")
	}
	if c.Query503GlobalDevice != "" && (!c.EnableQueryRetention || c.Query503GlobalDevice != "lab-5e2abbae427894be" || c.CallbackURL == "") {
		return fmt.Errorf("config: 503 global callback requires query retention, the authorized Lab device and an explicit callback URL")
	}
	// X11：D2 × ImmutableRobotOwnership 互斥 guard 保留——未显式
	// 声明组合旗标时组合依旧启动即拒（不得静默放宽）；显式声明仅放行启动，
	// 组合面的不兼容消费端按运行时降级清单执行（见 events.go 拆分与启动审计）。
	if c.EnableQueryRetention && c.EnableRobotRegistry && !c.EnableCombinedD2Registry {
		return fmt.Errorf("config: ordinary D2 retention cannot yet be combined with immutable robot registry")
	}
	if c.EnableCombinedD2Registry && !(c.EnableQueryRetention && c.EnableRobotRegistry) {
		return fmt.Errorf("config: -enable-combined-d2-registry requires both -enable-query-retention and -enable-robot-registry")
	}
	// W11 Q2（可靠执行面生产装配）：-enable-reliable 非空 = 显式开启。约束：
	// (a) 必须同时 -enable-query-retention——retained 503/505/506/507 报文是
	//     真实消费者的一部分，无 retention 这些类型必然被拒，宁可启动拒启也
	//     不运行期半残；
	// (b) 值必须为 64 位小写 hex（realm 形状）；启动装配时还需与库内
	//     recovery_authority.realm 精确相等（EnableProductionReliable 复验，
	//     标签不能冒充已认证 realm）；
	// (c) 与 -enable-robot-registry 组合沿用既有 X11 互斥/显式声明规则——
	//     reliable ⇒ query-retention，既有 guard 传递生效，不新增例外。
	//     默认空 = 零装配零行为。
	if c.EnableReliable != "" {
		if !c.EnableQueryRetention {
			return fmt.Errorf("config: -enable-reliable requires -enable-query-retention")
		}
		if !IsRealmHex64(c.EnableReliable) {
			return fmt.Errorf("config: -enable-reliable must be a 64-character lowercase hex realm")
		}
	}
	if c.EnableQueryRetention && (c.ControlledQueryRetentionSynthetic || c.EnableV1Compat) {
		return fmt.Errorf("config: ordinary query retention cannot use synthetic or v1 compatibility mode")
	}

	if c.EnableRobotRegistry && c.EnableV1Compat {
		return fmt.Errorf("config: robot registry requires authenticated v2; v1 compatibility must remain disabled")
	}
	if c.ControlledQueryRetentionSynthetic {
		host, _, err := net.SplitHostPort(c.Listen)
		ip := net.ParseIP(host)
		if err != nil || ip == nil || !ip.IsLoopback() || c.DBPath != ":memory:" || c.CallbackURL != "" || c.AllowNonLoopbackCallback || c.EnableV1Compat || c.EnableRobotRegistry || c.IssueAdminToken || c.IssueApproverToken || c.CallbackSecret != "" || c.TLSCertFile != "" || c.TLSKeyFile != "" {
			return fmt.Errorf("controlled D2 requires numeric loopback, :memory: DB, no external callback, v1 or token-issuance operation")
		}
		if c.AdminUIDir == "" {
			return fmt.Errorf("controlled D2 requires explicit admin-ui directory")
		}
	}
	certEmpty, keyEmpty := c.TLSCertFile == "", c.TLSKeyFile == ""
	if certEmpty != keyEmpty {
		return fmt.Errorf("config: -tls-cert 与 -tls-key 必须同时设置")
	}
	if c.CallbackURL != "" && c.CallbackSecret == "" {
		return fmt.Errorf("config: 配置 callback-url 须同时配置 callback-secret（HMAC 签名密钥）")
	}
	host, _, err := net.SplitHostPort(c.Listen)
	if err != nil {
		return fmt.Errorf("config: 监听地址 %q 缺少端口或格式非法: %w", c.Listen, err)
	}
	if !c.TLSEnabled() && !IsLoopbackHost(host) {
		return fmt.Errorf(
			"config: SR-09 违规：监听 %q 非 loopback 且未启用 TLS，明文对外绑定启动即拒绝；请改绑 127.0.0.1/localhost/::1 或同时提供 -tls-cert 与 -tls-key",
			c.Listen,
		)
	}
	return nil
}

// IsLoopbackHost 判定 host 是否 loopback：文本 "localhost"、IPv4 127.0.0.0/8、IPv6 ::1。
// 空 host（如 ":8080"，实际绑定所有接口）与任何其他 IP/主机名均视为非 loopback。
func IsLoopbackHost(host string) bool {
	h := strings.ToLower(strings.TrimSpace(host))
	if h == "" {
		return false
	}
	if h == "localhost" {
		return true
	}
	if ip := net.ParseIP(h); ip != nil {
		return ip.IsLoopback()
	}
	return false
}

// IsRealmHex64 判定 s 是否为 64 位小写十六进制（recovery_authority.realm 的
// 形状，crypto/rand 32 字节 hex）。大写/非 hex/长度不符均拒绝——与库内
// newRecoveryIdentifier 的产出形态精确对齐，不放宽。
func IsRealmHex64(s string) bool {
	if len(s) != 64 {
		return false
	}
	for _, c := range s {
		if !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) {
			return false
		}
	}
	return true
}
