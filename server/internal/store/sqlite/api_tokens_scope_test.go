// T3.9 token scope 迁移与双读锁测（docs/17 §3.6 M1）：旧行回填三类断言 +
// 双读两判定路径一致。
package sqlite

import (
	"context"
	"path/filepath"
	"testing"
	"time"
)

// TestAPITokenScopeBackfill v10 前旧形状库（无 scope 列）迁移后回填：
// robot_id=admin → scope=admin；approver → approver；其余 → robot。
func TestAPITokenScopeBackfill(t *testing.T) {
	dsn := filepath.Join(t.TempDir(), "wt-scope.db")
	ctx := context.Background()
	db, err := Open(dsn)
	if err != nil {
		t.Fatal(err)
	}
	// 构造 v9 旧形状：撤 v10 登记 + 撤三列，注入三类旧行（旧列集）。
	for _, stmt := range []string{
		`DELETE FROM schema_migrations WHERE version IN (10,11)`,
		`DROP TABLE IF EXISTS config_state`,
		`ALTER TABLE api_tokens DROP COLUMN scope`,
		`ALTER TABLE api_tokens DROP COLUMN expires_ms`,
		`ALTER TABLE api_tokens DROP COLUMN rotated_from`,
		`INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms) VALUES ('h-admin','admin','default','active',1)`,
		`INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms) VALUES ('h-approver','approver','default','active',1)`,
		`INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms) VALUES ('h-bot','bot-1','default','active',1)`,
		`INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms) VALUES ('h-revoked','admin','default','revoked',1)`,
	} {
		if _, err := db.Exec(ctx, stmt); err != nil {
			t.Fatalf("构造旧形状失败 %q: %v", stmt, err)
		}
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	db2, err := Open(dsn)
	if err != nil {
		t.Fatalf("旧形状库迁移 v10 失败: %v", err)
	}
	defer db2.Close()
	rows, err := db2.QueryDump(ctx, `SELECT token_hash, COALESCE(scope,'') FROM api_tokens ORDER BY token_hash`)
	if err != nil {
		t.Fatal(err)
	}
	got := map[string]string{}
	for _, r := range rows {
		got[r[0]] = r[1]
	}
	if got["h-admin"] != TokenScopeAdmin || got["h-revoked"] != TokenScopeAdmin {
		t.Fatalf("admin 保留名行须回填 admin scope: %v", got)
	}
	if got["h-approver"] != TokenScopeApprover {
		t.Fatalf("approver 保留名行须回填 approver scope: %v", got)
	}
	if got["h-bot"] != TokenScopeRobot {
		t.Fatalf("业务行须为 robot scope: %v", got)
	}
	// 登记严格相邻：v1..v11（v11=config 三态随后续迁移登记）。
	reg, err := db2.QueryDump(ctx, `SELECT version FROM schema_migrations ORDER BY version`)
	if err != nil || len(reg) != 11 {
		t.Fatalf("迁移登记须为 v1..v11: %v %v", reg, err)
	}
}

// TestScopeDualReadParity 双读期两判定路径一致：scope 列非默认优先，列为默认
// （'robot'/空——含半迁移窗口）回落 robot_id 保留值编码；两路径对同一行结论
// 恒一致。
func TestScopeDualReadParity(t *testing.T) {
	db, err := OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = db.Close() }()
	ctx := context.Background()
	now := time.Now().UTC()
	cases := []struct {
		name    string
		robotID string
		scope   string // 落库 scope 列（模拟列状态）
		want    string
	}{
		{"列显式 admin", ReservedAdminScopeRobotID, TokenScopeAdmin, TokenScopeAdmin},
		{"列显式 approver", ReservedApproverScopeRobotID, TokenScopeApprover, TokenScopeApprover},
		{"列默认+保留名 admin（回落）", ReservedAdminScopeRobotID, TokenScopeRobot, TokenScopeAdmin},
		{"列空+保留名 approver（半迁移回落）", ReservedApproverScopeRobotID, "", TokenScopeApprover},
		{"列显式 readonly", "bot-9", TokenScopeReadonly, TokenScopeReadonly},
		{"列默认+业务行", "bot-9", TokenScopeRobot, TokenScopeRobot},
		{"列空+业务行", "bot-9", "", TokenScopeRobot},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			hash := "hh-" + tc.name
			if err := db.InsertAPITokenScoped(ctx, hash, tc.robotID, "default", tc.scope, 0, now); err != nil {
				t.Fatal(err)
			}
			// 模拟列状态：默认/空由 SQL 直改（InsertAPITokenScoped 恒显式写）。
			if tc.scope != TokenScopeAdmin && tc.scope != TokenScopeApprover && tc.scope != TokenScopeReadonly {
				if _, err := db.Exec(ctx, `UPDATE api_tokens SET scope=? WHERE token_hash=?`, tc.scope, hash); err != nil {
					t.Fatal(err)
				}
			}
			tok, ok, err := db.GetAPIToken(ctx, hash)
			if err != nil || !ok {
				t.Fatalf("GetAPIToken: %v %v", ok, err)
			}
			// 路径一（列优先）与路径二（robot_id 编码）由 EffectiveScope 统一；
			// 此处分别取两路径的原始输入做一致性核对。
			columnPath := tok.Scope
			if columnPath == "" || columnPath == TokenScopeRobot {
				columnPath = "" // 列无有效信息 → 回落路径裁决
			}
			legacyPath := TokenScopeRobot
			switch tc.robotID {
			case ReservedAdminScopeRobotID:
				legacyPath = TokenScopeAdmin
			case ReservedApproverScopeRobotID:
				legacyPath = TokenScopeApprover
			}
			if columnPath != "" && columnPath != legacyPath && tc.want != columnPath {
				t.Fatalf("列优先与保留值编码不一致且未按列收编: col=%q legacy=%q", columnPath, legacyPath)
			}
			if got := tok.EffectiveScope(); got != tc.want {
				t.Fatalf("EffectiveScope=%q want %q（col=%q robot=%q）", got, tc.want, tok.Scope, tok.RobotID)
			}
			if tok.Expired(now) {
				t.Fatal("无过期行不应判过期")
			}
		})
	}
	// 过期判定（M2 门的行为单元）：expires_ms 过去 → true；未来 → false。
	past := now.Add(-time.Hour).UnixMilli()
	future := now.Add(time.Hour).UnixMilli()
	if err := db.InsertAPITokenScoped(ctx, "hh-expired", "bot-x", "default", TokenScopeRobot, past, now); err != nil {
		t.Fatal(err)
	}
	if err := db.InsertAPITokenScoped(ctx, "hh-live", "bot-x", "default", TokenScopeRobot, future, now); err != nil {
		t.Fatal(err)
	}
	expTok, _, _ := db.GetAPIToken(ctx, "hh-expired")
	liveTok, _, _ := db.GetAPIToken(ctx, "hh-live")
	if !expTok.Expired(now) || liveTok.Expired(now) {
		t.Fatalf("过期判定: expired=%v live=%v", expTok.Expired(now), liveTok.Expired(now))
	}
}
