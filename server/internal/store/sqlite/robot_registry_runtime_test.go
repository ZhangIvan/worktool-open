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
