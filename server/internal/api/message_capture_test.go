package api

import (
	"bytes"

	"cn.worktool.open/server/internal/admin"
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

type captureFixture struct {
	s            *Server
	db           *sqlite.DB
	q            *sqlite.QueryRetention
	ctx          context.Context
	r            *receiver
	w            *OutboxWorker
	mux          *http.ServeMux
	token, grant string
	approval     map[string]any
}

func (f *captureFixture) call(t *testing.T, method, path, body, token string) *httptest.ResponseRecorder {
	t.Helper()
	req := httptest.NewRequest(method, path, strings.NewReader(body))
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	w := httptest.NewRecorder()
	f.mux.ServeHTTP(w, req)
	return w
}
func newCaptureFixture(t *testing.T) *captureFixture {
	t.Helper()
	return newCaptureFixtureWithMode(t, "", nil)
}
func newCaptureFixtureWithMode(t *testing.T, mode string, r *receiver) *captureFixture {
	t.Helper()
	s, db := newEventsServer(t)
	q, e := db.OpenRuntimeQueryRetention(context.Background(), true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	if e = q.ConfigureCapture(context.Background(), true, sqlite.CapturePolicy); e != nil {
		t.Fatal(e)
	}
	s.EnableQueryRetention(q)
	ctx := wire.WithAuthenticatedPayloadEncryption(queryPairFixture(t, db, "capture-device", "capture-robot", time.Now()), true)
	if r == nil {
		r = newReceiver(t, "capture-secret", 0)
	}
	bindRobotCallback(t, db, "capture-robot", 11, r.srv.URL+"/callback")
	w, e := NewOutboxWorker(db, OutboxConfig{CallbackSecret: "capture-secret"}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	w.QueryRetention = q
	adm := admin.New(admin.Deps{DB: db, QueryRetention: q})
	token, e := adm.IssueAdminToken(ctx)
	if e != nil {
		t.Fatal(e)
	}
	mux := http.NewServeMux()
	adm.Register(mux)
	f := &captureFixture{s: s, db: db, q: q, ctx: ctx, r: r, w: w, mux: mux, token: token}
	res := f.call(t, "GET", "/api/v1/admin/message-observations/grants/context?target=capture-device", "", token)
	if res.Code != 200 {
		t.Fatal(res.Code, res.Body.String())
	}
	var info map[string]any
	json.Unmarshal(res.Body.Bytes(), &info)
	f.approval = map[string]any{"target": "capture-device", "policy": sqlite.CapturePolicy, "allowVisibleSnapshots": true, "scopeKind": "display_title_class", "allowSameTitleRooms": true, "approvalRef": "local-offline-approval", "validUntil": time.Now().Add(time.Hour).UnixMilli(), "expectedOwner": info["expectedOwner"], "expectedCallback": info["expectedCallback"], "profileId": "local-profile", "profileHash": strings.Repeat("a", 64), "appVersion": "5.0.13(84802)", "roomType": 1, "title": "private-title"}
	if mode != "" {
		f.approval["captureMode"] = mode
		if !strings.Contains(res.Body.String(), sqlite.CaptureSingleSnapshot) {
			t.Fatal("bounded mode is not advertised by the current context")
		}
	}
	raw, _ := json.Marshal(f.approval)
	res = f.call(t, "POST", "/api/v1/admin/message-observations/grants", string(raw), token)
	if res.Code != 201 {
		t.Fatal(res.Code, res.Body.String())
	}
	json.Unmarshal(res.Body.Bytes(), &info)
	f.grant = info["grantId"].(string)
	if mode != "" && (info["captureMode"] != mode || info["budgetSpent"] != false) {
		t.Fatal("bounded approval metadata mismatch")
	}
	return f
}
func captureBodyFixture() json.RawMessage {
	raw, _ := json.Marshal(map[string]any{"type": 101, "roomType": 1, "titleList": []string{"private-title"}, "messageList": []any{map[string]any{"sender": 0, "textType": 1, "nameList": []string{"private-name"}, "itemMessageList": []any{map[string]any{"feature": 2, "text": "private-text"}}}}, "capture": map[string]any{"version": 1, "scopeKind": "display_title_class", "semantics": "visible_incoming_text_snapshot", "profileId": "local-profile", "profileHash": strings.Repeat("a", 64), "appVersion": "5.0.13(84802)", "observedAt": time.Now().UnixMilli()}})
	return raw
}
func TestCaptureAdminGrantTransportDedupAndExplicitBody(t *testing.T) {
	f := newCaptureFixture(t)
	body := captureBodyFixture()
	list := json.RawMessage("[" + string(body) + "]")
	for i, event := range []string{"event-a", "event-a", "event-b"} {
		handled, dup, conflict, _, e := f.s.HandleOrdinaryPassiveFrame(f.ctx, "capture-device", "", event, "transport-digest", list)
		if e != nil || !handled || conflict || dup != (i == 1) {
			t.Fatal(handled, dup, conflict, e)
		}
	}
	if passiveCount(t, f.db, "d2_message_capture_observations_v1") != "2" || passiveCount(t, f.db, "outbox") != "0" {
		t.Fatal("semantic dedup or generic outbox")
	}
	approval, _ := json.Marshal(f.approval)
	if duplicate := f.call(t, "POST", "/api/v1/admin/message-observations/grants", string(approval), f.token); duplicate.Code != 409 {
		t.Fatal("repeated approval must not create another scope")
	}
	grants := f.call(t, "GET", "/api/v1/admin/message-observations/grants?target=capture-device", "", f.token)
	if grants.Code != 200 || !strings.Contains(grants.Body.String(), f.grant) || strings.Contains(grants.Body.String(), "private-") {
		t.Fatal("safe lookup after uncertain create", grants.Code)
	}
	res := f.call(t, "GET", "/api/v1/admin/message-observations?target=capture-device", "", f.token)
	if res.Code != 200 || strings.Contains(res.Body.String(), "private-") {
		t.Fatal("metadata body leakage", res.Code)
	}
	res = f.call(t, "GET", "/api/v1/admin/message-observations/event-a/body?target=capture-device", "", f.token)
	if res.Code != 200 || !strings.Contains(res.Body.String(), "private-text") || res.Header().Get("Cache-Control") != "no-store" {
		t.Fatal("explicit body", res.Code)
	}
	// §10.5(a)（v1.3）：admin body 端点为 JSON 透明消费——响应中的 body 必须
	// 与发送的原始 item 字节逐字相等（v1.3 起存储即原始字节，非 canonical
	// 重排串；该 fixture 的 map 序串 ≠ Go canonical 序，可作有效区分）。
	var obs struct {
		EventID string          `json:"eventId"`
		Body    json.RawMessage `json:"body"`
	}
	if e := json.Unmarshal(res.Body.Bytes(), &obs); e != nil || obs.EventID != "event-a" {
		t.Fatal("body endpoint shape", e)
	}
	if !bytes.Equal(bytes.TrimSpace(obs.Body), bytes.TrimSpace(body)) {
		t.Fatalf("admin body endpoint returned non-raw bytes:\ngot  =%s\nwant =%s", obs.Body, body)
	}
	for _, path := range []string{"/api/v1/admin/message-observations?target=capture-device", "/api/v1/admin/message-observations/event-a/body?target=capture-device"} {
		if res = f.call(t, "GET", path, "", ""); res.Code != 401 {
			t.Fatal("unauthenticated read")
		}
	}
	if e := f.w.DeliverDue(f.ctx); e != nil {
		t.Fatal(e)
	}
	if f.r.attempts() != 2 || f.r.badSignSeen {
		t.Fatal("actual HTTP/signature", f.r.attempts())
	}
	rows, e := f.db.QueryDump(f.ctx, `SELECT detail FROM audit_log`)
	if e != nil {
		t.Fatal(e)
	}
	for _, row := range rows {
		if strings.Contains(strings.Join(row, ""), "private-") {
			t.Fatal("private audit")
		}
	}
}
func TestCaptureObservationWithinGrantAtAdmission(t *testing.T) {
	cases := []struct {
		name         string
		businessTime func(approved, until int64) int64
		observation  func(approved, until int64) int64
		wantAdmit    bool
	}{
		{"at-expiry", func(_, until int64) int64 { return until - 1 }, func(_, until int64) int64 { return until }, false},
		{"after-expiry", func(_, until int64) int64 { return until - 1 }, func(_, until int64) int64 { return until + 1 }, false},
		{"before-expiry", func(_, until int64) int64 { return until - 1 }, func(_, until int64) int64 { return until - 1 }, true},
		{"before-approval", func(approved, _ int64) int64 { return approved }, func(approved, _ int64) int64 { return approved - 1 }, false},
		{"admission-at-expiry", func(_, until int64) int64 { return until }, func(_, until int64) int64 { return until - 1 }, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			f := newCaptureFixture(t)
			res := f.call(t, "GET", "/api/v1/admin/message-observations/grants?target=capture-device", "", f.token)
			var grants struct {
				Items []struct {
					GrantID    string `json:"grantId"`
					ApprovedAt int64  `json:"approvedAt"`
					ValidUntil int64  `json:"validUntil"`
				} `json:"items"`
			}
			if res.Code != http.StatusOK || json.Unmarshal(res.Body.Bytes(), &grants) != nil ||
				len(grants.Items) != 1 || grants.Items[0].GrantID != f.grant {
				t.Fatal("admin grant metadata unavailable", res.Code)
			}
			grant := grants.Items[0]
			now := time.UnixMilli(tc.businessTime(grant.ApprovedAt, grant.ValidUntil))
			f.s.Now = func() time.Time { return now }
			var body map[string]json.RawMessage
			if err := json.Unmarshal(captureBodyFixture(), &body); err != nil {
				t.Fatal(err)
			}
			var header map[string]json.RawMessage
			if err := json.Unmarshal(body["capture"], &header); err != nil {
				t.Fatal(err)
			}
			header["observedAt"], _ = json.Marshal(tc.observation(grant.ApprovedAt, grant.ValidUntil))
			body["capture"], _ = json.Marshal(header)
			list, err := json.Marshal([]map[string]json.RawMessage{body})
			if err != nil {
				t.Fatal(err)
			}
			const event = "grant-time-boundary"
			handled, duplicate, conflict, receipt, err := f.s.HandleOrdinaryPassiveFrame(f.ctx, "capture-device", "", event, "transport-digest", list)
			if !handled || duplicate || conflict {
				t.Fatal("unexpected disposition", handled, duplicate, conflict)
			}
			if tc.wantAdmit {
				if err != nil || receipt == nil || receipt.EventID != event || receipt.DataState != "observed" {
					t.Fatal("within-grant observation refused", err)
				}
				return
			}
			if !errors.Is(err, sqlite.ErrCaptureApproval) || receipt != nil {
				t.Errorf("outside-grant observation accepted: error=%v, receipt=%t", err, receipt != nil)
			}
			if count := passiveCount(t, f.db, "d2_message_capture_observations_v1"); count != "0" {
				t.Errorf("outside-grant observation was persisted: count=%s", count)
			}
			due, err := f.q.PendingCapture(f.ctx, now)
			if err != nil || len(due) != 0 {
				t.Errorf("outside-grant observation entered callback queue: count=%d, error=%v", len(due), err)
			}
			if count := passiveCount(t, f.db, "outbox"); count != "0" {
				t.Errorf("outside-grant observation entered generic outbox: count=%s", count)
			}
		})
	}
}

func TestCaptureRefuseMissingScopeAndDuplicateApprovalKeys(t *testing.T) {
	f := newCaptureFixture(t)
	for _, key := range []string{"allowSameTitleRooms", "scopeKind", "allowVisibleSnapshots", "expectedOwner", "expectedCallback", "profileHash"} {
		copy := map[string]any{}
		for k, v := range f.approval {
			copy[k] = v
		}
		delete(copy, key)
		raw, _ := json.Marshal(copy)
		res := f.call(t, "POST", "/api/v1/admin/message-observations/grants", string(raw), f.token)
		if res.Code < 400 {
			t.Fatal("missing scope accepted", key)
		}
	}
	raw, _ := json.Marshal(f.approval)
	raw = append([]byte(`{"allowSameTitleRooms":false,`), raw[1:]...)
	res := f.call(t, "POST", "/api/v1/admin/message-observations/grants", string(raw), f.token)
	if res.Code != 400 {
		t.Fatal("duplicate approval accepted", res.Code)
	}
}
func TestCaptureRejectsUnknownOrMalformedModeBeforeGrantCreation(t *testing.T) {
	f := newCaptureFixture(t)
	for _, mode := range []any{"", "continuous", "single_snapshot_v2", nil, true} {
		f.approval["captureMode"] = mode
		raw, err := json.Marshal(f.approval)
		if err != nil {
			t.Fatal(err)
		}
		response := f.call(t, "POST", "/api/v1/admin/message-observations/grants", string(raw), f.token)
		if response.Code != http.StatusBadRequest {
			t.Fatal("unsupported mode did not fail strict request decoding", response.Code)
		}
	}
	delete(f.approval, "captureMode")
	for _, fields := range []map[string]any{
		{"CaptureMode": sqlite.CaptureSingleSnapshot},
		{"CAPTUREMODE": sqlite.CaptureSingleSnapshot},
		{"captureMode": sqlite.CaptureSingleSnapshot, "CaptureMode": sqlite.CaptureSingleSnapshot},
	} {
		for key, value := range fields {
			f.approval[key] = value
		}
		raw, err := json.Marshal(f.approval)
		if err != nil {
			t.Fatal(err)
		}
		response := f.call(t, "POST", "/api/v1/admin/message-observations/grants", string(raw), f.token)
		if response.Code != http.StatusBadRequest {
			t.Errorf("noncanonical mode key response = %d, want 400", response.Code)
		}
		for key := range fields {
			delete(f.approval, key)
		}
	}
	if count := passiveCount(t, f.db, "d2_message_capture_grants_v1"); count != "1" {
		t.Fatal("malformed mode created a grant")
	}
}

func TestCaptureRevocationOwnerReceiverCloseExpiry(t *testing.T) {
	for _, mode := range []string{"revoke", "owner", "receiver", "flag", "policy", "expiry", "conflict", "rollback"} {
		t.Run(mode, func(t *testing.T) {
			f := newCaptureFixture(t)
			body := captureBodyFixture()
			if mode == "rollback" {
				if _, e := f.db.Exec(f.ctx, `CREATE TRIGGER refuse_capture BEFORE INSERT ON d2_message_capture_observations_v1 BEGIN SELECT RAISE(ABORT,'local-test');END`); e != nil {
					t.Fatal(e)
				}
			}
			_, _, _, e := f.q.AdmitCapture(f.ctx, "capture-device", "event-a", body, time.Now())
			if mode == "rollback" {
				if e == nil || passiveCount(t, f.db, "d2_message_capture_observations_v1") != "0" {
					t.Fatal("failed transaction partial state")
				}
				return
			}
			if e != nil {
				t.Fatal(e)
			}
			now := time.Now()
			switch mode {
			case "revoke":
				res := f.call(t, "DELETE", "/api/v1/admin/message-observations/grants/"+f.grant, "", f.token)
				if res.Code != 200 {
					t.Fatal(res.Code)
				}
			case "owner":
				_, e = f.db.Exec(f.ctx, `UPDATE devices SET robot_id='different' WHERE device_id='capture-device'`)
			case "receiver":
				_, e = f.db.Exec(f.ctx, `UPDATE openapi_callbacks SET updated_ms=updated_ms+1`)
			case "flag":
				e = f.q.ConfigureCapture(f.ctx, false, "")
				if e == nil {
					e = f.q.ConfigureCapture(f.ctx, true, sqlite.CapturePolicy)
				}
			case "policy":
				tx, _ := f.db.Tx(f.ctx)
				e = f.q.SetConfigTx(f.ctx, tx, 1, "B", false, "local", now)
				if e == nil {
					e = tx.Commit()
				} else {
					tx.Rollback()
				}
			case "expiry":
				now = now.Add(2 * time.Hour)
			case "conflict":
				changed := strings.Replace(string(body), "private-text", "changed-text", 1)
				dup, conflict, _, err := f.q.AdmitCapture(f.ctx, "capture-device", "event-a", []byte(changed), now)
				if err != nil || !dup || !conflict {
					t.Fatal("conflict not recorded", err)
				}
			}
			if e != nil {
				t.Fatal(e)
			}
			if e = f.q.Sweep(f.ctx, now); e != nil {
				t.Fatal(e)
			}
			f.w.now = func() time.Time { return now }
			if e = f.w.DeliverDue(f.ctx); e != nil {
				t.Fatal(e)
			}
			if f.r.attempts() != 0 {
				t.Fatal("forbidden delivery")
			}
			rows, e := f.db.QueryDump(f.ctx, `SELECT length(body) FROM d2_message_capture_observations_v1`)
			if e != nil || len(rows) != 1 || rows[0][0] != "0" {
				t.Fatal("body not erased", rows, e)
			}
		})
	}
}
func TestCaptureIgnoresCallbackReplyAndUnknownRecovery(t *testing.T) {
	f := newCaptureFixture(t)
	calls := 0
	malicious := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls++
		w.Header().Set("Content-Type", "application/json")
		w.Write([]byte(`{"code":0,"data":{"type":5000,"info":{"text":"must-not-send"}},"list":[{"type":203,"spoken":"must-not-send"}]}`))
	}))
	defer malicious.Close()
	if res := f.call(t, "DELETE", "/api/v1/admin/message-observations/grants/"+f.grant, "", f.token); res.Code != 200 {
		t.Fatal(res.Code)
	}
	if _, e := f.db.Exec(f.ctx, `UPDATE openapi_callbacks SET callback_url=?,updated_ms=updated_ms+1`, malicious.URL); e != nil {
		t.Fatal(e)
	}
	info, e := f.q.CaptureApprovalContext(f.ctx, "capture-device", time.Now())
	if e != nil {
		t.Fatal(e)
	}
	f.approval["expectedCallback"] = info["expectedCallback"]
	f.approval["approvalRef"] = "new-offline-approval-after-revoke"
	raw, _ := json.Marshal(f.approval)
	if res := f.call(t, "POST", "/api/v1/admin/message-observations/grants", string(raw), f.token); res.Code != 201 {
		t.Fatal(res.Code, res.Body.String())
	}
	f.w.SetReplyPipeline(scheduler.New(f.db, statemachine.Default()))
	if _, _, _, e = f.q.AdmitCapture(f.ctx, "capture-device", "sent", captureBodyFixture(), time.Now()); e != nil {
		t.Fatal(e)
	}
	if e = f.w.DeliverDue(f.ctx); e != nil {
		t.Fatal(e)
	}
	if calls != 1 || passiveCount(t, f.db, "commands") != "0" {
		t.Fatal("reply produced business action")
	}
	if _, _, _, e = f.q.AdmitCapture(f.ctx, "capture-device", "uncertain", captureBodyFixture(), time.Now()); e != nil {
		t.Fatal(e)
	}
	permit, ok, e := f.q.AcquireCapture(f.ctx, "capture-device", "uncertain", time.Now())
	if e != nil || !ok || permit.CaptureEventID != "uncertain" {
		t.Fatal(ok, e)
	}
	q, e := f.db.OpenRuntimeQueryRetention(f.ctx, true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	if e = q.ConfigureCapture(f.ctx, true, sqlite.CapturePolicy); e != nil {
		t.Fatal(e)
	}
	if e = q.RecoverInflight(f.ctx, time.Now()); e != nil {
		t.Fatal(e)
	}
	f.w.QueryRetention = q
	if e = f.w.DeliverDue(f.ctx); e != nil {
		t.Fatal(e)
	}
	if calls != 1 {
		t.Fatal("unknown network write blindly retried")
	}
	page, e := q.CaptureObservations(f.ctx, "capture-device", "uncertain", 0, 10, time.Now())
	if e != nil || len(page.Items) != 1 || page.Items[0].DeliveryState != "delivery_unknown" {
		t.Fatal(page, e)
	}
}
func TestCaptureDisabledAndUnapprovedShapes(t *testing.T) {
	f := newCaptureFixture(t)
	body := captureBodyFixture()
	for _, mode := range []string{"no-owner", "outgoing", "image", "room", "profile", "version", "old-observation", "legacy", "mixed"} {
		t.Run(mode, func(t *testing.T) {
			var value map[string]any
			json.Unmarshal(body, &value)
			ctx := f.ctx
			switch mode {
			case "no-owner":
				ctx = context.Background()
			case "outgoing":
				value["messageList"].([]any)[0].(map[string]any)["sender"] = 1
			case "image":
				value["messageList"].([]any)[0].(map[string]any)["image"] = "private-image"
			case "room":
				value["titleList"] = []string{"not-approved"}
			case "profile":
				value["capture"].(map[string]any)["profileId"] = "other"
			case "version":
				value["capture"].(map[string]any)["appVersion"] = "other"
			case "old-observation":
				value["capture"].(map[string]any)["observedAt"] = time.Now().Add(-time.Hour).UnixMilli()
			case "legacy":
				delete(value, "capture")
			}
			raw, _ := json.Marshal([]any{value})
			if mode == "mixed" {
				raw = []byte("[" + string(body) + `,{"type":105,"friendName":"x"}]`)
			}
			handled, _, _, _, e := f.s.HandleOrdinaryPassiveFrame(ctx, "capture-device", "", "bad-"+mode, "digest", raw)
			if !handled || e == nil {
				t.Fatal("unapproved accepted", mode)
			}
		})
	}
	if passiveCount(t, f.db, "d2_message_capture_observations_v1") != "0" {
		t.Fatal("invalid frames persisted")
	}
	if e := f.q.ConfigureCapture(f.ctx, false, ""); e != nil {
		t.Fatal(e)
	}
	if _, _, _, e := f.q.AdmitCapture(f.ctx, "capture-device", "disabled", body, time.Now()); e == nil {
		t.Fatal("disabled accepted")
	}
}
func TestCaptureSharedCapacityAndApprovalAuditRollback(t *testing.T) {
	f := newCaptureFixture(t)
	now := time.Now()
	if _, e := f.db.Exec(f.ctx, `WITH RECURSIVE n(x) AS(SELECT 1 UNION ALL SELECT x+1 FROM n WHERE x<100) INSERT INTO query_retention_v1(command_id,target,type,mode,policy_version,first_admit,body_expires,data_state,delivery_state,body,digest,ready) SELECT 'budget-'||x,'capture-device',503,'B',1,?,?,'provisional','waiting','{}','synthetic-budget',0 FROM n`, now.UnixMilli(), now.Add(time.Hour).UnixMilli()); e != nil {
		t.Fatal(e)
	}
	if _, _, _, e := f.q.AdmitCapture(f.ctx, "capture-device", "over-budget", captureBodyFixture(), now); !errors.Is(e, sqlite.ErrQueryRetentionFull) {
		t.Fatal("shared device budget not enforced", e)
	}
	if passiveCount(t, f.db, "d2_message_capture_observations_v1") != "0" {
		t.Fatal("capacity partial write")
	}
	if _, e := f.db.Exec(f.ctx, `CREATE TRIGGER deny_grant_audit BEFORE INSERT ON audit_log WHEN NEW.kind='message_observation_grant' BEGIN SELECT RAISE(ABORT,'local-failure');END`); e != nil {
		t.Fatal(e)
	}
	f.approval["approvalRef"] = "audit-rollback"
	f.approval["title"] = "another-title"
	raw, _ := json.Marshal(f.approval)
	res := f.call(t, "POST", "/api/v1/admin/message-observations/grants", string(raw), f.token)
	if res.Code < 400 || passiveCount(t, f.db, "d2_message_capture_grants_v1") != "1" {
		t.Fatal("grant committed without audit")
	}
}
func TestCaptureGlobalDisableRequiresNewScope(t *testing.T) {
	f := newCaptureFixture(t)
	for _, step := range []struct {
		version int64
		on      bool
	}{{1, false}, {2, true}} {
		tx, e := f.db.Tx(f.ctx)
		if e != nil {
			t.Fatal(e)
		}
		if e = f.q.SetConfigTx(f.ctx, tx, step.version, "B", step.on, "offline", time.Now()); e != nil {
			tx.Rollback()
			t.Fatal(e)
		}
		if e = tx.Commit(); e != nil {
			t.Fatal(e)
		}
	}
	if _, _, _, e := f.q.AdmitCapture(f.ctx, "capture-device", "new-after-close", captureBodyFixture(), time.Now()); !errors.Is(e, sqlite.ErrCaptureApproval) {
		t.Fatal("closed scope revived", e)
	}
	grants, e := f.q.CaptureGrants(f.ctx, "capture-device", time.Now())
	if e != nil || len(grants) != 1 || grants[0]["revoked"] != true {
		t.Fatal("scope not revoked", e)
	}
}

func TestCaptureSingleSnapshotConcurrentAdmissionAndResume(t *testing.T) {
	f := newCaptureFixtureWithMode(t, sqlite.CaptureSingleSnapshot, nil)
	raw := markedCaptureBody(t, map[string]any{"grantId": f.grant, "captureMode": sqlite.CaptureSingleSnapshot})
	now := time.Now()
	type result struct {
		event   string
		err     error
		receipt *sqlite.CaptureAdmissionReceipt
	}
	results := make(chan result, 2)
	start := make(chan struct{})
	for _, event := range []string{"bounded-first", "bounded-second"} {
		go func(event string) {
			<-start
			_, _, receipt, err := f.q.AdmitCapture(f.ctx, "capture-device", event, raw, now)
			results <- result{event, err, receipt}
		}(event)
	}
	close(start)
	var winner string
	for range 2 {
		got := <-results
		if got.err == nil {
			if winner != "" || got.receipt == nil || got.receipt.EventID != got.event {
				t.Fatal("more than one admission or missing receipt")
			}
			winner = got.event
		} else if !errors.Is(got.err, sqlite.ErrCaptureApproval) || got.receipt != nil {
			t.Fatal(got.err)
		}
	}
	if winner == "" || passiveCount(t, f.db, "d2_message_capture_observations_v1") != "1" {
		t.Fatal("exactly one observation did not commit")
	}
	scopes, err := f.q.CaptureScopes(f.ctx, "capture-device", now)
	if err != nil || len(scopes) != 1 || scopes[0].CaptureMode != sqlite.CaptureSingleSnapshot ||
		scopes[0].BudgetSpent == nil || !*scopes[0].BudgetSpent {
		t.Fatal("signed scope source did not reflect the durable spent grant", err)
	}
	duplicate, conflict, receipt, err := f.q.AdmitCapture(f.ctx, "capture-device", winner, raw, now)
	if err != nil || !duplicate || conflict || receipt == nil {
		t.Fatal("duplicate disposition changed", err)
	}
	permit, ok, err := f.q.AcquireCapture(f.ctx, "capture-device", winner, now)
	if err != nil || !ok || !permit.CaptureSingleAttempt || permit.Sequence != 1 {
		t.Fatal("first permit unavailable", err)
	}
	if _, ok, err = f.q.AcquireCapture(f.ctx, "capture-device", winner, now); err != nil || ok {
		t.Fatal("duplicate worker obtained second permit", err)
	}
	reopened, err := f.db.OpenRuntimeQueryRetention(f.ctx, true, "", "")
	if err != nil {
		t.Fatal(err)
	}
	if err = reopened.ConfigureCapture(f.ctx, true, sqlite.CapturePolicy); err != nil {
		t.Fatal(err)
	}
	if err = reopened.RecoverInflight(f.ctx, now); err != nil {
		t.Fatal(err)
	}
	f.w.QueryRetention = reopened
	if err = f.w.DeliverDue(f.ctx); err != nil {
		t.Fatal(err)
	}
	if f.r.attempts() != 0 {
		t.Fatal("reserved pre-crash delivery was sent after restart")
	}
	rows, err := f.db.QueryDump(f.ctx, `SELECT delivery_state,permit FROM d2_message_capture_observations_v1`)
	if err != nil || len(rows) != 1 || rows[0][0] != "delivery_unknown" || rows[0][1] != "1" {
		t.Fatal("restart lost the attempt state", err)
	}
	if _, _, receipt, err = reopened.AdmitCapture(f.ctx, "capture-device", "after-reopen", raw, now); !errors.Is(err, sqlite.ErrCaptureApproval) || receipt != nil {
		t.Fatal("reopening restored observation budget", err)
	}
}

type captureFailedTransport struct{ calls *int }

func (transport captureFailedTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	*transport.calls++
	if req.GetBody != nil {
		return nil, errors.New("replayable request")
	}
	return nil, io.ErrUnexpectedEOF
}

func TestCaptureSingleSnapshotHTTPFailureIsNotRetriedOrRedirected(t *testing.T) {
	for _, tc := range []struct {
		name      string
		status    int
		wantState string
	}{
		{"success", 200, "delivered"},
		{"bad-status", 500, "failed"},
		{"redirect", 307, "failed"},
		{"network-unknown", 0, "delivery_unknown"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var hits atomic.Int32
			var redirects atomic.Int32
			sink := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				redirects.Add(1)
				w.WriteHeader(http.StatusOK)
			}))
			defer sink.Close()
			receiverURL := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				hits.Add(1)
				if tc.status == 307 {
					w.Header().Set("Location", sink.URL)
				}
				w.WriteHeader(tc.status)
			}))
			defer receiverURL.Close()
			f := newCaptureFixtureWithMode(t, sqlite.CaptureSingleSnapshot, &receiver{srv: receiverURL})
			f.w.client = &http.Client{} // Default client would follow a 307 with a replayable body.
			transportCalls := 0
			if tc.status == 0 {
				f.w.client.Transport = captureFailedTransport{calls: &transportCalls}
			}
			now := time.Now()
			f.w.now = func() time.Time { return now }
			if _, _, receipt, err := f.q.AdmitCapture(f.ctx, "capture-device", "bounded-http",
				markedCaptureBody(t, map[string]any{"grantId": f.grant, "captureMode": sqlite.CaptureSingleSnapshot}), now); err != nil || receipt == nil {
				t.Fatal("bounded observation failed", err)
			}
			if err := f.w.DeliverDue(f.ctx); err != nil {
				t.Fatal(err)
			}
			now = now.Add(2 * time.Minute)
			if err := f.w.DeliverDue(f.ctx); err != nil {
				t.Fatal(err)
			}
			if int(hits.Load())+transportCalls != 1 || redirects.Load() != 0 {
				t.Fatal("bounded delivery attempted again or followed redirect", hits.Load(), transportCalls, redirects.Load())
			}
			rows, err := f.db.QueryDump(f.ctx, `SELECT delivery_state,permit,http_status FROM d2_message_capture_observations_v1`)
			if err != nil || len(rows) != 1 || rows[0][0] != tc.wantState || rows[0][1] != "1" ||
				rows[0][2] != strconv.Itoa(tc.status) {
				t.Fatal("wrong bounded delivery disposition", rows, err)
			}
			r := f.call(t, "GET", "/api/v1/admin/message-observations/grants?target=capture-device", "", f.token)
			var grants struct {
				Items []map[string]any `json:"items"`
			}
			if r.Code != http.StatusOK || json.Unmarshal(r.Body.Bytes(), &grants) != nil || len(grants.Items) != 1 ||
				grants.Items[0]["captureMode"] != sqlite.CaptureSingleSnapshot || grants.Items[0]["budgetSpent"] != true {
				t.Fatal("admin did not report the spent bounded grant", r.Code)
			}
		})
	}
}

func TestCaptureContinuousGrantStillRetries(t *testing.T) {
	sink := newReceiver(t, "capture-secret", 1)
	f := newCaptureFixtureWithMode(t, "", sink)
	now := time.Now()
	f.w.now = func() time.Time { return now }
	if _, _, _, err := f.q.AdmitCapture(f.ctx, "capture-device", "continuous-retry", captureBodyFixture(), now); err != nil {
		t.Fatal(err)
	}
	if err := f.w.DeliverDue(f.ctx); err != nil {
		t.Fatal(err)
	}
	now = now.Add(2 * time.Minute)
	if err := f.w.DeliverDue(f.ctx); err != nil {
		t.Fatal(err)
	}
	if sink.attempts() != 2 {
		t.Fatal("continuous callback retry was lost")
	}
}

func markedCaptureBody(t *testing.T, fields map[string]any) json.RawMessage {
	t.Helper()
	var body map[string]json.RawMessage
	if err := json.Unmarshal(captureBodyFixture(), &body); err != nil {
		t.Fatal(err)
	}
	var capture map[string]any
	if err := json.Unmarshal(body["capture"], &capture); err != nil {
		t.Fatal(err)
	}
	for key, value := range fields {
		capture[key] = value
	}
	body["capture"], _ = json.Marshal(capture)
	result, err := json.Marshal(body)
	if err != nil {
		t.Fatal(err)
	}
	return result
}

func TestCaptureReplacementRejectsPersistentGrantModeConfusion(t *testing.T) {
	f := newCaptureFixture(t)
	legacy, err := f.q.CaptureScopes(f.ctx, "capture-device", time.Now())
	if err != nil || len(legacy) != 1 || legacy[0].GrantID != f.grant ||
		legacy[0].CaptureMode != "" || legacy[0].BudgetSpent != nil {
		t.Fatal("expected prior continuous scope", err)
	}
	if r := f.call(t, "DELETE", "/api/v1/admin/message-observations/grants/"+f.grant, "", f.token); r.Code != http.StatusOK {
		t.Fatal("legacy grant revoke failed", r.Code)
	}
	f.approval["captureMode"] = sqlite.CaptureSingleSnapshot
	f.approval["approvalRef"] = "isolated-bounded-replacement"
	approval, _ := json.Marshal(f.approval)
	response := f.call(t, "POST", "/api/v1/admin/message-observations/grants", string(approval), f.token)
	var replacement struct {
		ID    string `json:"grantId"`
		Mode  string `json:"captureMode"`
		Spent *bool  `json:"budgetSpent"`
	}
	if response.Code != http.StatusCreated || json.Unmarshal(response.Body.Bytes(), &replacement) != nil ||
		replacement.ID == "" || replacement.ID == f.grant || replacement.Mode != sqlite.CaptureSingleSnapshot ||
		replacement.Spent == nil || *replacement.Spent {
		t.Fatal("distinct bounded grant unavailable", response.Code)
	}
	submit := func(event string, raw json.RawMessage) (bool, *sqlite.CaptureAdmissionReceipt, error) {
		list := append([]byte("["), raw...)
		list = append(list, ']')
		handled, duplicate, conflict, receipt, err := f.s.HandleOrdinaryPassiveFrame(f.ctx, "capture-device", "", event, "synthetic-transport-digest", list)
		if !handled || conflict {
			t.Fatal("unexpected bounded route disposition", handled, conflict)
		}
		return duplicate, receipt, err
	}
	// A previously issued continuous scope has no bounded marker. Simulate
	// its payload format during the replacement, without relying on UI identity.
	for name, fields := range map[string]map[string]any{
		"prior-continuous-format": nil,
		"wrong-grant":             {"grantId": f.grant, "captureMode": sqlite.CaptureSingleSnapshot},
		"missing-mode":            {"grantId": replacement.ID},
		"missing-grant":           {"captureMode": sqlite.CaptureSingleSnapshot},
		"null-grant":              {"grantId": nil, "captureMode": sqlite.CaptureSingleSnapshot},
		"unknown-mode":            {"grantId": replacement.ID, "captureMode": "single_snapshot_v2"},
		"grant-alias-upper":       {"GrantID": replacement.ID, "captureMode": sqlite.CaptureSingleSnapshot},
		"grant-alias-title":       {"GrantId": replacement.ID, "captureMode": sqlite.CaptureSingleSnapshot},
		"mode-alias":              {"grantId": replacement.ID, "CaptureMode": sqlite.CaptureSingleSnapshot},
		"canonical-with-alias":    {"grantId": replacement.ID, "GrantId": replacement.ID, "captureMode": sqlite.CaptureSingleSnapshot, "CaptureMode": sqlite.CaptureSingleSnapshot},
	} {
		if duplicate, receipt, err := submit("invalid-"+name, markedCaptureBody(t, fields)); err == nil || receipt != nil || duplicate {
			t.Fatal("unbound observation accepted", name)
		}
	}
	current, err := f.q.CaptureScopes(f.ctx, "capture-device", time.Now())
	if err != nil || len(current) != 1 || current[0].BudgetSpent == nil || *current[0].BudgetSpent ||
		passiveCount(t, f.db, "d2_message_capture_observations_v1") != "0" {
		t.Fatal("invalid markers depleted the replacement grant", err)
	}
	raw := markedCaptureBody(t, map[string]any{"grantId": replacement.ID, "captureMode": sqlite.CaptureSingleSnapshot})
	for i := 0; i < 2; i++ {
		duplicate, receipt, err := submit("bound-event", raw)
		if err != nil || receipt == nil || duplicate != (i == 1) {
			t.Fatal("valid exact grant or idempotent duplicate rejected", err)
		}
	}
	if _, receipt, err := submit("second-event", raw); !errors.Is(err, sqlite.ErrCaptureApproval) || receipt != nil {
		t.Fatal("different event refilled a spent grant", err)
	}
	for range 2 {
		if err := f.w.DeliverDue(f.ctx); err != nil {
			t.Fatal(err)
		}
	}
	if f.r.attempts() != 1 || passiveCount(t, f.db, "d2_message_capture_observations_v1") != "1" {
		t.Fatal("duplicate observation caused another callback")
	}
}
