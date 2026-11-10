package admin

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestMulti508AdminMetadataAndExplicitBody(t *testing.T) {
	ctx := context.Background()
	db, e := sqlite.Open(filepath.Join(t.TempDir(), "multi.db"))
	if e != nil {
		t.Fatal(e)
	}
	defer db.Close()
	q, e := db.OpenRuntimeQueryRetention(ctx, true, "", "", false, false, true)
	if e != nil {
		t.Fatal(e)
	}
	s := New(Deps{DB: db, QueryRetention: q})
	token, e := s.IssueAdminToken(ctx)
	if e != nil {
		t.Fatal(e)
	}
	ctx = queryPairFixture(t, db, "device", "robot", time.Now())
	if _, e = db.Exec(ctx, `INSERT INTO openapi_callbacks(robot_id,type,callback_url,created_ms,updated_ms)VALUES('robot',11,'http://127.0.0.1/unused',1,1)`); e != nil {
		t.Fatal(e)
	}
	if e = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "cmd", Target: "device", CommandType: 508, Payload: `{"type":508}`, State: "running", CreatedAt: time.Now()}); e != nil {
		t.Fatal(e)
	}
	if e = q.AdmitMultiItem(ctx, "device", "cmd", []byte(`{"type":501,"queryResultVersion":1,"resultItemIndex":0,"groupName":"PRIVATE_NAME","groupOwner":"PRIVATE_OWNER","groupAnnouncement":"","nameList":[]}`), time.Now()); e != nil {
		t.Fatal(e)
	}
	mux := http.NewServeMux()
	s.Register(mux)
	for _, tc := range []struct {
		path, auth string
		code       int
		private    bool
	}{{"/query-items?target=device", token, 200, false}, {"/query-items/0?target=device", token, 200, true}, {"/query-items?target=other", token, 404, false}, {"/query-items?target=device", "", 401, false}, {"/query-items?target=device&limit=1000", token, 400, false}} {
		r := httptest.NewRequest("GET", "/api/v1/admin/commands/cmd"+tc.path, nil)
		if tc.auth != "" {
			r.Header.Set("Authorization", "Bearer "+tc.auth)
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != tc.code {
			t.Fatal(tc.path, w.Code, w.Body.String())
		}
		if strings.Contains(w.Body.String(), "PRIVATE_") != tc.private {
			t.Fatal("explicit body boundary", tc.path)
		}
		if tc.code == 200 {
			if w.Header().Get("Cache-Control") != "no-store" {
				t.Fatal("missing no-store")
			}
			var obj map[string]any
			if json.Unmarshal(w.Body.Bytes(), &obj) != nil {
				t.Fatal("not JSON")
			}
			if tc.private && obj["body"] == nil {
				t.Fatal("missing explicit body")
			}
		}
	}
}
