package admin

// Shared fixture extracted without behavioral changes from the sealed source.
// The complete cron atomicity suite remains in cron_atomicity_no_socket_test.go.
import (
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

type mutationNoSocketFixture struct {
	db    *sqlite.DB
	s     *Server
	mux   *http.ServeMux
	token string
}

func newMutationNoSocketFixture(t *testing.T) *mutationNoSocketFixture {
	t.Helper()
	db, err := sqlite.Open(filepath.Join(t.TempDir(), "admin-mutation.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	svc := scheduler.New(db, statemachine.Default())
	s := New(Deps{DB: db, Pipeline: svc, Log: testLogger{t}})
	token, err := s.IssueAdminToken(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if err = db.InsertAPIToken(context.Background(), sha256Hex("synthetic-existing"), "synthetic-robot", "default", time.Now()); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec(context.Background(), `INSERT INTO openapi_callbacks(robot_id,type,callback_url,created_ms,updated_ms) VALUES('synthetic-robot',0,'http://127.0.0.1/old',1,1)`); err != nil {
		t.Fatal(err)
	}
	mux := http.NewServeMux()
	s.Register(mux)
	return &mutationNoSocketFixture{db, s, mux, token}
}
func mutationNoSocketCount(t *testing.T, f *mutationNoSocketFixture, sql string) string {
	t.Helper()
	rows, err := f.db.QueryDump(context.Background(), sql)
	if err != nil || len(rows) != 1 || len(rows[0]) != 1 {
		t.Fatalf("query %v %v", rows, err)
	}
	return rows[0][0]
}
func (f *mutationNoSocketFixture) record(method, path, body string) *httptest.ResponseRecorder {
	r := httptest.NewRequest(method, path, strings.NewReader(body))
	r.Header.Set("Authorization", "Bearer "+f.token)
	w := httptest.NewRecorder()
	f.mux.ServeHTTP(w, r)
	return w
}
