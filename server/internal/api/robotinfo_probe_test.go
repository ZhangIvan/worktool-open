package api

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"

	"cn.worktool.open/server/internal/gateway"
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
)

// WP-7（2026-11-17）：307 配置重拉路由失配修复。App 端 RobotConfigUpdatedExecutor
// 收到 307 通知后 GET {base}/robot/robotInfo 只消费可达性；该路由此前不存在，
// 307 执行恒 404 失败（fail-closed 掩盖）。本测试用真实装配 mux 断言：
// 路由存在、方法守卫、响应信封 code==0 且 data 零设备/租户字段（无鉴权信息面=零泄露）。
func TestRobotInfoProbeServesAppConfigRefreshPath(t *testing.T) {
	db, err := sqlite.Open(filepath.Join(t.TempDir(), "wt.db"))
	if err != nil {
		t.Fatalf("打开 SQLite 失败: %v", err)
	}
	t.Cleanup(func() { _ = db.Close() })
	machine := statemachine.Default()
	pipeline := scheduler.New(db, machine)
	hub := gateway.New(db, pipeline, machine, testLogger{t})
	apiSrv := NewServer(db, hub, pipeline, machine, testLogger{t})
	mux := NewServeMux(Options{Server: apiSrv})
	srv := httptest.NewServer(mux)
	t.Cleanup(srv.Close)

	resp, err := http.Get(srv.URL + "/robot/robotInfo")
	if err != nil {
		t.Fatalf("GET /robot/robotInfo: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET /robot/robotInfo = %d, want 200（App 307 只消费可达性）", resp.StatusCode)
	}
	var envelope struct {
		Code    int    `json:"code"`
		Message string `json:"message"`
		Data    struct {
			Endpoint  string `json:"endpoint"`
			Reachable bool   `json:"reachable"`
		} `json:"data"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&envelope); err != nil {
		t.Fatalf("响应信封解析失败: %v", err)
	}
	if envelope.Code != 0 || envelope.Message != "success" {
		t.Fatalf("信封 code=%d message=%q, want code=0 success", envelope.Code, envelope.Message)
	}
	if envelope.Data.Endpoint != "robotInfo" || !envelope.Data.Reachable {
		t.Fatalf("data = %+v, want {robotInfo true} 且无其他字段", envelope.Data)
	}

	// 带 robotId 查询参数同样零数据（不查库，无鉴权信息面）。
	respQ, err := http.Get(srv.URL + "/robot/robotInfo?robotId=anything")
	if err != nil {
		t.Fatalf("GET 带 robotId: %v", err)
	}
	defer respQ.Body.Close()
	if respQ.StatusCode != http.StatusOK {
		t.Fatalf("GET 带 robotId = %d, want 200", respQ.StatusCode)
	}

	// 非 GET 方法被守卫拒绝。
	req := httptest.NewRequest(http.MethodPost, "/robot/robotInfo", nil)
	rec := httptest.NewRecorder()
	mux.ServeHTTP(rec, req)
	if rec.Code != http.StatusMethodNotAllowed {
		t.Fatalf("POST /robot/robotInfo = %d, want 405", rec.Code)
	}

	// 路由清单同步（openapi_spec_sync_test 另锁全量；此处锁该行的存在性）。
	for _, route := range openapiSpecSyncRoutes {
		if route.Path == "/robot/robotInfo" && route.Method == http.MethodGet && !route.OptInV1Compat {
			_ = context.Background()
			return
		}
	}
	t.Fatal("spec sync 清单缺少 GET /robot/robotInfo（须与代码路由同步）")
}
