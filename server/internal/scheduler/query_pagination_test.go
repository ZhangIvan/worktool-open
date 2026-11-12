package scheduler

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"strings"
	"testing"
	"time"
)

// P2 分页车道：502/507 成功回执的 queryPagination v1 白名单投影进 exec_result
// outbox 载荷（持久化承载 partial/stopReason/位置语义）；停止读取≠完整名单。
func TestQueryPaginationProjectedIntoOutbox(t *testing.T) {
	for _, typ := range []int{502, 507} {
		t.Run(map[int]string{502: "502", 507: "507"}[typ], func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			if err := f.db.InsertCommand(ctx, nil, sqlite.Command{
				CommandID: "qpag", Target: testTarget, CommandType: typ,
				Payload: `{"type":502}`, State: "running", CreatedAt: time.Now(),
			}); err != nil {
				t.Fatal(err)
			}
			meta := `{"dispatchId":"qpag","queryPagination":{"version":1,"partial":true,"stopReason":"REPEATED_PAGE","observedPages":3}}`
			r := &wire.ExecResult{Type: typ, ErrorCode: 0, MetaJSON: meta, TimeCost: 12}
			if typ == 502 {
				r.RawMsg = `[{"type":502,"nameList":["synthetic-a"]}]`
			}
			state, err := f.svc.HandleResult(ctx, "qpag", r)
			if err != nil || state != "succeeded" {
				t.Fatal(state, err)
			}
			rows, err := f.db.QueryDump(ctx, `SELECT payload FROM outbox WHERE kind='exec_result' AND command_id='qpag'`)
			if err != nil || len(rows) != 1 {
				t.Fatal(rows, err)
			}
			var payload map[string]any
			if err := json.Unmarshal([]byte(rows[0][0]), &payload); err != nil {
				t.Fatal(err)
			}
			qp, ok := payload["queryPagination"].(map[string]any)
			if !ok {
				t.Fatalf("outbox payload missing queryPagination: %v", payload)
			}
			if qp["version"] != float64(1) || qp["partial"] != true || qp["stopReason"] != "REPEATED_PAGE" || qp["observedPages"] != float64(3) || len(qp) != 4 {
				t.Fatalf("queryPagination projection: %v", qp)
			}
			if typ == 502 && !strings.Contains(payload["rawMsg"].(string), "nameList") {
				t.Fatalf("rawMsg passthrough must stay intact: %v", payload)
			}
		})
	}
}

// 旧端（无 queryPagination）与失败回执不投影、不改语义；非法声明仅审计。
func TestQueryPaginationAbsentInvalidAndFailurePaths(t *testing.T) {
	legacy := func(t *testing.T) map[string]any {
		f := newFixture(t)
		ctx := context.Background()
		if err := f.db.InsertCommand(ctx, nil, sqlite.Command{
			CommandID: "qlegacy", Target: testTarget, CommandType: 502,
			Payload: `{}`, State: "running", CreatedAt: time.Now(),
		}); err != nil {
			t.Fatal(err)
		}
		if _, err := f.svc.HandleResult(ctx, "qlegacy", &wire.ExecResult{Type: 502, ErrorCode: 0}); err != nil {
			t.Fatal(err)
		}
		rows, err := f.db.QueryDump(ctx, `SELECT payload FROM outbox WHERE command_id='qlegacy'`)
		if err != nil || len(rows) != 1 {
			t.Fatal(rows, err)
		}
		var payload map[string]any
		if err := json.Unmarshal([]byte(rows[0][0]), &payload); err != nil {
			t.Fatal(err)
		}
		return payload
	}
	t.Run("legacy absent", func(t *testing.T) {
		payload := legacy(t)
		if _, present := payload["queryPagination"]; present {
			t.Fatalf("legacy receipts must not gain the key: %v", payload)
		}
	})
	t.Run("invalid audited not projected", func(t *testing.T) {
		f := newFixture(t)
		ctx := context.Background()
		if err := f.db.InsertCommand(ctx, nil, sqlite.Command{
			CommandID: "qbad", Target: testTarget, CommandType: 507,
			Payload: `{}`, State: "running", CreatedAt: time.Now(),
		}); err != nil {
			t.Fatal(err)
		}
		meta := `{"queryPagination":{"version":1,"partial":false,"stopReason":"EMPTY_REGION","observedPages":1}}`
		if _, err := f.svc.HandleResult(ctx, "qbad", &wire.ExecResult{Type: 507, ErrorCode: 0, MetaJSON: meta}); err != nil {
			t.Fatal(err)
		}
		rows, err := f.db.QueryDump(ctx, `SELECT payload FROM outbox WHERE command_id='qbad'`)
		if err != nil || len(rows) != 1 {
			t.Fatal(rows, err)
		}
		var payload map[string]any
		if err := json.Unmarshal([]byte(rows[0][0]), &payload); err != nil {
			t.Fatal(err)
		}
		if _, present := payload["queryPagination"]; present {
			t.Fatalf("invalid claim must not project: %v", payload)
		}
		audits, err := f.db.QueryDump(ctx, `SELECT count(*) FROM audit_log WHERE kind='query_pagination_invalid' AND subject='qbad'`)
		if err != nil || audits[0][0] != "1" {
			t.Fatalf("invalid claim must be audited exactly once: %v %v", audits, err)
		}
	})
	t.Run("failure receipt never projects", func(t *testing.T) {
		f := newFixture(t)
		ctx := context.Background()
		if err := f.db.InsertCommand(ctx, nil, sqlite.Command{
			CommandID: "qfail", Target: testTarget, CommandType: 502,
			Payload: `{}`, State: "running", CreatedAt: time.Now(),
		}); err != nil {
			t.Fatal(err)
		}
		meta := `{"queryPagination":{"version":1,"partial":true,"stopReason":"PAGE_BUDGET_EXHAUSTED","observedPages":3}}`
		state, err := f.svc.HandleResult(ctx, "qfail", &wire.ExecResult{Type: 502, ErrorCode: 201001, MetaJSON: meta})
		if err != nil || state != "failed" {
			t.Fatal(state, err)
		}
		rows, err := f.db.QueryDump(ctx, `SELECT payload FROM outbox WHERE command_id='qfail'`)
		if err != nil || len(rows) != 1 {
			t.Fatal(rows, err)
		}
		if strings.Contains(rows[0][0], "queryPagination") {
			t.Fatalf("failure receipts carry no partial-list claim: %v", rows[0][0])
		}
	})
}
