// Command server 启动 worktool-open-server（Go 单二进制；docs/02-ARCHITECTURE.md §4；
// 任务卡 T1.3 骨架 → T2.3 服务端核心接线：SQLite 持久化 + WS 网关（v2/v1）+
// 统一命令管线 + 回调 outbox）。
//
// 用法：
//
//	server [-listen host:port] [-tls-cert FILE] [-tls-key FILE]
//	       [-db worktool.db] [-callback-url URL] [-callback-secret S]
//	       [-enable-v1-compat]（v1 兼容 WS 面，默认不挂载，H-2）
//	       [-retention-outbox-delivered SEC] [-retention-outbox-dead SEC]
//	       [-retention-session-closed SEC] [-sweeper-interval SEC]
//	       （保留清理窗口/周期，秒；默认 7d/30d/30d/1h——保留期 config 化）
//
// 环境变量（flag 优先于环境变量，环境变量优先于默认值）：
//
//	WT_LISTEN     监听地址，默认 127.0.0.1:8080
//	WT_TLS_CERT   TLS 证书 PEM 路径（与 WT_TLS_KEY 同设即启用 TLS）
//	WT_TLS_KEY    TLS 私钥 PEM 路径
//	WT_DB         SQLite 库文件，默认 worktool.db
//	WT_CALLBACK_URL / WT_CALLBACK_SECRET / WT_ALLOW_NONLOOPBACK_CALLBACK
//	              回调分发（默认禁外网，仅 loopback 接收器）
//
// SR-09：绑定地址非 loopback 且未启用 TLS 时，启动即拒绝退出。
package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"cn.worktool.open/server/internal/admin"
	"cn.worktool.open/server/internal/api"
	"cn.worktool.open/server/internal/config"
	"cn.worktool.open/server/internal/gateway"
	"cn.worktool.open/server/internal/notify"
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
)

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	var environ []string
	if !config.ControlledQueryRetentionRequested(os.Args[1:]) {
		environ = os.Environ()
	}
	if err := run(ctx, os.Args[1:], environ, os.Stdout, os.Stderr, nil); err != nil {
		fmt.Fprintln(os.Stderr, "worktool-open-server:", err)
		os.Exit(1)
	}
}

// run 装载配置（含 SR-09 校验，失败即在监听前返回错误）、构建路由并服务。
// ready 在监听成功后、开始 Serve 前回调（传入实际监听地址，供测试与就绪通知使用）。
func run(ctx context.Context, argv []string, environ []string, stdout, stderr io.Writer, ready func(net.Addr)) error {
	if handled, err := dispatchControlledLifecycle(ctx, argv, environ, func(ctx context.Context, cfg config.ControlledAdminLifecycleConfig) error {
		return runControlledAdminLifecycle(ctx, cfg, stdout, ready)
	}); handled {
		return err
	}
	// Dispatch before legacy configuration, database migration, recovery or workers.
	if config.ControlledAdminRequested(argv) {
		cfg, err := config.LoadControlledAdmin(argv, environ)
		if err != nil {
			return err
		}
		return runControlledAdminRegistry(ctx, cfg, stdout, ready)
	}

	ctx, cancelRun := context.WithCancel(ctx)
	defer cancelRun()
	cfg, err := config.Load(argv, environ)
	if err != nil {
		return err // SR-09 违规等配置错误：启动即拒绝
	}
	logger := log.New(stderr, "", log.LstdFlags|log.Lmicroseconds)

	// 持久化 + 崩溃恢复（重启后 dispatched/acked/running 无证据 → execution_unknown）
	db, err := sqlite.Open(cfg.DBPath)
	if err != nil {
		return fmt.Errorf("open sqlite %s: %w", cfg.DBPath, err)
	}
	defer func() { _ = db.Close() }()

	// Ownership must be established before recovery, credentials, listeners or workers.
	if err := db.ConfigureRobotRegistryRuntime(ctx, cfg.EnableRobotRegistry); err != nil {
		return fmt.Errorf("boot: robot registry: %w", err)
	}

	// M-4（安全审计）：启动一次性清零历史 closed 会话残留的会话私钥列
	// （open/pending 保留——运行解密派生需要）；失败拒绝启动（与 guard 策略
	// 恢复同 fail-fast 纪律，不留假成功）。
	if n, err := db.ScrubClosedSessionKeys(ctx); err != nil {
		return fmt.Errorf("boot: 清零 closed 会话残留私钥失败: %w", err)
	} else if n > 0 {
		logger.Printf("boot: 已清零 %d 条历史 closed 会话残留私钥（M-4）", n)
	}

	// 签发令牌是一次性的管理动作，可能在服务在线时执行（infra/prod/install.sh issue-tokens）：
	// 不得触发崩溃恢复——否则在途指令会被当成「服务端重启遗留」迁入 execution_unknown，
	// 并令同风险级 L1/L2 新指令被 FR-53 冻结。恢复留给下一次正常启动。
	//（2026-11-26 独立审计发现；回归测试 TestRunIssueTokensDoesNotRunCrashRecovery。）
	issuingTokens := cfg.IssueAdminToken || cfg.IssueApproverToken
	runtimeRetention, err := db.OpenRuntimeQueryRetention(ctx, cfg.EnableQueryRetention, cfg.Query503GlobalDevice, cfg.CallbackURL, cfg.EnableQuery239, cfg.EnableQuery514, cfg.EnableQuery508)
	if err != nil {
		return fmt.Errorf("boot: D2 runtime unavailable: %w", err)
	}
	if runtimeRetention != nil {
		if err := runtimeRetention.ConfigureCapture(ctx, cfg.EnableMessageCapture, cfg.MessageCapturePolicy); err != nil {
			logger.Fatalf("message observation assembly failed: %v", err)
		}
		if !issuingTokens {
			if err := runtimeRetention.RecoverInflight(ctx, time.Now().UTC()); err != nil {
				return fmt.Errorf("boot: D2 recovery: %w", err)
			}
		}
	}
	// X11（组合模式启动审计；2026-11-13 W6 复核通过转正）：D2 runtime 与 ImmutableRobotOwnership
	// 同时激活时显式留痕组合态与运行时降级清单（降级=组合面明确不可用，非放宽）：
	// 普通 511/512/513/515 查询推送、普通被动事件 101-105、会话事件 type 5/6、
	// 管理台指令提交（无 owner scope）与 token scope/expiresInMs 定制。
	if cfg.EnableCombinedD2Registry {
		logger.Printf("boot: X11 combined mode active (D2 query retention + immutable robot registry): retained 503/505/506/507 and 239-attached-504 admission enabled via the unchanged D2 owner chain; ordinary 511/512/513/515 pushes, ordinary passive events 101-105, session events and admin-console command submission remain registry-rejected (audited degradation)")
	}
	machine := statemachine.Default()
	pipeline := scheduler.New(db, machine)
	pipeline.QueryRetention = runtimeRetention
	if !issuingTokens {
		unknowns, err := pipeline.RecoverInflight(ctx)
		if err != nil {
			return fmt.Errorf("recover inflight: %w", err)
		}
		if len(unknowns) > 0 {
			logger.Printf("boot: 崩溃恢复登记 %d 条 execution_unknown 对账任务（E06/E07/E08）", len(unknowns))
		}
	}

	hub := gateway.New(db, pipeline, machine, logger)
	srv := api.NewServer(db, hub, pipeline, machine, logger)
	// 外网回调放行必须接到每一个做地址校验的面上。2026-11-26 修：此前只接给了投递器（部署级
	// 全局回调），兼容面与管理台的「按机器人绑定回调」拿不到开关，生产上显式放行后绑外网
	// 地址仍被 403 NOT_LOOPBACK 拒绝。回归测试见 TestRunWiresAllowNonLoopbackCallback。
	srv.AllowNonLoopbackCallbacks = cfg.AllowNonLoopbackCallback

	// 管理面（admin/README：装配处接线；UI 经 -admin-ui 指向仓库 admin/ 目录）。

	var queryRetention *sqlite.QueryRetention

	adminSrv := admin.New(admin.Deps{
		DB: db, Pipeline: pipeline, Log: logger, QueryRetention: queryRetention,
		Online:                    hub.HasActiveSession, // 设备列表在线态（网关只读快照）
		UIDir:                     cfg.AdminUIDir,
		AllowNonLoopbackCallbacks: cfg.AllowNonLoopbackCallback,
	})
	if cfg.IssueAdminToken {
		raw, err := adminSrv.IssueAdminToken(ctx)
		if err != nil {
			return fmt.Errorf("issue admin token: %w", err)
		}
		fmt.Fprintf(stdout, "ADMIN_TOKEN=%s\n", raw)
		fmt.Fprintln(stdout, "(仅此一次显示；库中仅存 SHA-256 hash。浏览器打开 /admin/ 粘贴令牌登录)")
		return nil
	}
	// P0-3（审批身份车道）：决议面独立令牌——与管理令牌分持，admin 令牌在决议
	// 面 403 APPROVER_SCOPE_REQUIRED，结构性消灭「管理令牌自批」。
	if cfg.IssueApproverToken {
		raw, err := adminSrv.IssueApproverToken(ctx)
		if err != nil {
			return fmt.Errorf("issue approver token: %w", err)
		}
		fmt.Fprintf(stdout, "APPROVER_TOKEN=%s\n", raw)
		fmt.Fprintln(stdout, "(仅此一次显示；库中仅存 SHA-256 hash。管理台「L2 审批」页粘贴决议令牌使用；仅限决议，不得用于提交)")
		return nil
	}

	// 回调 outbox（默认禁外网；URL 非 loopback 且未放行 → 启动即拒绝）
	worker, err := api.NewOutboxWorker(db, api.OutboxConfig{
		CallbackURL:      cfg.CallbackURL,
		CallbackSecret:   cfg.CallbackSecret,
		AllowNonLoopback: cfg.AllowNonLoopbackCallback,
		Client:           controlledCallbackClient(cfg.ControlledQueryRetentionSynthetic),
	}, logger)
	if err != nil {
		return err
	}
	srv.Outbox = worker

	// W9 L2 告警最小面：P0 探针失败 webhook（默认空=零行为——不构造通道零请求）。
	if cfg.AlertWebhookURL != "" {
		if wh := notify.NewWebhook(cfg.AlertWebhookURL); wh != nil {
			srv.Alerts = notify.NewDedup(wh)
			logger.Printf("notify: P0 alert webhook armed（readyz 状态翻转去重）")
		} else {
			return fmt.Errorf("config: -alert-webhook-url 非法（须 http/https 且带 host）: %q", cfg.AlertWebhookURL)
		}
	}

	// 后台任务：ACK TTL 扫描（E17/E18）+ 调度泵 + 回调投递 + cron 定时调度（FR-38）
	queryRetention = runtimeRetention
	if runtimeRetention != nil {
		err = srv.EnableQueryRetention(runtimeRetention)
	} else {
		queryRetention, err = assembleControlledRetention(ctx, cfg, db, srv, hub)
	}
	if err != nil {
		return err
	}
	if queryRetention != nil {
		adminSrv = admin.New(admin.Deps{DB: db, Pipeline: pipeline, Log: logger, QueryRetention: queryRetention, Online: hub.HasActiveSession, UIDir: cfg.AdminUIDir, AllowNonLoopbackCallbacks: cfg.AllowNonLoopbackCallback})
	}

	if err := adminSrv.ApplyPersistedSettings(ctx); err != nil {
		return fmt.Errorf("boot settings: %w", err)
	}
	if cfg.ControlledQueryRetentionSynthetic {
		token, err := adminSrv.IssueAdminToken(ctx)
		if err != nil {
			return fmt.Errorf("synthetic admin readiness: %w", err)
		}
		fmt.Fprintf(stdout, "SYNTHETIC_ADMIN_TOKEN=%s\n", token)
		approver, err := adminSrv.IssueApproverToken(ctx)
		if err != nil {
			return fmt.Errorf("synthetic approver readiness: %w", err)
		}
		fmt.Fprintf(stdout, "SYNTHETIC_APPROVER_TOKEN=%s\n", approver)
		if err := seedControlledRetention(ctx, db, queryRetention); err != nil {
			return err
		}
		if err := hub.SweepSyntheticQueryRetention(ctx); err != nil {
			return fmt.Errorf("initial D2 sweep: %w", err)
		}
	}

	// W11 Q2（可靠执行面生产装配）：-enable-reliable <realm> 显式开启，boot 期
	// 单次装配（监听前、queryRetention 确定之后）。scope 必须 == 库内
	// recovery_authority.realm（不等/缺 schema ⇒ 拒启 fail-closed）；身份只消费
	// 既有配对权威（凭据围栏解析），零新登记。报告处理器 = api 既有事务感知
	// handler（与合成模式同源）。装配失败 ⇒ 拒启；成功 ⇒ 显式启动生产 worker。
	if cfg.EnableReliable != "" {
		if err := hub.EnableProductionReliable(ctx, cfg.EnableReliable, sqlite.DefaultReliableLimits(), srv.HandleEventFrameItemsTx); err != nil {
			return fmt.Errorf("boot: production reliable assembly: %w", err)
		}
	}

	lifecycleErrors := make(chan error, 1)
	bgCtx, bgStop := context.WithCancel(ctx)
	defer bgStop()
	if cfg.EnableReliable != "" {
		go runReliableWorker(bgCtx, logger, func(step context.Context) (recordErrs, fatal error) {
			_, recordErrs, fatal = hub.StepReliableBatch(step, 32)
			return recordErrs, fatal
		})
	}
	go func() {
		// B3（code review）：TTL 扫描器一次瞬时错误（如 SQLITE_BUSY）即 return
		// 退出 goroutine → E17/E18/E19 全部静默停摆到重启。改为在 Scanner 循环内
		// 容错（pipeline 侧继续），此处仅保留 ctx 取消退出。
		for ctx.Err() == nil {
			if err := pipeline.RunAckTTLScanner(bgCtx, 10*time.Second); err != nil && ctx.Err() == nil {
				logger.Printf("scheduler: TTL 扫描器异常退出（3s 后重启）: %v", err)
			} else {
				return
			}
			select {
			case <-ctx.Done():
				return
			case <-time.After(3 * time.Second):
			}
		}
	}()
	go func() { _ = hub.RunDispatchPump(bgCtx, time.Second) }()
	go func() { _ = worker.Run(bgCtx) }()
	go func() { _ = pipeline.RunCronScheduler(bgCtx, 15*time.Second) }()
	// 保留清理（服务端可观测与保留清理车道；窗口/周期经 -retention-* /
	// -sweeper-interval 旗标可配，保留期 config 化车道）：启动一轮 + 每 interval
	// 一轮——outbox delivered/dead（dead 删除前审计）、skipped（30 天，无审计）
	// 与 device_sessions closed（整行）。
	retOpts := retentionOpts{
		interval:        cfg.SweeperInterval,
		outboxDelivered: cfg.RetentionOutboxDelivered,
		outboxDead:      cfg.RetentionOutboxDead,
		sessionClosed:   cfg.RetentionSessionClosed,
	}
	go func() { _ = runRetentionSweeper(bgCtx, db, logger, retOpts) }()
	if queryRetention != nil {
		done := make(chan struct{})
		defer func() { bgStop(); <-done }()
		go func() {
			defer close(done)
			runSweep := func() error { return runQueryRetentionSweep(bgCtx, queryRetention, time.Second) }
			if cfg.ControlledQueryRetentionSynthetic {
				runSweep = func() error { return runControlledRetention(bgCtx, hub, time.Second) }
			}
			if err := runSweep(); err != nil && bgCtx.Err() == nil {
				lifecycleErrors <- err
				logger.Printf("D2 lifecycle failed; stopping listener: %v", err)
				cancelRun()
			}
		}()
	}

	// H-2（安全审计 TOP5）：v1 兼容 WS 面默认不挂载，cfg.EnableV1Compat
	// （flag -enable-v1-compat）显式开启才暴露 /webserver/wework/{robotId}。
	mux := api.NewServeMux(api.Options{Server: srv, EnableV1Compat: cfg.EnableV1Compat})
	if cfg.ControlledQueryRetentionSynthetic {
		// Acceptance listener exposes no device/pairing/public command/websocket routes.
		mux = http.NewServeMux()
	}
	adminSrv.Register(mux)
	// P0-2（2026-11-04 外部审计实锤：ApplyPersistedSettings 无启动调用点——重启后
	// 持久化 guard 策略实际失效，查询接口却显示已保存=假成功）。先恢复并验证策略，
	// 再开始接流量；恢复失败拒绝启动（fail-fast，不保留假成功）。

	handler := http.Handler(mux)
	if cfg.ControlledQueryRetentionSynthetic {
		handler = controlledAdminHandler(mux)
	}
	httpSrv := &http.Server{
		Handler:           handler,
		ReadHeaderTimeout: 10 * time.Second,
	}
	ln, err := net.Listen("tcp", cfg.Listen)
	if err != nil {
		return fmt.Errorf("listen %s: %w", cfg.Listen, err)
	}

	fmt.Fprintf(stdout, "worktool-open-server listening on %s (tls=%v, db=%s, callback=%s, v1compat=%v)\n",
		ln.Addr(), cfg.TLSEnabled(), cfg.DBPath, callbackState(cfg.CallbackURL), cfg.EnableV1Compat)

	if ready != nil {
		ready(ln.Addr())
	}
	go func() {
		<-ctx.Done()
		bgStop()
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		if err := httpSrv.Shutdown(shutdownCtx); err != nil {
			fmt.Fprintf(stderr, "shutdown: %v\n", err)
		}
	}()

	var serveErr error
	if cfg.TLSEnabled() {
		serveErr = httpSrv.ServeTLS(ln, cfg.TLSCertFile, cfg.TLSKeyFile)
	} else {
		serveErr = httpSrv.Serve(ln)
	}
	if serveErr != nil && !errors.Is(serveErr, http.ErrServerClosed) {
		return serveErr
	}
	select {
	case err := <-lifecycleErrors:
		return fmt.Errorf("controlled D2 lifecycle: %w", err)
	default:
	}
	return nil
}

func callbackState(url string) string {
	if url == "" {
		return "disabled（默认禁外网）"
	}
	return url
}

// ---- 可靠执行面生产 worker（W11 Q2；仅 -enable-reliable 装配成功后启动）----

// runReliableWorker 生产处理屏障：周期 tick 1s、批 32（与 controlled tick 同参）。
// 两类错误严格分离（W11 独立审计 F1 修复——原实现对任何非 nil 错误停机，会把
// 记录级业务冲突也误伤为停摆）：
//   - 记录级失败（step 返回 recordErrs）：已被 inbox 退避/HELD 持久吸收 ⇒ 记
//     日志继续 tick（退避衰减 ⇒ 日志频率随之衰减），绝不停机；
//   - 批级错误（step 返回 fatal，含毒丸 "reopen required"）= fail-stop：日志
//     一条 + worker 退出，恢复 = 重启进程（毒丸语义保留不绕过），普通通道不受
//     影响。不自动重放旧任务、不自动恢复未知结果；ctx 取消即退出。
//
// step 以函数注入便于直接测试（runReliableWorker 本体零 Hub 依赖）。
func runReliableWorker(ctx context.Context, logger *log.Logger, step func(context.Context) (recordErrs, fatal error)) {
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	for {
		recordErrs, fatal := step(ctx)
		if recordErrs != nil && ctx.Err() == nil {
			logger.Printf("reliable batch record failures (durably backed off in inbox; worker continues): %v", recordErrs)
		}
		if fatal != nil && ctx.Err() == nil {
			logger.Printf("reliable worker stopped after fatal batch error (fail-stop; restart process to recover): %v", fatal)
			return
		}
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
		}
	}
}

// ---- 保留清理（服务端可观测与保留清理车道，2026-11-05；ScanQueuedTTL 同形态
// 的周期扫描删除，调度=启动即一轮 + 每 interval 一轮；窗口/周期经 -retention-*
// 与 -sweeper-interval 旗标可配——保留期 config 化车道，默认值 = store 常量）----

// retentionOpts 保留清理参数（config 旗标 → store 清理窗口的接线形态）。
type retentionOpts struct {
	interval        time.Duration // 清扫循环周期（启动即先扫一轮，不待首个 tick）
	outboxDelivered time.Duration // outbox delivered 行保留窗
	outboxDead      time.Duration // outbox dead 行保留窗
	sessionClosed   time.Duration // device_sessions closed 整行保留窗
}

// runRetentionSweeper 保留清理循环：启动即扫一轮，此后每 opts.interval 一轮；
// ctx 取消后返回 ctx.Err()（main 以 goroutine 挂后台，返回值仅测试断言用）。
func runRetentionSweeper(ctx context.Context, db *sqlite.DB, logger *log.Logger, opts retentionOpts) error {
	sweepRetention(ctx, db, logger, opts)
	t := time.NewTicker(opts.interval)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-t.C:
			sweepRetention(ctx, db, logger, opts)
		}
	}
}

// sweepRetention 执行一轮保留清理（幂等家务，逐项 best-effort：失败记日志、
// 下轮重试，不阻断服务）：
//   - outbox：delivered 留 opts.outboxDelivered（默认 7 天）、dead 留
//     opts.outboxDead（默认 30 天，删除前由 store 同事务审计批量计数）、
//     skipped 留 sqlite.OutboxSkippedRetain（30 天，无审计要求）；
//   - device_sessions：closed 整行留 opts.sessionClosed（默认 30 天）。
func sweepRetention(ctx context.Context, db *sqlite.DB, logger *log.Logger, opts retentionOpts) {
	now := time.Now().UTC()
	if delivered, dead, skipped, err := db.CleanupOutboxRetention(ctx, now, opts.outboxDelivered, opts.outboxDead); err != nil {
		logger.Printf("retention: outbox 保留清理失败: %v", err)
	} else if delivered > 0 || dead > 0 || skipped > 0 {
		logger.Printf("retention: outbox 已清理 delivered=%d dead=%d skipped=%d（delivered 留 %s / dead 留 %s / skipped 留 %s）",
			delivered, dead, skipped, opts.outboxDelivered, opts.outboxDead, sqlite.OutboxSkippedRetain)
	}
	if n, err := db.CleanupClosedSessions(ctx, now, opts.sessionClosed); err != nil {
		logger.Printf("retention: device_sessions 保留清理失败: %v", err)
	} else if n > 0 {
		logger.Printf("retention: 已清理 %d 条超期 closed 会话（整行，留 %s）", n, opts.sessionClosed)
	}
}
