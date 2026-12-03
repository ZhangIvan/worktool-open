package sqlite

import (
	"context"
	"strings"
	"testing"
)

func TestRobotRegistryRuntimeCompatibility(t *testing.T) {
	cases := []struct{ name, seed, want string }{
		{"pending_callback", `INSERT INTO outbox(kind,payload,status,created_at,updated_at) VALUES('query_result','{}','pending',1,1)`, "unresolved legacy callbacks"},
		{"legacy_binding", `INSERT INTO devices(device_id,robot_id,paired_at,updated_at) VALUES('legacy-device','legacy-robot',1,1)`, "legacy device bindings"},
		{"incompatible_schema", `CREATE TABLE robot_registry_candidate (robot_id TEXT)`, ""},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			db, err := OpenMem()
			if err != nil {
				t.Fatal(err)
			}
			defer db.Close()
			ctx := context.Background()
			if _, err = db.Exec(ctx, c.seed); err != nil {
				t.Fatal(err)
			}
			err = db.ConfigureRobotRegistryRuntime(ctx, true)
			if err == nil || c.want != "" && !strings.Contains(err.Error(), c.want) {
				t.Fatalf("err=%v", err)
			}
			rows, err := db.QueryDump(ctx, `SELECT count(*) FROM sqlite_schema WHERE name='immutable_robot_runtime'`)
			if err != nil || rows[0][0] != "0" {
				t.Fatalf("activation marker committed on failure: %v %v", rows, err)
			}
		})
	}
}

func TestRobotRegistryRuntimeKeepsTerminalHistoryUnclaimed(t *testing.T) {
	db, err := OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	ctx := context.Background()
	_, err = db.Exec(ctx, `INSERT INTO commands(command_id,target,command_type,payload,state,terminal_state,terminal_at,created_at) VALUES('legacy','old-device',502,'{}','succeeded','succeeded',2,1)`)
	if err != nil {
		t.Fatal(err)
	}
	if err = db.ConfigureRobotRegistryRuntime(ctx, true); err != nil {
		t.Fatal(err)
	}
	if err = db.ConfigureRobotRegistryRuntime(ctx, true); err != nil {
		t.Fatalf("enabled restart: %v", err)
	}
	if _, known, err := db.CommandRobotOwnerCandidate(ctx, "legacy"); err != nil || known {
		t.Fatalf("legacy owner invented: %v %v", known, err)
	}
	if err = db.ConfigureRobotRegistryRuntime(ctx, false); err == nil {
		t.Fatal("silent downgrade allowed")
	}
}

// 2026-12-03 真机：设备上传 device_log（无回调接收器时永远 pending）后，开启注册表的服务端重启必须仍能激活；
// 只有机器人路由的 kind 缺归属才阻断。
func TestRobotRegistryRuntimeIgnoresOwnershipForeignOutboxKinds(t *testing.T) {
	db, err := OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	ctx := context.Background()
	if _, err = db.Exec(ctx, `INSERT INTO outbox(kind,payload,status,created_at,updated_at) VALUES('device_log','{}','pending',1,1)`); err != nil {
		t.Fatal(err)
	}
	if err := db.ConfigureRobotRegistryRuntime(ctx, true); err != nil {
		t.Fatalf("pending device_log must not block activation: %v", err)
	}
	rows, err := db.QueryDump(ctx, `SELECT count(*) FROM sqlite_schema WHERE name='immutable_robot_runtime'`)
	if err != nil || rows[0][0] != "1" {
		t.Fatalf("activation marker missing: %v %v", rows, err)
	}
	// 对照：机器人路由的 pending query_result 没有归属 → 仍然阻断
	db2, err := OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	defer db2.Close()
	if _, err = db2.Exec(ctx, `INSERT INTO outbox(kind,payload,status,created_at,updated_at) VALUES('query_result','{}','pending',1,1)`); err != nil {
		t.Fatal(err)
	}
	if err := db2.ConfigureRobotRegistryRuntime(ctx, true); err == nil || !strings.Contains(err.Error(), "unresolved legacy callbacks") {
		t.Fatalf("pending query_result without owner must block: %v", err)
	}
}
