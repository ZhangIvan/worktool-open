package api

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"net/http"
	"testing"
	"time"
)

func TestCapturePurgedSelectedRowDoesNotAbortNextAdmission(t *testing.T) {
	f := newCaptureFixture(t)
	now := time.Now()
	if _, _, _, err := f.q.AdmitCapture(f.ctx, "capture-device", "old-selected", captureBodyFixture(), now); err != nil {
		t.Fatal(err)
	}
	keys, err := f.q.PendingCapture(f.ctx, now)
	if err != nil || len(keys) != 1 {
		t.Fatal(keys, err)
	}
	// A selected key is only a hint. A concurrent maintenance pass can purge its
	// expired tombstone before acquisition; this must not abort remaining work.
	if _, err = f.db.Exec(f.ctx, `UPDATE d2_message_capture_observations_v1 SET received_at=?,body_expires=? WHERE event_id='old-selected'`, now.Add(-8*24*time.Hour).UnixMilli(), now.Add(-time.Hour).UnixMilli()); err != nil {
		t.Fatal(err)
	}
	if err = f.q.Sweep(f.ctx, now); err != nil {
		t.Fatal(err)
	}
	if _, ok, err := f.q.AcquireCapture(f.ctx, keys[0].Target, keys[0].Event, now); err != nil || ok {
		t.Fatalf("purged selection must be skipped: ok=%v err=%v", ok, err)
	}
	if _, _, _, err = f.q.AdmitCapture(f.ctx, "capture-device", "new-deliverable", captureBodyFixture(), time.Now()); err != nil {
		t.Fatal(err)
	}
	if err = f.w.DeliverDue(f.ctx); err != nil {
		t.Fatal(err)
	}
	if f.r.attempts() != 1 {
		t.Fatalf("later current observation not delivered: %d", f.r.attempts())
	}
}

func TestCaptureHTTPAcceptedCompletionRollbackNeverResends(t *testing.T) {
	f := newCaptureFixture(t)
	if _, _, _, err := f.q.AdmitCapture(f.ctx, "capture-device", "commit-fault", captureBodyFixture(), time.Now()); err != nil {
		t.Fatal(err)
	}
	// Real SQLite failure AFTER the receiver accepts the body, not a mocked
	// network outcome. Scope/grant and private data are exclusively synthetic.
	if _, err := f.db.Exec(f.ctx, `CREATE TRIGGER fail_capture_completion BEFORE UPDATE OF http_status ON d2_message_capture_observations_v1 BEGIN SELECT RAISE(ABORT,'injected completion failure'); END`); err != nil {
		t.Fatal(err)
	}
	if err := f.w.DeliverDue(f.ctx); err == nil {
		t.Fatal("completion failure was swallowed")
	}
	if f.r.attempts() != 1 {
		t.Fatal("expected one actual HTTP acceptance")
	}
	rows, err := f.db.QueryDump(f.ctx, `SELECT delivery_state,http_status,permit FROM d2_message_capture_observations_v1 WHERE event_id='commit-fault'`)
	if err != nil || len(rows) != 1 || rows[0][0] != "inflight" || rows[0][1] != "0" || rows[0][2] != "1" {
		t.Fatal(rows, err)
	}
	if _, err = f.db.Exec(f.ctx, `DROP TRIGGER fail_capture_completion`); err != nil {
		t.Fatal(err)
	}
	if err = f.w.DeliverDue(f.ctx); err != nil {
		t.Fatal(err)
	}
	if f.r.attempts() != 1 {
		t.Fatal("uncertain completion was resent")
	}
	q, err := f.db.OpenRuntimeQueryRetention(f.ctx, true, "", "")
	if err != nil {
		t.Fatal(err)
	}
	if err = q.ConfigureCapture(f.ctx, true, sqlite.CapturePolicy); err != nil {
		t.Fatal(err)
	}
	if err = q.RecoverInflight(f.ctx, time.Now()); err != nil {
		t.Fatal(err)
	}
	f.w.QueryRetention = q
	if err = f.w.DeliverDue(f.ctx); err != nil {
		t.Fatal(err)
	}
	rows, err = f.db.QueryDump(f.ctx, `SELECT delivery_state,http_status FROM d2_message_capture_observations_v1 WHERE event_id='commit-fault'`)
	if err != nil || len(rows) != 1 || rows[0][0] != "delivery_unknown" || rows[0][1] != "0" {
		t.Fatal(rows, err)
	}
	if f.r.attempts() != 1 || passiveCount(t, f.db, "commands") != "0" || passiveCount(t, f.db, "outbox") != "0" {
		t.Fatal("recovery replayed or synthesized business output")
	}
}

// Real loopback HTTP, followed by concurrent admin revocation before completion.
type captureAfterHTTP struct {
	after func()
	base  http.RoundTripper
}

func (r captureAfterHTTP) RoundTrip(req *http.Request) (*http.Response, error) {
	resp, err := r.base.RoundTrip(req)
	if err == nil {
		r.after()
	}
	return resp, err
}
func TestCaptureRevokedDuringHTTPDoesNotRestoreBodyOrRetry(t *testing.T) {
	f := newCaptureFixture(t)
	if _, _, _, err := f.q.AdmitCapture(f.ctx, "capture-device", "revoke-inflight", captureBodyFixture(), time.Now()); err != nil {
		t.Fatal(err)
	}
	var revokeErr error
	f.w.client.Transport = captureAfterHTTP{base: http.DefaultTransport, after: func() { revokeErr = f.q.RevokeCaptureGrant(f.ctx, f.grant, time.Now()) }}
	if err := f.w.DeliverDue(f.ctx); err == nil {
		t.Fatal("obsolete permit unexpectedly completed")
	}
	if revokeErr != nil {
		t.Fatal(revokeErr)
	}
	rows, err := f.db.QueryDump(f.ctx, `SELECT body,data_state,delivery_state FROM d2_message_capture_observations_v1 WHERE event_id='revoke-inflight'`)
	if err != nil || len(rows) != 1 || rows[0][0] != "" || rows[0][1] != "revoked" || rows[0][2] != "suppressed" {
		t.Fatal(rows, err)
	}
	if err = f.w.DeliverDue(f.ctx); err != nil {
		t.Fatal(err)
	}
	if f.r.attempts() != 1 {
		t.Fatal("revoked observation resent")
	}
	if passiveCount(t, f.db, "commands") != "0" {
		t.Fatal("callback created command")
	}
}
