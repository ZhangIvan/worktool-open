package admin

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"reflect"
	"testing"

	"cn.worktool.open/server/internal/store/sqlite"
)

func TestCommandTotalEvidence(t *testing.T) {
	sentinel := errors.New("synthetic SQL private detail")
	for _, tc := range []struct {
		name string
		rows [][]string
		err  error
		want int
		fail bool
	}{
		{"zero", [][]string{{"0"}}, nil, 0, false},
		{"positive", [][]string{{"100"}}, nil, 100, false},
		{"query failure", nil, sentinel, 0, true},
		{"no rows", nil, nil, 0, true},
		{"no columns", [][]string{{}}, nil, 0, true},
		{"extra rows", [][]string{{"0"}, {"1"}}, nil, 0, true},
		{"extra columns", [][]string{{"0", "1"}}, nil, 0, true},
		{"negative", [][]string{{"-1"}}, nil, 0, true},
		{"fraction", [][]string{{"0.5"}}, nil, 0, true},
		{"overflow", [][]string{{"999999999999999999999999999"}}, nil, 0, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			calls := 0
			n, err := commandTotal(context.Background(), func(_ context.Context, sql string, args ...any) ([][]string, error) {
				calls++
				if sql != "SELECT COUNT(*) FROM commands WHERE state = ?" || !reflect.DeepEqual(args, []any{"execution_unknown"}) {
					t.Fatal("COUNT query or bound parameters changed")
				}
				return tc.rows, tc.err
			}, " WHERE state = ?", "execution_unknown")
			if calls != 1 || (err != nil) != tc.fail || n != tc.want {
				t.Fatalf("calls=%d total=%d error=%v", calls, n, err)
			}
			if tc.err != nil && !errors.Is(err, sentinel) {
				t.Fatal("COUNT error was swallowed")
			}
			if tc.fail {
				w := httptest.NewRecorder()
				s := &Server{log: testLogger{t}}
				s.storeError(w, err)
				var body map[string]any
				if json.Unmarshal(w.Body.Bytes(), &body) != nil || w.Code != 500 || body["error"] != "STORE" || body["message"] != "存储错误（详情见服务端日志）" || len(body) != 2 {
					t.Fatalf("unsafe error response: %d %s", w.Code, w.Body.String())
				}
			}
		})
	}
}

func TestCommandsCountHTTPNoSocket(t *testing.T) {
	db, err := sqlite.Open(filepath.Join(t.TempDir(), "synthetic.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = db.Close() })
	s := New(Deps{DB: db, Log: testLogger{t}})
	token, err := s.IssueAdminToken(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	mux := http.NewServeMux()
	s.Register(mux)
	for _, tc := range []struct {
		path   string
		auth   bool
		status int
	}{
		{"/api/v1/admin/commands?state=execution_unknown&limit=1", true, 200},
		{"/api/v1/admin/commands?state=execution_unknown&limit=5", true, 200},
		{"/api/v1/admin/commands?limit=1", false, 401},
		{"/api/v1/admin/commands?limit=-1", true, 400},
	} {
		req := httptest.NewRequest("GET", tc.path, nil)
		if tc.auth {
			req.Header.Set("Authorization", "Bearer "+token)
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, req)
		if w.Code != tc.status {
			t.Fatalf("%s: %d %s", tc.path, w.Code, w.Body.String())
		}
		if tc.status == 200 {
			var body map[string]any
			if json.Unmarshal(w.Body.Bytes(), &body) != nil {
				t.Fatal("invalid JSON")
			}
			if body["total"] != float64(0) || body["count"] != float64(0) || body["offset"] != float64(0) || len(body["commands"].([]any)) != 0 || len(body) != 5 {
				t.Fatalf("success contract changed: %#v", body)
			}
		}
	}
}

func TestCommandsCountFailureStopsListNoSocket(t *testing.T) {
	calls := 0
	s := &Server{log: testLogger{t}}
	w := httptest.NewRecorder()
	req := httptest.NewRequest("GET", "/api/v1/admin/commands?state=execution_unknown&limit=1", nil)
	s.writeCommandPage(w, req, func(_ context.Context, query string, args ...any) ([][]string, error) {
		calls++
		if calls == 1 {
			return nil, errors.New("synthetic SQL private path")
		}
		// A successful empty list would mask the COUNT error in the old implementation.
		return [][]string{}, nil
	}, " WHERE state = ?", []any{"execution_unknown"}, 1, 0)
	var body map[string]any
	if calls != 1 || w.Code != 500 || json.Unmarshal(w.Body.Bytes(), &body) != nil || body["error"] != "STORE" || body["message"] != "存储错误（详情见服务端日志）" || len(body) != 2 {
		t.Fatalf("COUNT failure leaked or continued: calls=%d status=%d body=%s", calls, w.Code, w.Body.String())
	}
}
