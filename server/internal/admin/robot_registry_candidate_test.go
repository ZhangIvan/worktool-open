package admin

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestRobotRegistryAdminDirectHandlers(t *testing.T) {
	f := newMutationNoSocketFixture(t)
	ctx := context.Background()
	for _, token := range []string{"", "synthetic-existing", "garbage"} {
		r := httptest.NewRequest("GET", "/api/v1/admin/robots", nil)
		r.Header.Set("Authorization", "Bearer "+token)
		w := httptest.NewRecorder()
		f.mux.ServeHTTP(w, r)
		if w.Code != 401 {
			t.Fatal(w.Code)
		}
	}
	if w := f.record("GET", "/api/v1/admin/robots", ""); w.Code != 409 || !strings.Contains(w.Body.String(), "ROBOT_REGISTRY_DISABLED") {
		t.Fatal(w.Code, w.Body.String())
	}
	if e := f.db.EnableImmutableRobotOwnershipCandidate(ctx); e != nil {
		t.Fatal(e)
	}
	if e := f.db.UpsertDevice(ctx, sqlite.Device{DeviceID: "device-a", Status: "active", PairedAt: time.Unix(100, 0)}); e != nil {
		t.Fatal(e)
	}
	cases := []struct {
		method, path, body string
		status             int
	}{
		{"POST", "/api/v1/admin/robots", `{"robotId":"admin"}`, 400},
		{"POST", "/api/v1/admin/robots", `{"robotId":"robot-a","tenant":"not-a-registry-policy"}`, 400},
		{"POST", "/api/v1/admin/robots", `{"robotId":"robot-a"} {}`, 400},
		{"POST", "/api/v1/admin/robots", `{"robotId":"robot-a"}`, 201},
		{"POST", "/api/v1/admin/robots", `{"robotId":"robot-a"}`, 409},
		{"GET", "/api/v1/admin/robots", "", 200},
		{"POST", "/api/v1/admin/robots/robot-a/binding", `{"deviceId":"missing"}`, 404},
		{"POST", "/api/v1/admin/robots/robot-a/binding", `{"deviceId":"device-a"}`, 200},
		{"POST", "/api/v1/admin/robots/robot-a/openapi-tokens", `{"tenant":"tenant-one"}`, 201},
		{"POST", "/api/v1/admin/robots/not-registered/openapi-tokens", `{}`, 404},
		{"POST", "/api/v1/admin/devices/device-a/delete", `{}`, 409},
	}
	for _, c := range cases {
		w := f.record(c.method, c.path, c.body)
		if w.Code != c.status {
			t.Fatalf("%s %s: %d %s", c.method, c.path, w.Code, w.Body.String())
		}
	}
	if _, e := f.db.Exec(ctx, `INSERT INTO commands(command_id,target,command_type,payload,state,created_at) VALUES('busy','device-a',506,'{}','execution_unknown',1)`); e != nil {
		t.Fatal(e)
	}
	for _, c := range []struct{ method, path string }{{http.MethodDelete, "/api/v1/admin/robots/robot-a/binding"}, {http.MethodPost, "/api/v1/admin/devices/device-a/unbind"}} {
		w := f.record(c.method, c.path, `{}`)
		if w.Code != 409 || !strings.Contains(w.Body.String(), "ROBOT_BINDING_BLOCKED") {
			t.Fatal(w.Code, w.Body.String())
		}
	}
	d, _, e := f.db.GetDevice(ctx, "device-a")
	if e != nil || d.RobotID != "robot-a" {
		t.Fatal(d, e)
	}
}
