package api

import (
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"database/sql"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"
)

// P2 分页车道：508 多正文项的丢页诊断（missingIndexes）贯通管理台读回 API。
// 缺口只描述观察范围 [0, max(已见最大序号, 声明数-1)] 内的无记录序号；
// coverage 仍为 unverified，不证明清单完整。
func TestMulti508MissingIndexGapDiagnostics(t *testing.T) {
	s, db := newEventsServer(t)
	q, e := db.OpenRuntimeQueryRetention(context.Background(), true, "", "", false, false, true)
	if e != nil {
		t.Fatal(e)
	}
	s.EnableQueryRetention(q)
	ctx := queryPairFixture(t, db, "gap-device", "gap-robot", time.Now())
	r := newReceiver(t, "local-secret", 0)
	bindRobotCallback(t, db, "gap-robot", 11, r.srv.URL+"/callback")
	if e = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "gap-command", Target: "gap-device", CommandType: 508, Payload: `{"type":508}`, State: "running", CreatedAt: time.Now()}); e != nil {
		t.Fatal(e)
	}
	// 投递 0 与 2，缺口 1（声明 emittedItemCount=3）。
	bodies := []string{
		`{"type":501,"queryResultVersion":1,"resultItemIndex":0,"groupName":"gap-a","groupOwner":"owner","groupAnnouncement":"","nameList":["m"]}`,
		`{"type":501,"queryResultVersion":1,"resultItemIndex":2,"groupName":"gap-c","groupOwner":"owner","groupAnnouncement":"","nameList":[]}`,
	}
	for _, b := range bodies {
		n, e := s.HandleEventFrameItems(ctx, "gap-device", "gap-command", json.RawMessage("["+b+"]"))
		if e != nil || n != 1 {
			t.Fatal(n, e)
		}
	}
	page, e := q.MultiItems(ctx, "gap-device", "gap-command", 0, 50, nil, time.Now())
	if e != nil || page.Complete || len(page.Missing) != 1 || page.Missing[0] != 1 {
		t.Fatalf("gap before manifest: page=%+v err=%v", page, e)
	}
	p := scheduler.New(db, statemachine.Default())
	p.QueryRetention = q
	raw := json.RawMessage(`{"type":508,"errorCode":0,"timeCost":55,"metaJson":"{\"dispatchId\":\"gap-command\",\"query508\":{\"version\":1,\"emittedItemCount\":3,\"coverage\":\"unverified\"}}"}`)
	if e = p.HandleMulti508Result(ctx, "gap-device", "gap-command", "gap-event", "digest", raw); e != nil {
		t.Fatal(e)
	}
	page, e = q.MultiItems(ctx, "gap-device", "gap-command", 0, 50, nil, time.Now())
	if e != nil {
		t.Fatal(e)
	}
	if page.Expected == nil || *page.Expected != 3 || page.Received != 2 || page.Complete {
		t.Fatalf("manifest view: %+v", page)
	}
	if len(page.Missing) != 1 || page.Missing[0] != 1 {
		t.Fatalf("missing must be exactly [1]: %v", page.Missing)
	}
	// 管理台 query-items 端点直出 MultiQueryPage JSON：丢页诊断可读回。
	encoded, e := json.Marshal(page)
	if e != nil || !strings.Contains(string(encoded), `"missingIndexes":[1]`) {
		t.Fatalf("admin JSON must carry missingIndexes: %s %v", encoded, e)
	}
}

// OpenAPI history/results 读回一致：502/507 的 queryPagination 白名单投影；
// 伪造/缺字段/非查询类型不透传。
func TestOpenAPIHistoryResultsQueryPaginationReadback(t *testing.T) {
	f := newOpenAPIFixture(t)
	ctx := context.Background()
	target := "v1:" + f.robot
	seed := func(id string, typ int, extra string) {
		t.Helper()
		if err := f.db.InsertCommand(ctx, nil, sqlite.Command{
			CommandID: id, Target: target, CommandType: typ, Payload: `{"type":203}`,
			State: "succeeded", CreatedAt: time.Now(),
			TerminalState: sql.NullString{String: "succeeded", Valid: true}, TerminalAt: sql.NullTime{Time: time.Now(), Valid: true},
		}); err != nil {
			t.Fatal(err)
		}
		payload := map[string]any{"type": "exec_result", "commandId": id, "commandType": typ,
			"errorCode": 0, "finalState": "succeeded", "dryRun": false}
		if extra != "" {
			payload["queryPagination"] = map[string]any{"version": 1, "partial": extra != "invalid", "stopReason": "NO_SCROLL_PROGRESS", "observedPages": 2}
		}
		if err := f.db.EnqueueOutbox(ctx, nil, "exec_result", id, payload, time.Now()); err != nil {
			t.Fatal(err)
		}
	}
	seed("qp-502", 502, "valid")
	seed("qp-bad", 502, "invalid")
	seed("qp-203", 203, "valid")

	status, env := f.rest(t, http.MethodGet, "history/results", "", nil)
	if status != http.StatusOK {
		t.Fatalf("history/results: %d %v", status, env)
	}
	got := map[string]map[string]any{}
	for _, raw := range listOf(t, env) {
		item := raw.(map[string]any)
		got[item["messageId"].(string)] = item
	}
	if len(got) != 3 {
		t.Fatalf("expected 3 seeded rows: %v", got)
	}
	qp, ok := got["qp-502"]["queryPagination"].(map[string]any)
	if !ok || qp["partial"] != true || qp["stopReason"] != "NO_SCROLL_PROGRESS" || qp["observedPages"] != float64(2) || len(qp) != 4 {
		t.Fatalf("502 readback must expose the strict projection: %v", got["qp-502"])
	}
	if _, present := got["qp-bad"]["queryPagination"]; present {
		t.Fatalf("invalid stored claim must not be re-exposed: %v", got["qp-bad"])
	}
	if _, present := got["qp-203"]["queryPagination"]; present {
		t.Fatalf("non paginated type must not expose the claim: %v", got["qp-203"])
	}
}
