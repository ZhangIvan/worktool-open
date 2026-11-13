// x11-seed 是 X11 兼容矩阵（V2 合同 §十二.X11）隔离启动验收的离线合成数据
// 种子工具：不监听、不联网、不读环境、不产凭据输出——仅按 -mode 在**全新库**上
// 预置一条合法合成身份链（设备配对 + 机器人登记/绑定 + 兼容面令牌 + 回调绑定），
// 供随后的真实 server 二进制隔离启动做消费端行为取证。
//
// 与 cmd/registry-init 同纪律：只走 store 公共原语
// （RegisterDevicePair / RegisterRobotCandidate / ChangeRobotBindingCandidate /
// InsertAPIToken），不做 SQL 旁路写身份；m2/m3 先显式装配 candidate schema，
// 配对不携带 robot 绑定（candidate fence 语义），绑定只经 ChangeRobotBindingCandidate。
package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

func sha256Hex(s string) string {
	h := sha256.Sum256([]byte(s))
	return hex.EncodeToString(h[:])
}

func run(ctx context.Context, args []string, out io.Writer) error {
	f := flag.NewFlagSet("x11-seed", flag.ContinueOnError)
	f.SetOutput(io.Discard)
	dbPath := f.String("db", "", "fresh SQLite path")
	mode := f.String("mode", "", "m0|m1|m2|m3 (deployment mode to seed)")
	if err := f.Parse(args); err != nil {
		return errors.New("invalid arguments")
	}
	if f.NArg() != 0 || *dbPath == "" || *mode == "" {
		return errors.New("require -db and -mode; no positional arguments")
	}
	db, err := sqlite.Open(*dbPath)
	if err != nil {
		return fmt.Errorf("open sqlite: %w", err)
	}
	defer db.Close()
	if err := seed(ctx, db, *mode); err != nil {
		return err
	}
	fmt.Fprintf(out, "seeded mode=%s\n", *mode)
	return nil
}

func seed(ctx context.Context, db *sqlite.DB, mode string) error {
	now := time.Now().UTC()
	const deviceID = "x11-device"
	const robotID = "x11-robot"
	const openapiRawToken = "x11-openapi-raw-token"

	pair := func(withRobot bool) error {
		d := sqlite.Device{
			DeviceID: deviceID, Status: "active",
			Ed25519PublicKey: "x11-synthetic-ed25519", DeviceX25519Public: "x11-synthetic-x25519",
			TokenHash: "x11-synthetic-devhash", TokenVersion: 1, PairedAt: now,
		}
		if withRobot {
			d.RobotID = robotID
		}
		return db.RegisterDevicePair(ctx, d, sqlite.Session{SessionID: "x11-synthetic-session", DeviceID: deviceID, CreatedAt: now})
	}
	bindCallbacks := func() error {
		if _, err := db.Exec(ctx, `CREATE TABLE IF NOT EXISTS openapi_callbacks (
  id INTEGER PRIMARY KEY AUTOINCREMENT, robot_id TEXT NOT NULL, type INTEGER NOT NULL,
  callback_url TEXT NOT NULL, created_ms INTEGER NOT NULL, updated_ms INTEGER NOT NULL,
  UNIQUE(robot_id, type))`); err != nil {
			return err
		}
		// type 0 = 239 群活码回执；type 1 = 514 日志回执；type 11 = 508 多正文/消息回调。
		// URL 指向保留环回端口 9（discard），隔离取证不产生真实外联。
		for _, typ := range []int{0, 1, 11} {
			if _, err := db.Exec(ctx, `INSERT INTO openapi_callbacks(robot_id,type,callback_url,created_ms,updated_ms) VALUES(?,?,?,?,?)
ON CONFLICT(robot_id,type) DO UPDATE SET callback_url=excluded.callback_url,updated_ms=excluded.updated_ms`,
				robotID, typ, "http://127.0.0.1:9/x11-synthetic-callback", now.UnixMilli(), now.UnixMilli()); err != nil {
				return err
			}
		}
		return nil
	}
	insertOpenAPIToken := func() error {
		return db.InsertAPIToken(ctx, sha256Hex(openapiRawToken), robotID, "default", now)
	}

	switch mode {
	case "m0", "m1":
		// 非 registry：配对可直接携带 robot 绑定（guard 仅在 candidate 装配下生效）。
		if err := pair(true); err != nil {
			return err
		}
		if err := bindCallbacks(); err != nil {
			return err
		}
		return insertOpenAPIToken()
	case "m2", "m3":
		// registry：显式装配 candidate schema → 登记机器人 → 无绑定配对 → 显式绑定。
		if err := db.EnableImmutableRobotOwnershipCandidate(ctx); err != nil {
			return err
		}
		const adminHash = "x11-synthetic-admin-hash"
		if err := db.InsertAPIToken(ctx, adminHash, sqlite.ReservedAdminScopeRobotID, "default", now); err != nil {
			return err
		}
		if err := db.RegisterRobotCandidate(ctx, adminHash, robotID, now); err != nil {
			return err
		}
		if err := pair(false); err != nil {
			return err
		}
		if _, err := db.ChangeRobotBindingCandidate(ctx, adminHash, robotID, deviceID, false, now); err != nil {
			return err
		}
		if err := bindCallbacks(); err != nil {
			return err
		}
		return insertOpenAPIToken()
	default:
		return errors.New("unknown mode; choose m0|m1|m2|m3")
	}
}

func main() {
	if err := run(context.Background(), os.Args[1:], os.Stdout); err != nil {
		fmt.Fprintln(os.Stderr, "x11-seed:", err)
		os.Exit(1)
	}
}
