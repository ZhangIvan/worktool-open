package api

import (
	"net/http"
	"net/http/httptest"
	"testing"

	"cn.worktool.open/server/internal/gateway"
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
)

func TestRobotInfoDoesNotOfferAnUnauthenticatedConfigProbe(t *testing.T) {
	db, err := sqlite.OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = db.Close() })
	machine := statemachine.Default()
	pipeline := scheduler.New(db, machine)
	logger := testLogger{t}
	hub := gateway.New(db, pipeline, machine, logger)
	mux := NewServeMux(Options{Server: NewServer(db, hub, pipeline, machine, logger)})
	for _, method := range []string{http.MethodGet, http.MethodPost} {
		for _, path := range []string{"/robot/robotInfo", "/robot/robotInfo?robotId=synthetic"} {
			rec := httptest.NewRecorder()
			mux.ServeHTTP(rec, httptest.NewRequest(method, path, nil))
			if rec.Code != http.StatusNotFound {
				t.Fatalf("%s %s = %d, want 404 without a configuration endpoint", method, path, rec.Code)
			}
		}
	}
	updateDocumented := false
	for _, route := range openapiSpecSyncRoutes {
		if route.Path == "/robot/robotInfo" {
			t.Fatal("removed configuration probe is still advertised")
		}
		if route.Path == "/robot/robotInfo/update" && route.Method == http.MethodPost {
			updateDocumented = true
		}
	}
	if !updateDocumented {
		t.Fatal("existing robot callback settings route missing from the contract")
	}
}
