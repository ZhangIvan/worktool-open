// T3.9 兼容面 token 门锁测：authenticate 过期 401（统一口径）+ 非 robot
// scope 拒入业务面（同一枚令牌不得双面行走）。
package api

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

func TestCompatFaceScopeAndExpiryGates(t *testing.T) {
	f := newOpenAPIFixture(t)
	ctx := context.Background()

	// 基线：robot scope 令牌可通过鉴权（现状）。
	st, body := f.post(t, `{"type":303,"list":[]}`, map[string]string{"Authorization": "Bearer " + f.token})
	if st == http.StatusUnauthorized {
		t.Fatalf("robot 令牌被误拒: %d %v", st, body)
	}

	// 过期令牌：401 INVALID_TOKEN + message 注明已过期 + api_token_expired 审计。
	expiredRaw := "compat-expired-raw-0000000000000000000000"
	expiredMs := (*f.now).Add(-time.Minute).UnixMilli()
	if err := f.db.InsertAPITokenScoped(ctx, sha256Hex(expiredRaw), "robot-expired-1", "tenant-a",
		sqlite.TokenScopeRobot, expiredMs, f.now.UTC()); err != nil {
		t.Fatal(err)
	}
	st, body = f.post(t, `{"type":303,"list":[]}`, map[string]string{"Authorization": "Bearer " + expiredRaw})
	if st != http.StatusUnauthorized || fmt.Sprint(body["code"]) != "501012" {
		t.Fatalf("过期令牌须 401（501012 robotKey 语义）: %d %v", st, body)
	}
	if msg, _ := body["message"].(string); msg == "" || !strings.Contains(msg, "已过期") {
		t.Fatalf("message 须注明已过期: %q", msg)
	}
	rows, err := f.db.QueryDump(ctx, `SELECT count(*) FROM audit_log WHERE kind='api_token_expired'`)
	if err != nil || rows[0][0] != "1" {
		t.Fatalf("api_token_expired 审计: %v %v", rows, err)
	}

	// readonly scope 令牌（经管理面签出口）不得走业务面（防双面行走）——
	// 以其自身 robot 寻址（寻址一致后由 scope 门拒绝，口径独立于 ROBOT_MISMATCH）。
	postAs := func(robot, raw string) (int, map[string]any) {
		req, err := http.NewRequest(http.MethodPost, f.srv.URL+"/openapi/v1/robots/"+robot+"/commands",
			strings.NewReader(`{"type":303,"list":[]}`))
		if err != nil {
			t.Fatal(err)
		}
		req.Header.Set("Authorization", "Bearer "+raw)
		req.Header.Set("Content-Type", "application/json")
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		var out map[string]any
		_ = json.NewDecoder(resp.Body).Decode(&out)
		return resp.StatusCode, out
	}
	roRaw := "compat-readonly-raw-0000000000000000000"
	if err := f.db.InsertAPITokenScoped(ctx, sha256Hex(roRaw), "robot-ro-1", "tenant-a",
		sqlite.TokenScopeReadonly, 0, f.now.UTC()); err != nil {
		t.Fatal(err)
	}
	st, body = postAs("robot-ro-1", roRaw)
	if st != http.StatusUnauthorized {
		t.Fatalf("readonly 令牌须 401（兼容面仅 robot scope）: %d %v", st, body)
	}

	// admin scope 令牌即便 robot_id 寻址匹配也拒（scope 列硬门，双保险于
	// 保留名路径硬拒之外——列收编后列口径独立生效）。
	adminRaw := "compat-admin-raw-00000000000000000000000"
	if err := f.db.InsertAPITokenScoped(ctx, sha256Hex(adminRaw), "robot-admin-1", "tenant-a",
		sqlite.TokenScopeAdmin, 0, f.now.UTC()); err != nil {
		t.Fatal(err)
	}
	st, _ = postAs("robot-admin-1", adminRaw)
	if st != http.StatusUnauthorized {
		t.Fatalf("admin scope 令牌不得走兼容面: %d", st)
	}
}
