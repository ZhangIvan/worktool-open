package admin

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"net/http"
	"path/filepath"
	"strings"
	"testing"

	"cn.worktool.open/server/internal/store/sqlite"
)

// Fresh ordinary profile construction, fixed public fixture hash, no device seed.
func bindingHTTPFresh(t *testing.T, lifecycle bool) http.Handler {
	t.Helper()
	p := filepath.Join(t.TempDir(), "binding-precondition.db")
	hash := fmt.Sprintf("%x", sha256.Sum256([]byte(controlledHTTPTestBearer)))
	ctx := context.Background()
	var db *sqlite.ControlledAdminRegistry
	var err error
	if lifecycle {
		err = sqlite.BootstrapControlledAdminLifecycle(ctx, p, hash)
		if err == nil {
			db, err = sqlite.OpenControlledAdminLifecycle(ctx, p)
		}
	} else {
		err = sqlite.BootstrapControlledAdminRegistry(ctx, p, hash)
		if err == nil {
			db, err = sqlite.OpenControlledAdminRegistry(ctx, p)
		}
	}
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	if lifecycle {
		return NewControlledLifecycleHandler(db)
	}
	return NewControlledRegistryHandler(db)
}

func TestControlledBindingPreconditionHTTPContract(t *testing.T) {
	for _, lifecycle := range []bool{false, true} {
		t.Run(fmt.Sprint(lifecycle), func(t *testing.T) {
			h := bindingHTTPFresh(t, lifecycle)
			auth := "Bearer " + controlledHTTPTestBearer
			if w := controlledHTTPRequest(h, "POST", "/api/v1/admin/robots", `{"robotId":"R"}`, auth); w.Code != 201 {
				t.Fatal(w.Code)
			}
			before := controlledHTTPRequest(h, "GET", "/api/v1/admin/robots", "", auth).Body.String()
			if !strings.Contains(before, `"bindingContract":"audit-cas-v1"`) || !strings.Contains(before, `"bindingRevision":"0"`) {
				t.Fatal(before)
			}
			for _, tc := range []struct {
				name, body string
				status     int
			}{
				{"missing-body", "", 428}, {"missing-fields", `{}`, 428},
				{"missing-device", `{"expectedRevision":"0"}`, 428}, {"missing-revision", `{"expectedDeviceId":""}`, 428},
				{"number", `{"expectedDeviceId":"","expectedRevision":0}`, 400},
				{"null-device", `{"expectedDeviceId":null,"expectedRevision":"0"}`, 400},
				{"empty-revision", `{"expectedDeviceId":"","expectedRevision":""}`, 400},
				{"leading-zero", `{"expectedDeviceId":"","expectedRevision":"00"}`, 400},
				{"signed", `{"expectedDeviceId":"","expectedRevision":"+0"}`, 400},
				{"overflow", `{"expectedDeviceId":"","expectedRevision":"9223372036854775808"}`, 400},
				{"large-valid-stale", `{"expectedDeviceId":"","expectedRevision":"9007199254740993"}`, 409},
				{"wrong-device", `{"expectedDeviceId":"not-current","expectedRevision":"0"}`, 409},
				{"duplicate", `{"expectedDeviceId":"","expectedRevision":"0","expectedRevision":"0"}`, 400},
				{"escaped-duplicate", `{"expectedDeviceId":"","expectedRevision":"0","expected\u0052evision":"0"}`, 400},
				{"duplicate-device", `{"expectedDeviceId":"","expectedDeviceId":"","expectedRevision":"0"}`, 400},
				{"unknown", `{"expectedDeviceId":"","expectedRevision":"0","other":"x"}`, 400},
				{"extra-json", `{"expectedDeviceId":"","expectedRevision":"0"} {}`, 400},
				{"null", "null", 400}, {"oversize", `{"expectedDeviceId":"` + strings.Repeat("x", 4096) + `","expectedRevision":"0"}`, 400},
			} {
				t.Run(tc.name, func(t *testing.T) {
					w := controlledHTTPRequest(h, "DELETE", "/api/v1/admin/robots/R/binding", tc.body, auth)
					if w.Code != tc.status {
						t.Fatal(w.Code, w.Body.String())
					}
					if after := controlledHTTPRequest(h, "GET", "/api/v1/admin/robots", "", auth).Body.String(); after != before {
						t.Fatal("rejected request changed projection", after)
					}
				})
			}
			for _, tc := range []struct {
				body   string
				status int
			}{
				{`{"deviceId":"MISSING"}`, 428},
				{`{"deviceId":"MISSING","expectedDeviceId":"","expectedRevision":"0"}`, 404},
				{`{"deviceId":"MISSING","expectedDeviceId":"","expectedRevision":"1"}`, 409},
				{`{"deviceId":"MISSING","deviceId":"OTHER","expectedDeviceId":"","expectedRevision":"0"}`, 400},
				{`{"expectedDeviceId":"","expectedRevision":"0"}`, 400},
			} {
				if w := controlledHTTPRequest(h, "POST", "/api/v1/admin/robots/R/binding", tc.body, auth); w.Code != tc.status {
					t.Fatal(w.Code, w.Body.String())
				}
			}
			w := controlledHTTPRequest(h, "DELETE", "/api/v1/admin/robots/R/binding", `{"expectedDeviceId":"","expectedRevision":"0"}`, auth)
			var result sqlite.ControlledBindingResult
			if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &result) != nil || result.RobotID != "R" || result.DeviceID != "" || result.Changed || result.BindingRevision != "0" {
				t.Fatal(w.Code, w.Body.String())
			}
		})
	}
}

func TestControlledBindingPreconditionRejectsStaleDelete(t *testing.T) {
	for _, lifecycle := range []bool{false, true} {
		t.Run(fmt.Sprint(lifecycle), func(t *testing.T) {
			h := bindingHTTPFresh(t, lifecycle)
			auth := "Bearer " + controlledHTTPTestBearer
			if w := controlledHTTPRequest(h, "POST", "/api/v1/admin/robots", `{"robotId":"R"}`, auth); w.Code != 201 {
				t.Fatal(w.Code, w.Body.String())
			}
			// R has no binding events. A claimed revision of 1 is stale, even
			// though the current binding is empty and old code treats DELETE as no-op.
			w := controlledHTTPRequest(h, "DELETE", "/api/v1/admin/robots/R/binding", `{"expectedDeviceId":"","expectedRevision":"1"}`, auth)
			if w.Code != http.StatusConflict {
				t.Fatalf("stale DELETE accepted: status=%d body=%s", w.Code, w.Body.String())
			}
		})
	}
}
