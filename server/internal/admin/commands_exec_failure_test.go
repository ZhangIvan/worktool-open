package admin

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strconv"
	"strings"
	"testing"
)

func strconvItoa(i int) string { return strconv.Itoa(i) }

// W4 缺口 B1：指令列表内联 exec 失败原因（errorCode/lastError 汇总）。一次
// 批量 outbox 查询消除工作台逐条详情 N+1；不伪造：成功码 0 与无回执 → null。
func TestCommandListInlinesExecFailureSummary(t *testing.T) {
	// 固定指令行投影：command_id,target,command_type,state,risk_class,dry_run,
	// created_at,terminal_at,terminal_state
	commandRow := func(id, state string) []string {
		return []string{id, "synthetic-target", "203", state, "L0", "0", "1700000000000", "1700000001000", state}
	}
	outboxRow := func(id, kind, lastErr, payload string) []string {
		return []string{id, kind, lastErr, payload}
	}
	execResult := func(code int) string {
		raw, _ := json.Marshal(map[string]any{"type": "exec_result", "commandId": "x", "errorCode": code, "finalState": "failed"})
		return string(raw)
	}
	for _, tc := range []struct {
		name       string
		commands   [][]string
		outbox     [][]string
		wantCode   map[string]*int
		wantErr    map[string]string
		wantCalls  int
		failOutbox bool
	}{
		{
			name:      "device failure code and delivery error",
			commands:  [][]string{commandRow("cmd-fail", "failed")},
			outbox:    [][]string{outboxRow("cmd-fail", "exec_result", "POST timeout", execResult(101002))},
			wantCode:  map[string]*int{"cmd-fail": intPtr(101002)},
			wantErr:   map[string]string{"cmd-fail": "POST timeout"},
			wantCalls: 3,
		},
		{
			name:      "success code stays null",
			commands:  [][]string{commandRow("cmd-ok", "succeeded")},
			outbox:    [][]string{outboxRow("cmd-ok", "exec_result", "", execResult(0))},
			wantCode:  map[string]*int{"cmd-ok": nil},
			wantErr:   map[string]string{"cmd-ok": ""},
			wantCalls: 3,
		},
		{
			name:      "no outbox rows stay empty",
			commands:  [][]string{commandRow("cmd-none", "queued")},
			outbox:    nil,
			wantCode:  map[string]*int{"cmd-none": nil},
			wantErr:   map[string]string{"cmd-none": ""},
			wantCalls: 3,
		},
		{
			name:       "outbox aggregation failure surfaces STORE error",
			commands:   [][]string{commandRow("cmd-store", "failed")},
			outbox:     nil,
			failOutbox: true,
			wantCalls:  2,
		},
		{
			name:     "latest exec_result wins and latest non-empty delivery error wins",
			commands: [][]string{commandRow("cmd-late", "failed")},
			outbox: [][]string{
				outboxRow("cmd-late", "exec_result", "first failure", execResult(101002)),
				outboxRow("cmd-late", "event_callback", "", `{"kind":"report"}`),
				outboxRow("cmd-late", "exec_result", "second failure", execResult(101003)),
			},
			wantCode:  map[string]*int{"cmd-late": intPtr(101003)},
			wantErr:   map[string]string{"cmd-late": "second failure"},
			wantCalls: 3,
		},
		{
			// F06：最新一条 exec_result 原值口径——先失败后成功 → null（成功
			// 码 0 显式清空此前失败码，不残留旧失败码）。
			name:     "failure then success resets errorCode to null",
			commands: [][]string{commandRow("cmd-recover", "succeeded")},
			outbox: [][]string{
				outboxRow("cmd-recover", "exec_result", "first failure", execResult(101002)),
				outboxRow("cmd-recover", "exec_result", "", execResult(0)),
			},
			wantCode:  map[string]*int{"cmd-recover": nil},
			wantErr:   map[string]string{"cmd-recover": "first failure"},
			wantCalls: 3,
		},
		{
			name:      "non exec_result kinds contribute delivery error only",
			commands:  [][]string{commandRow("cmd-cb", "succeeded")},
			outbox:    [][]string{outboxRow("cmd-cb", "event_callback", "receiver 502", `{"kind":"report"}`)},
			wantCode:  map[string]*int{"cmd-cb": nil},
			wantErr:   map[string]string{"cmd-cb": "receiver 502"},
			wantCalls: 3,
		},
	} {
		t.Run(tc.name, func(t *testing.T) {
			calls := 0
			var gotOutboxArgs []any
			s := &Server{log: testLogger{t}}
			w := httptest.NewRecorder()
			req := httptest.NewRequest("GET", "/api/v1/admin/commands?limit=10", nil)
			s.writeCommandPage(w, req, func(_ context.Context, query string, args ...any) ([][]string, error) {
				calls++
				switch calls {
				case 1:
					if query != `SELECT COUNT(*) FROM commands` || len(args) != 0 {
						t.Fatalf("COUNT query changed: %s %v", query, args)
					}
					return [][]string{{strconvItoa(len(tc.commands))}}, nil
				case 2:
					if !strings.Contains(query, "FROM commands") || strings.Contains(query, "outbox") {
						t.Fatalf("list query changed: %s", query)
					}
					return tc.commands, nil
				default:
					if !strings.Contains(query, "FROM outbox") {
						t.Fatalf("unexpected third query (N+1 regression?): %s", query)
					}
					gotOutboxArgs = args
					if tc.failOutbox {
						return nil, errors.New("synthetic outbox failure")
					}
					return tc.outbox, nil
				}
			}, "", nil, 10, 0)
			if tc.failOutbox {
				if w.Code != http.StatusInternalServerError {
					t.Fatalf("outbox aggregation failure swallowed: %d %s", w.Code, w.Body.String())
				}
				return
			}
			if calls != tc.wantCalls {
				t.Fatalf("query calls=%d want %d (N+1 regression?)", calls, tc.wantCalls)
			}
			var body struct {
				Commands []struct {
					CommandID string `json:"commandId"`
					ErrorCode *int   `json:"errorCode"`
					LastError string `json:"lastError"`
				} `json:"commands"`
			}
			if json.Unmarshal(w.Body.Bytes(), &body) != nil || len(body.Commands) != len(tc.commands) {
				t.Fatalf("bad body: %s", w.Body.String())
			}
			for _, item := range body.Commands {
				if !reflect.DeepEqual(item.ErrorCode, tc.wantCode[item.CommandID]) {
					t.Fatalf("%s errorCode=%v want %v", item.CommandID, item.ErrorCode, tc.wantCode[item.CommandID])
				}
				if item.LastError != tc.wantErr[item.CommandID] {
					t.Fatalf("%s lastError=%q want %q", item.CommandID, item.LastError, tc.wantErr[item.CommandID])
				}
			}
			if len(tc.outbox) > 0 {
				if len(gotOutboxArgs) != len(tc.commands) {
					t.Fatalf("outbox aggregation not scoped to the page ids: %v", gotOutboxArgs)
				}
			}
		})
	}
}

func intPtr(i int) *int { return &i }
