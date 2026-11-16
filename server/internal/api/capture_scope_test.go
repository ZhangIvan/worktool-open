package api

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"fmt"
	"strings"
	"testing"
	"time"
)

func TestCaptureScopeCurrentOwnerAndInvalidation(t *testing.T) {
	for _, change := range []string{"revoke", "receiver", "robot", "expiry", "off"} {
		t.Run(change, func(t *testing.T) {
			f := newCaptureFixture(t)
			now := time.Now()
			v, e := f.q.CaptureScopes(f.ctx, "capture-device", now)
			if e != nil || len(v) != 1 || v[0].GrantID != f.grant {
				t.Fatal(v, e)
			}
			if v, e = f.q.CaptureScopes(context.Background(), "capture-device", now); e == nil || len(v) != 0 {
				t.Fatal("missing owner allowed")
			}
			e = nil
			switch change {
			case "revoke":
				e = f.q.RevokeCaptureGrant(f.ctx, f.grant, now)
			case "receiver":
				_, e = f.db.Exec(f.ctx, `UPDATE openapi_callbacks SET updated_ms=updated_ms+1`)
			case "robot":
				_, e = f.db.Exec(f.ctx, `UPDATE devices SET robot_id='other' WHERE device_id='capture-device'`)
			case "expiry":
				now = now.Add(2 * time.Hour)
			case "off":
				e = f.q.ConfigureCapture(f.ctx, false, "")
			}
			if e != nil {
				t.Fatal(e)
			}
			v, _ = f.q.CaptureScopes(f.ctx, "capture-device", now)
			if len(v) != 0 {
				t.Fatal("invalid scope retained")
			}
			rows, e := f.db.QueryDump(f.ctx, `SELECT revoked,title FROM d2_message_capture_grants_v1`)
			if e != nil || len(rows) != 1 || rows[0][0] != "1" || rows[0][1] != "" {
				t.Fatal("revocation not committed", rows, e)
			}
		})
	}
}
func TestCaptureScopeStrictRequest(t *testing.T) {
	valid := `{"type":904,"request":"capture_scope_v1","nonce":"` + strings.Repeat("a", 32) + `"}`
	if _, e := sqlite.ParseCaptureScopeRequest([]byte(valid)); e != nil {
		t.Fatal(e)
	}
	for _, s := range []string{strings.Replace(valid, `"type":904`, `"type":904,"type":904`, 1), strings.Replace(valid, `"type":904`, `"type":904,"entries":[]`, 1), valid + `{}`, strings.Replace(valid, strings.Repeat("a", 32), "bad", 1)} {
		if _, e := sqlite.ParseCaptureScopeRequest([]byte(s)); e == nil {
			t.Fatal("invalid request accepted")
		}
	}
}

func TestCaptureScopeOverCapRejectsWholeSnapshot(t *testing.T) {
	f := newCaptureFixture(t)
	// Deliberately corrupted/older over-cap database cannot yield a truncated consent list.
	for i := 0; i < 16; i++ {
		_, e := f.db.Exec(f.ctx, `INSERT INTO d2_message_capture_grants_v1(id,target,realm,incarnation,robot,callback_id,callback_version,recipient,profile_id,profile_hash,app_version,room_type,title,approved_at,valid_until,approval_ref,scope_kind,allow_same_title,revoked) SELECT id||?,target,realm,incarnation,robot,callback_id,callback_version,recipient,profile_id,profile_hash,app_version,room_type,title,approved_at,valid_until,approval_ref||?,scope_kind,allow_same_title,revoked FROM d2_message_capture_grants_v1 WHERE id=?`, fmt.Sprint(i), fmt.Sprint(i), f.grant)
		if e != nil {
			t.Fatal(e)
		}
	}
	scopes, e := f.q.CaptureScopes(f.ctx, "capture-device", time.Now())
	if e == nil || len(scopes) != 0 {
		t.Fatal("truncated snapshot exposed")
	}
}
