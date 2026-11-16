package sqlite

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"regexp"
	"strings"
	"time"
)

const CapturePolicy = "incoming-text-snapshot-24h-v1"
const CaptureSingleSnapshot = "single_snapshot_v1"

type captureGrantMode string

func (mode *captureGrantMode) UnmarshalJSON(data []byte) error {
	var value string
	if err := json.Unmarshal(data, &value); err != nil || value != CaptureSingleSnapshot {
		return errors.New("unknown capture mode")
	}
	*mode = captureGrantMode(value)
	return nil
}

const captureConfigDDL = `CREATE TABLE d2_message_capture_config_v1(id INTEGER PRIMARY KEY CHECK(id=1),cohort_start INTEGER NOT NULL,policy TEXT NOT NULL)`
const captureGrantFields = `CREATE TABLE d2_message_capture_grants_v1(id TEXT PRIMARY KEY,target TEXT NOT NULL,realm TEXT NOT NULL,incarnation TEXT NOT NULL,robot TEXT NOT NULL,callback_id INTEGER NOT NULL,callback_version INTEGER NOT NULL,recipient TEXT NOT NULL,profile_id TEXT NOT NULL,profile_hash TEXT NOT NULL,app_version TEXT NOT NULL,room_type INTEGER NOT NULL,title TEXT NOT NULL,approved_at INTEGER NOT NULL,valid_until INTEGER NOT NULL,approval_ref TEXT NOT NULL,scope_kind TEXT NOT NULL CHECK(scope_kind='display_title_class'),allow_same_title INTEGER NOT NULL CHECK(allow_same_title=1),revoked INTEGER NOT NULL DEFAULT 0`
const captureGrantUnique = `,UNIQUE(target,approval_ref))`
const captureModeColumn = `capture_mode TEXT NOT NULL DEFAULT '' CHECK(capture_mode IN ('','` + CaptureSingleSnapshot + `'))`
const captureSpentColumn = `spent_event TEXT NOT NULL DEFAULT '' CHECK(spent_event='' OR capture_mode='` + CaptureSingleSnapshot + `')`
const captureGrantLegacyDDL = captureGrantFields + captureGrantUnique
const captureGrantDDL = captureGrantFields + ", " + captureModeColumn + ", " + captureSpentColumn + captureGrantUnique
const captureObservationDDL = `CREATE TABLE d2_message_capture_observations_v1(target TEXT NOT NULL,event_id TEXT NOT NULL,grant_id TEXT NOT NULL,digest TEXT NOT NULL,body TEXT NOT NULL,observed_at INTEGER NOT NULL,received_at INTEGER NOT NULL,body_expires INTEGER NOT NULL,message_count INTEGER NOT NULL,data_state TEXT NOT NULL,delivery_state TEXT NOT NULL,policy_version INTEGER NOT NULL,permit INTEGER NOT NULL DEFAULT 0,permit_version INTEGER NOT NULL DEFAULT 0,http_status INTEGER NOT NULL DEFAULT 0,next_attempt INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(target,event_id),FOREIGN KEY(grant_id) REFERENCES d2_message_capture_grants_v1(id))`

var ErrCaptureDisabled = errors.New("MESSAGE_OBSERVATION_DISABLED")
var ErrCaptureApproval = errors.New("MESSAGE_OBSERVATION_SCOPE_APPROVAL_REQUIRED")
var captureToken = regexp.MustCompile(`^[A-Za-z0-9_.:-]{1,128}$`)
var captureHash = regexp.MustCompile(`^[a-f0-9]{64}$`)

// A partially migrated schema is never interpreted as unbounded capture.
func captureSchemaVersionTx(ctx context.Context, tx *sql.Tx, runtimeDDL string) (int, error) {
	var n int
	if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE name GLOB 'd2_message_capture_*' OR (tbl_name GLOB 'd2_message_capture_*' AND sql IS NOT NULL)`).Scan(&n); err != nil {
		return 0, err
	}
	if runtimeDDL == d2RuntimeSchema && n == 0 {
		return 0, nil
	}
	version, grant := 2, captureGrantDDL
	if runtimeDDL == d2RuntimeLegacyCaptureSchema {
		version, grant = 1, captureGrantLegacyDDL
	} else if runtimeDDL != d2RuntimeCaptureSchema {
		return 0, errors.New("unsupported D2 runtime metadata schema")
	}
	if n != 3 {
		return 0, errors.New("missing or unexpected capture schema objects")
	}
	for _, ddl := range []string{captureConfigDDL, grant, captureObservationDDL} {
		name := strings.Split(strings.Fields(ddl)[2], "(")[0]
		var got string
		if err := tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_schema WHERE type='table' AND name=?`, name).Scan(&got); err != nil {
			return 0, err
		}
		if got != ddl {
			return 0, errors.New("unknown capture schema")
		}
	}
	return version, nil
}

// Optional clock is an assembly/test dependency; no HTTP or CLI input can set it.
func (q *QueryRetention) ConfigureCapture(ctx context.Context, enabled bool, policy string, clock ...time.Time) error {
	if len(clock) > 1 {
		return errors.New("invalid capture assembly clock")
	}
	now := time.Now().UTC()
	if len(clock) == 1 {
		now = clock[0]
		if now.IsZero() {
			return errors.New("invalid capture assembly clock")
		}
	}
	if enabled && policy != CapturePolicy {
		return errors.New("explicit incoming-text-snapshot-24h-v1 policy required")
	}
	e := q.transaction(ctx, func(tx *sql.Tx) error {
		var runtimeDDL string
		runtimeErr := tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_schema WHERE type='table' AND name='d2_runtime_v1'`).Scan(&runtimeDDL)
		if errors.Is(runtimeErr, sql.ErrNoRows) && !enabled {
			_, err := captureSchemaVersionTx(ctx, tx, d2RuntimeSchema)
			return err
		}
		if runtimeErr != nil {
			return runtimeErr
		}
		version, err := captureSchemaVersionTx(ctx, tx, runtimeDDL)
		if err != nil {
			return err
		}
		if version == 0 {
			if !enabled {
				return nil
			}
			for _, ddl := range []string{captureConfigDDL, captureGrantDDL, captureObservationDDL} {
				if _, err = tx.ExecContext(ctx, ddl); err != nil {
					return err
				}
			}
		} else if version == 1 {
			for _, column := range []string{captureModeColumn, captureSpentColumn} {
				if _, err = tx.ExecContext(ctx, "ALTER TABLE d2_message_capture_grants_v1 ADD COLUMN "+column); err != nil {
					return err
				}
			}
		}
		if version < 2 {
			var objects int
			if e := tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE tbl_name='d2_runtime_v1' AND sql IS NOT NULL`).Scan(&objects); e != nil {
				return e
			}
			if objects != 1 {
				return errors.New("unknown runtime attached objects")
			}
			rows, e := tx.QueryContext(ctx, `SELECT name FROM sqlite_schema WHERE type='table'`)
			if e != nil {
				return e
			}
			var names []string
			for rows.Next() {
				var name string
				if e = rows.Scan(&name); e != nil {
					rows.Close()
					return e
				}
				names = append(names, name)
			}
			e = rows.Err()
			rows.Close()
			if e != nil {
				return e
			}
			for _, name := range names {
				var refs int
				if e = tx.QueryRowContext(ctx, `SELECT count(*) FROM pragma_foreign_key_list(?) WHERE "table"='d2_runtime_v1'`, name).Scan(&refs); e != nil {
					return e
				}
				if refs != 0 {
					return errors.New("capture fence refuses incoming runtime foreign keys")
				}
			}
			for _, statement := range []string{`CREATE TEMP TABLE capture_runtime_copy AS SELECT * FROM d2_runtime_v1`, `DROP TABLE d2_runtime_v1`, d2RuntimeCaptureSchema, `INSERT INTO d2_runtime_v1(id,cohort_start,digest_key) SELECT id,cohort_start,digest_key FROM capture_runtime_copy`, `DROP TABLE capture_runtime_copy`} {
				if _, e = tx.ExecContext(ctx, statement); e != nil {
					return e
				}
			}
		}
		if _, err := captureSchemaVersionTx(ctx, tx, d2RuntimeCaptureSchema); err != nil {
			return err
		}
		if version == 0 {
			if _, e := tx.ExecContext(ctx, `INSERT INTO d2_message_capture_config_v1(id,cohort_start,policy)VALUES(1,?,?)`, now.UnixMilli(), CapturePolicy); e != nil {
				return e
			}
		}
		var current string
		if e := tx.QueryRowContext(ctx, `SELECT policy FROM d2_message_capture_config_v1 WHERE id=1`).Scan(&current); e != nil {
			return e
		}
		if current != CapturePolicy {
			return errors.New("unknown capture policy")
		}
		if !enabled {
			if _, e := tx.ExecContext(ctx, `UPDATE d2_message_capture_grants_v1 SET revoked=1,title=''`); e != nil {
				return e
			}
			if _, e := tx.ExecContext(ctx, `UPDATE d2_message_capture_observations_v1 SET body='',data_state='revoked',delivery_state=CASE WHEN delivery_state='delivered' THEN delivery_state ELSE 'suppressed' END`); e != nil {
				return e
			}
		}
		return nil
	})
	if e == nil {
		q.captureEnabled = enabled
	}
	return e
}

type CaptureGrantRequest struct {
	CaptureMode    captureGrantMode `json:"captureMode,omitempty"`
	ScopeKind      string           `json:"scopeKind"`
	AllowSameTitle bool             `json:"allowSameTitleRooms"`
	Target         string           `json:"target"`
	Policy         string           `json:"policy"`
	Allow          bool             `json:"allowVisibleSnapshots"`
	ApprovalRef    string           `json:"approvalRef"`
	ValidUntil     int64            `json:"validUntil"`
	ExpectedOwner  struct {
		Realm       string `json:"realm"`
		Incarnation string `json:"incarnation"`
		Robot       string `json:"robotId"`
	} `json:"expectedOwner"`
	ExpectedCallback struct {
		ID      int64 `json:"id"`
		Version int64 `json:"version"`
	} `json:"expectedCallback"`
	ProfileID   string `json:"profileId"`
	ProfileHash string `json:"profileHash"`
	AppVersion  string `json:"appVersion"`
	RoomType    int    `json:"roomType"`
	Title       string `json:"title"`
}

func (q *QueryRetention) CreateCaptureGrant(ctx context.Context, r CaptureGrantRequest, actor string, now time.Time) (id string, err error) {
	if !q.captureEnabled {
		return "", ErrCaptureDisabled
	}
	if r.CaptureMode != "" && r.CaptureMode != CaptureSingleSnapshot {
		return "", errors.New("unknown capture mode")
	}
	if !r.AllowSameTitle || r.ScopeKind != "display_title_class" || !r.Allow || r.Policy != CapturePolicy || !captureToken.MatchString(r.ProfileID) || !captureHash.MatchString(r.ProfileHash) || r.AppVersion == "" || len(r.AppVersion) > 128 || r.Target == "" || len(r.Target) > 256 || strings.TrimSpace(r.Title) == "" || len(r.Title) > 1024 || r.RoomType < 1 || r.RoomType > 4 || !captureToken.MatchString(r.ApprovalRef) || r.ValidUntil <= now.UnixMilli() || r.ValidUntil > now.Add(24*time.Hour).UnixMilli() || actor == "" {
		return "", errors.New("invalid explicit capture approval")
	}
	random := make([]byte, 16)
	if _, err = rand.Read(random); err != nil {
		return
	}
	id = hex.EncodeToString(random)
	err = q.transaction(ctx, func(tx *sql.Tx) error {
		cfg, e := q.configTx(ctx, tx)
		if e != nil {
			return e
		}
		if !cfg.Enabled {
			return ErrCaptureDisabled
		}
		owner, ok, e := q.db.CurrentPairingOwnerTx(ctx, tx, r.Target)
		if e != nil {
			return e
		}
		if !ok || owner.RobotID == "" || owner.Realm != r.ExpectedOwner.Realm || owner.Incarnation != r.ExpectedOwner.Incarnation || owner.RobotID != r.ExpectedOwner.Robot {
			return ErrCaptureApproval
		}
		var cid, ver int64
		var url string
		if e = tx.QueryRowContext(ctx, `SELECT id,updated_ms,callback_url FROM openapi_callbacks WHERE robot_id=? AND type=11`, owner.RobotID).Scan(&cid, &ver, &url); e != nil {
			return ErrCaptureApproval
		}
		if cid != r.ExpectedCallback.ID || ver != r.ExpectedCallback.Version || url == "" || len(url) > 2048 {
			return ErrCaptureApproval
		}
		if e = q.sweepCaptureTx(ctx, tx, now); e != nil {
			return e
		}
		var totalGrants int
		var grantBytes int64
		if e = tx.QueryRowContext(ctx, `SELECT count(*),COALESCE(sum(length(CAST(title AS BLOB))+length(profile_id)+length(app_version)+length(recipient)+1024),0) FROM d2_message_capture_grants_v1`).Scan(&totalGrants, &grantBytes); e != nil {
			return e
		}
		if totalGrants >= q.options.MaxRows || grantBytes+int64(len(r.Title)+len(r.ProfileID)+len(r.AppVersion)+len(url)+1024) > q.options.MaxBytes {
			return ErrQueryRetentionFull
		}
		var overlaps int
		if e = tx.QueryRowContext(ctx, `SELECT count(*) FROM d2_message_capture_grants_v1 WHERE target=? AND revoked=0 AND valid_until>? AND profile_id=? AND profile_hash=? AND app_version=? AND room_type=? AND title=?`, r.Target, now.UnixMilli(), r.ProfileID, r.ProfileHash, r.AppVersion, r.RoomType, r.Title).Scan(&overlaps); e != nil {
			return e
		}
		if overlaps != 0 {
			return errors.New("capture scope already approved; inspect existing grant")
		}
		var n int
		if e = tx.QueryRowContext(ctx, `SELECT count(*) FROM d2_message_capture_grants_v1 WHERE target=? AND revoked=0`, r.Target).Scan(&n); e != nil {
			return e
		}
		if n >= 16 {
			return ErrQueryRetentionFull
		}
		if _, e = tx.ExecContext(ctx, `INSERT INTO d2_message_capture_grants_v1(id,target,realm,incarnation,robot,callback_id,callback_version,recipient,profile_id,profile_hash,app_version,room_type,title,approved_at,valid_until,approval_ref,scope_kind,allow_same_title,capture_mode)VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)`, id, r.Target, owner.Realm, owner.Incarnation, owner.RobotID, cid, ver, url, r.ProfileID, r.ProfileHash, r.AppVersion, r.RoomType, r.Title, now.UnixMilli(), r.ValidUntil, r.ApprovalRef, r.ScopeKind, r.AllowSameTitle, string(r.CaptureMode)); e != nil {
			return e
		}
		audit := map[string]any{"operation": "approve-visible-snapshot", "policy": CapturePolicy, "actorScope": "admin", "approvalRef": r.ApprovalRef}
		if r.CaptureMode == CaptureSingleSnapshot {
			audit["captureMode"] = CaptureSingleSnapshot
		}
		detail, _ := json.Marshal(audit)
		return q.db.InsertAudit(ctx, tx, "message_observation_grant", id, string(detail), now)
	})
	if err != nil {
		id = ""
	}
	return
}
func (q *QueryRetention) RevokeCaptureGrant(ctx context.Context, id string, now time.Time) error {
	if !q.captureEnabled {
		return ErrCaptureDisabled
	}
	return q.transaction(ctx, func(tx *sql.Tx) error {
		r, e := tx.ExecContext(ctx, `UPDATE d2_message_capture_grants_v1 SET revoked=1,title='' WHERE id=?`, id)
		if e != nil {
			return e
		}
		n, _ := r.RowsAffected()
		if n != 1 {
			return sql.ErrNoRows
		}
		if _, e = tx.ExecContext(ctx, `UPDATE d2_message_capture_observations_v1 SET body='',data_state='revoked',delivery_state=CASE WHEN delivery_state='delivered' THEN delivery_state ELSE 'suppressed' END WHERE grant_id=?`, id); e != nil {
			return e
		}
		return q.db.InsertAudit(ctx, tx, "message_observation_grant", id, `{"operation":"revoke","body":"erased"}`, now)
	})
}
func (q *QueryRetention) captureRouteTx(ctx context.Context, tx *sql.Tx, id string, now time.Time) (url string, err error) {
	if !q.captureEnabled {
		return "", nil
	}
	var target, realm, incarnation, robot string
	var cid, ver, until int64
	var revoked bool
	err = tx.QueryRowContext(ctx, `SELECT target,realm,incarnation,robot,callback_id,callback_version,recipient,valid_until,revoked FROM d2_message_capture_grants_v1 WHERE id=?`, id).Scan(&target, &realm, &incarnation, &robot, &cid, &ver, &url, &until, &revoked)
	if err != nil {
		return
	}
	if revoked || until <= now.UnixMilli() {
		return "", nil
	}
	owner, ok, e := q.db.CurrentPairingOwnerTx(ctx, tx, target)
	if e != nil {
		return "", e
	}
	if !ok || owner.Realm != realm || owner.Incarnation != incarnation || owner.RobotID != robot {
		return "", nil
	}
	var n int
	err = tx.QueryRowContext(ctx, `SELECT count(*) FROM openapi_callbacks WHERE id=? AND updated_ms=? AND callback_url=? AND robot_id=? AND type=11`, cid, ver, url, robot).Scan(&n)
	if err != nil || n != 1 {
		return "", err
	}
	return
}

type captureHeader struct {
	ScopeKind   string          `json:"scopeKind"`
	Version     int             `json:"version"`
	Semantics   string          `json:"semantics"`
	ProfileID   string          `json:"profileId"`
	ProfileHash string          `json:"profileHash"`
	AppVersion  string          `json:"appVersion"`
	ObservedAt  int64           `json:"observedAt"`
	GrantID     json.RawMessage `json:"grantId,omitempty"`
	CaptureMode json.RawMessage `json:"captureMode,omitempty"`
}
type capturedText struct {
	Sender   *int     `json:"sender"`
	TextType int      `json:"textType"`
	Names    []string `json:"nameList"`
	Items    []struct {
		Feature *int   `json:"feature"`
		Text    string `json:"text"`
	} `json:"itemMessageList"`
}
type captureBody struct {
	Type         int            `json:"type"`
	RoomType     int            `json:"roomType"`
	Titles       []string       `json:"titleList"`
	Messages     []capturedText `json:"messageList"`
	Capture      captureHeader  `json:"capture"`
	boundedGrant string
}

func parseCaptureBody(raw json.RawMessage, now time.Time) (v captureBody, canonical []byte, err error) {
	if err = Validate514RawReceiptJSON(raw); err != nil {
		return v, nil, errors.New("MESSAGE_OBSERVATION_INVALID_JSON")
	}
	d := json.NewDecoder(strings.NewReader(string(raw)))
	d.DisallowUnknownFields()
	if err = d.Decode(&v); err != nil {
		return v, nil, errors.New("MESSAGE_OBSERVATION_INVALID_SHAPE")
	}
	c := v.Capture
	if c.GrantID != nil || c.CaptureMode != nil {
		// encoding/json accepts case aliases for struct fields. Only the
		// canonical new marker names may acquire a bounded grant.
		var original struct {
			Capture map[string]json.RawMessage `json:"capture"`
		}
		if json.Unmarshal(raw, &original) != nil || original.Capture["grantId"] == nil || original.Capture["captureMode"] == nil {
			return v, nil, errors.New("MESSAGE_OBSERVATION_INVALID_CAPTURE_MODE")
		}
		for key := range original.Capture {
			if (key != "grantId" && strings.EqualFold(key, "grantId")) ||
				(key != "captureMode" && strings.EqualFold(key, "captureMode")) {
				return v, nil, errors.New("MESSAGE_OBSERVATION_INVALID_CAPTURE_MODE")
			}
		}
		var mode string
		if json.Unmarshal(c.GrantID, &v.boundedGrant) != nil || json.Unmarshal(c.CaptureMode, &mode) != nil ||
			!captureScopeNonce.MatchString(v.boundedGrant) || mode != CaptureSingleSnapshot {
			return v, nil, errors.New("MESSAGE_OBSERVATION_INVALID_CAPTURE_MODE")
		}
	}
	if v.Type != 101 || v.RoomType < 1 || v.RoomType > 4 || len(v.Titles) != 1 || strings.TrimSpace(v.Titles[0]) == "" || len(v.Titles[0]) > 1024 || len(v.Messages) < 1 || len(v.Messages) > 100 || c.Version != 1 || c.ScopeKind != "display_title_class" || c.Semantics != "visible_incoming_text_snapshot" || !captureToken.MatchString(c.ProfileID) || !captureHash.MatchString(c.ProfileHash) || c.AppVersion == "" || len(c.AppVersion) > 128 || c.ObservedAt < now.Add(-5*time.Minute).UnixMilli() || c.ObservedAt > now.Add(30*time.Second).UnixMilli() {
		return v, nil, errors.New("MESSAGE_OBSERVATION_INVALID_SCOPE")
	}
	for _, m := range v.Messages {
		if m.Sender == nil || *m.Sender != 0 || m.TextType != 1 || len(m.Names) < 1 || len(m.Names) > 16 || len(m.Items) < 1 || len(m.Items) > 17 {
			return v, nil, errors.New("MESSAGE_OBSERVATION_NOT_INCOMING_TEXT")
		}
		for _, name := range m.Names {
			if strings.TrimSpace(name) == "" || len(name) > 4096 {
				return v, nil, errors.New("MESSAGE_OBSERVATION_INVALID_NAME")
			}
		}
		for i, item := range m.Items {
			want := 0
			if i == len(m.Items)-1 {
				want = 2
			}
			if item.Feature == nil || *item.Feature != want || strings.TrimSpace(item.Text) == "" || len(item.Text) > 32768 {
				return v, nil, errors.New("MESSAGE_OBSERVATION_INVALID_TEXT_ITEM")
			}
		}
	}
	canonical, err = json.Marshal(v)
	return
}

// CaptureAdmissionReceipt is the durable admission identity a capturing
// session may be told about (C1 capture_receipt_v1). It carries identity and
// digest only: never title, name or any snapshot text. Per contract v1.1 §8
// PayloadDigest is the RECEIPT digest (pure SHA256 formula below), decoupled
// from the stored observation digest; it is empty when the retained body is
// already cleared and the marker therefore omits the field.
type CaptureAdmissionReceipt struct {
	EventID       string
	PayloadDigest string
	DataState     string
}

// CaptureReceiptDigest is the C1 v1.1 §8 / v1.2 §9-F01 receipt digest: pure
// hex(SHA256("incoming-text-snapshot-v1:"+body)) over the RAW decrypted body
// byte string (admission: the current GCM-decrypted item bytes; probe: the
// stored body string as-is). Computed on the fly in the marker/probe paths
// ONLY; never persisted, never gates admission, and never fed a re-marshaled
// or re-ordered serialization — struct re-marshal differences (array wrapper,
// key order, HTML escaping) would make the value permanently unequal. It does
// not touch options.Digest or the stored observation digest (keyed/HMAC in
// runtime assembly). Client sides recompute it over their own pre-encryption
// bytes; protocol/fixtures/capture-receipt-golden.json is the shared
// cross-end vector (contract v1.2 §9 F01).
func CaptureReceiptDigest(body []byte) string {
	sum := sha256.Sum256(append([]byte("incoming-text-snapshot-v1:"), body...))
	return hex.EncodeToString(sum[:])
}

func (q *QueryRetention) AdmitCapture(ctx context.Context, target, event string, raw json.RawMessage, now time.Time) (duplicate, conflict bool, receipt *CaptureAdmissionReceipt, err error) {
	if !q.captureEnabled {
		return false, false, nil, ErrCaptureDisabled
	}
	if target == "" || event == "" || len(target) > 256 || !captureToken.MatchString(event) {
		return false, false, nil, ErrCaptureApproval
	}
	if e := q.Sweep(ctx, now); e != nil {
		return false, false, nil, e
	}
	// Validation (and field extraction) still parses the raw bytes, but the
	// stored body is the RAW decrypted item byte string itself (contract v1.3
	// §10.1/F08): no canonical json.Marshal re-ordering is persisted anymore.
	// The canonical form is used only transiently inside parseCaptureBody for
	// schema validation; storage digest, stored body, admission receipt digest
	// and the probe all share the same raw-byte basis from here on.
	v, _, e := parseCaptureBody(raw, now)
	if e != nil {
		return false, false, nil, e
	}
	if len(raw) > q.options.MaxBodyBytes {
		return false, false, nil, ErrQueryRetentionFull
	}
	// Receipt digest over the RAW decrypted inbound bytes exactly as received
	// (contract v1.2 §9 F01): admission and conflict markers hash the current
	// GCM-decrypted body byte string; json.Marshal re-ordering is forbidden on
	// this path. A duplicate resends the same bytes, so its marker re-derives
	// the same value.
	receiptDigest := CaptureReceiptDigest(raw)
	err = q.transaction(ctx, func(tx *sql.Tx) error {
		receipt = nil
		if e := q.sweepCaptureTx(ctx, tx, now); e != nil {
			return e
		}
		cfg, e := q.configTx(ctx, tx)
		if e != nil {
			return e
		}
		if !cfg.Enabled {
			return ErrCaptureDisabled
		}
		expected, ok := PairingOwnerFromContext(ctx)
		if !ok || expected.DeviceID != target || expected.RobotID == "" {
			return ErrCaptureApproval
		}
		current, found, e := q.db.CurrentPairingOwnerTx(ctx, tx, target)
		if e != nil {
			return e
		}
		if !found || current != expected {
			return ErrCaptureApproval
		}
		// Stored digest formula unchanged, but taken over the STORED string,
		// which since v1.3 §10.1 is the raw decrypted byte string itself.
		digest, e := q.options.Digest(append([]byte("incoming-text-snapshot-v1:"), raw...))
		if e != nil {
			return e
		}
		var old, oldState, oldRealm, oldIncarnation, oldRobot string
		e = tx.QueryRowContext(ctx, `SELECT o.digest,o.data_state,g.realm,g.incarnation,g.robot FROM d2_message_capture_observations_v1 o JOIN d2_message_capture_grants_v1 g ON g.id=o.grant_id WHERE o.target=? AND o.event_id=?`, target, event).Scan(&old, &oldState, &oldRealm, &oldIncarnation, &oldRobot)
		if e == nil {
			if oldRealm != expected.Realm || oldIncarnation != expected.Incarnation || oldRobot != expected.RobotID {
				return ErrCaptureApproval
			}
			duplicate = true
			receipt = &CaptureAdmissionReceipt{EventID: event, PayloadDigest: receiptDigest, DataState: oldState}
			if old != digest {
				conflict = true
				receipt = &CaptureAdmissionReceipt{EventID: event, PayloadDigest: receiptDigest, DataState: "conflict"}
				_, e = tx.ExecContext(ctx, `UPDATE d2_message_capture_observations_v1 SET body='',data_state='conflict',delivery_state=CASE WHEN delivery_state='delivered' THEN delivery_state ELSE 'suppressed' END WHERE target=? AND event_id=?`, target, event)
				return e
			}
			return nil
		}
		if !errors.Is(e, sql.ErrNoRows) {
			return e
		}
		var grant, mode, spentEvent string
		var until int64
		wantMode := ""
		if v.boundedGrant != "" {
			wantMode = CaptureSingleSnapshot
		}
		rows, e := tx.QueryContext(ctx, `SELECT id,valid_until,capture_mode,spent_event FROM d2_message_capture_grants_v1 WHERE target=? AND realm=? AND incarnation=? AND robot=? AND profile_id=? AND profile_hash=? AND app_version=? AND room_type=? AND title=? AND revoked=0 AND valid_until>? AND approved_at<=? AND valid_until>? AND capture_mode=? AND (?='' OR id=?)`, target, expected.Realm, expected.Incarnation, expected.RobotID, v.Capture.ProfileID, v.Capture.ProfileHash, v.Capture.AppVersion, v.RoomType, v.Titles[0], now.UnixMilli(), v.Capture.ObservedAt, v.Capture.ObservedAt, wantMode, v.boundedGrant, v.boundedGrant)
		if e != nil {
			return e
		}
		n := 0
		for rows.Next() {
			n++
			if e = rows.Scan(&grant, &until, &mode, &spentEvent); e != nil {
				rows.Close()
				return e
			}
		}
		e = rows.Err()
		rows.Close()
		if e != nil {
			return e
		}
		if n != 1 || (mode == CaptureSingleSnapshot && spentEvent != "") {
			return ErrCaptureApproval
		}
		url, e := q.captureRouteTx(ctx, tx, grant, now)
		if e != nil {
			return e
		}
		if url == "" {
			return ErrCaptureApproval
		}
		var cohort int64
		if e = tx.QueryRowContext(ctx, `SELECT cohort_start FROM d2_message_capture_config_v1 WHERE id=1`).Scan(&cohort); e != nil {
			return e
		}
		if v.Capture.ObservedAt < cohort {
			return ErrCaptureApproval
		}
		var count, deviceCount int
		var total, deviceTotal int64
		if e = tx.QueryRowContext(ctx, `SELECT count(*),COALESCE(sum(length(CAST(body AS BLOB))+length(target)+length(event_id)+length(digest)+512),0),COALESCE(sum(CASE WHEN target=? THEN 1 ELSE 0 END),0),COALESCE(sum(CASE WHEN target=? THEN length(CAST(body AS BLOB))+length(target)+length(event_id)+length(digest)+512 ELSE 0 END),0) FROM d2_message_capture_observations_v1`, target, target).Scan(&count, &total, &deviceCount, &deviceTotal); e != nil {
			return e
		}
		var pr, pdr int
		var pb, pdb int64
		if e = tx.QueryRowContext(ctx, `SELECT count(*),COALESCE(sum(length(CAST(body AS BLOB))+length(digest)+length(command_id)+length(target)+256),0),COALESCE(sum(CASE WHEN target=? THEN 1 ELSE 0 END),0),COALESCE(sum(CASE WHEN target=? THEN length(CAST(body AS BLOB))+length(digest)+length(command_id)+length(target)+256 ELSE 0 END),0) FROM query_retention_v1`, target, target).Scan(&pr, &pb, &pdr, &pdb); e != nil {
			return e
		}
		count += pr
		total += pb
		deviceCount += pdr
		deviceTotal += pdb
		if mr, mb, mdr, mdb, e := q.multiBudgetTx(ctx, tx, target); e != nil {
			return e
		} else {
			count += mr
			total += mb
			deviceCount += mdr
			deviceTotal += mdb
		}
		size := int64(len(raw) + len(target) + len(event) + len(digest) + 512)
		if count >= q.options.MaxRows || deviceCount >= q.options.MaxDeviceRows || total+size > q.options.MaxBytes || deviceTotal+size > q.options.MaxDeviceBytes {
			return ErrQueryRetentionFull
		}
		// Observations are not command completions: explicit capture policy caps body at24h.
		expires := now.Add(24 * time.Hour).UnixMilli()
		if until < expires {
			expires = until
		}
		if mode == CaptureSingleSnapshot {
			updated, e := tx.ExecContext(ctx, `UPDATE d2_message_capture_grants_v1 SET spent_event=? WHERE id=? AND capture_mode=? AND spent_event=''`, event, grant, CaptureSingleSnapshot)
			if e != nil {
				return e
			}
			if n, e := updated.RowsAffected(); e != nil || n != 1 {
				return ErrCaptureApproval
			}
		}
		_, e = tx.ExecContext(ctx, `INSERT INTO d2_message_capture_observations_v1(target,event_id,grant_id,digest,body,observed_at,received_at,body_expires,message_count,data_state,delivery_state,policy_version)VALUES(?,?,?,?,?,?,?,?,?,'observed','pending',?)`, target, event, grant, digest, string(raw), v.Capture.ObservedAt, now.UnixMilli(), expires, len(v.Messages), cfg.Version)
		if e == nil {
			receipt = &CaptureAdmissionReceipt{EventID: event, PayloadDigest: receiptDigest, DataState: "observed"}
		}
		return e
	})
	if err != nil {
		receipt = nil
	}
	return
}

// CaptureReceiptProbe answers the C1 capture_receipt_v1 reconnect
// reconciliation probe. It is deliberately SELECT-only: no sweep, no TTL or
// permission change, no new dedup row, and no dependence on the stored
// observation digest (contract v1.1 §8: the receipt digest is recomputed from
// the retained body with the pure formula). A missing (target,event_id) stays
// silent (unknown). Both current authenticated owner and original grant owner
// must match, including realm/incarnation/robot, even after body cleanup. A
// present body requires the probe digest to equal the
// recomputed receipt digest before any answer; when the retained body was
// already cleared by revocation/expiry/conflict cleanup the digest comparison
// is skipped, the marker still proves the durable admission happened with the
// row's actual data_state, and its receipt digest is empty (field omitted).
func (q *QueryRetention) CaptureReceiptProbe(ctx context.Context, target, event, digest string) (bool, *CaptureAdmissionReceipt, error) {
	if q.poisoned.Load() || target == "" || len(target) > 256 || !captureToken.MatchString(event) || !captureHash.MatchString(digest) {
		return false, nil, nil
	}
	tx, err := q.db.sql.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return false, nil, err
	}
	defer tx.Rollback()
	var exists int
	if err = tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE name='d2_message_capture_observations_v1' AND type='table'`).Scan(&exists); err != nil {
		return false, nil, err
	}
	if exists == 0 {
		return false, nil, nil
	}
	// A device identifier is not a pairing identity. Even a freshly authenticated
	// replacement session cannot reconcile an observation from another owner.
	expected, ok := PairingOwnerFromContext(ctx)
	if !ok || expected.DeviceID != target || expected.RobotID == "" {
		return false, nil, nil
	}
	current, found, e := q.db.CurrentPairingOwnerTx(ctx, tx, target)
	if e != nil {
		return false, nil, e
	}
	if !found || current != expected {
		return false, nil, nil
	}
	var dataState, body, realm, incarnation, robot string
	err = tx.QueryRowContext(ctx, `SELECT o.data_state,o.body,g.realm,g.incarnation,g.robot FROM d2_message_capture_observations_v1 o JOIN d2_message_capture_grants_v1 g ON g.id=o.grant_id WHERE o.target=? AND o.event_id=?`, target, event).Scan(&dataState, &body, &realm, &incarnation, &robot)
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil, nil
	}
	if err != nil {
		return false, nil, err
	}
	if realm != expected.Realm || incarnation != expected.Incarnation || robot != expected.RobotID {
		return false, nil, nil
	}
	if body == "" {
		return true, &CaptureAdmissionReceipt{EventID: event, PayloadDigest: "", DataState: dataState}, nil
	}
	receipt := CaptureReceiptDigest([]byte(body))
	if receipt != digest {
		return false, nil, nil
	}
	return true, &CaptureAdmissionReceipt{EventID: event, PayloadDigest: receipt, DataState: dataState}, nil
}
func (q *QueryRetention) sweepCaptureTx(ctx context.Context, tx *sql.Tx, now time.Time) error {
	var exists int
	if e := tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE name='d2_message_capture_config_v1'`).Scan(&exists); e != nil {
		return e
	}
	if exists == 0 {
		return nil
	}
	cfg, e := q.configTx(ctx, tx)
	if e != nil {
		return e
	}
	if !cfg.Enabled {
		if e = q.disableCaptureTx(ctx, tx); e != nil {
			return e
		}
	}
	if _, e = tx.ExecContext(ctx, `UPDATE d2_message_capture_observations_v1 SET body='',data_state=CASE WHEN data_state='conflict' THEN data_state ELSE 'expired' END,delivery_state=CASE WHEN delivery_state='delivered' THEN delivery_state ELSE 'expired' END WHERE body_expires<=?`, now.UnixMilli()); e != nil {
		return e
	}
	if _, e = tx.ExecContext(ctx, `UPDATE d2_message_capture_observations_v1 SET body='',data_state='revoked',delivery_state=CASE WHEN delivery_state='delivered' THEN delivery_state ELSE 'suppressed' END WHERE policy_version<? OR ?=0`, cfg.LastDisabledVersion, cfg.Enabled && q.captureEnabled); e != nil {
		return e
	}
	rows, e := tx.QueryContext(ctx, `SELECT id FROM d2_message_capture_grants_v1 WHERE revoked=0`)
	if e != nil {
		return e
	}
	var ids []string
	for rows.Next() {
		var id string
		if e = rows.Scan(&id); e != nil {
			rows.Close()
			return e
		}
		ids = append(ids, id)
	}
	e = rows.Err()
	rows.Close()
	if e != nil {
		return e
	}
	for _, id := range ids {
		url, e := q.captureRouteTx(ctx, tx, id, now)
		if e != nil {
			return e
		}
		if url == "" {
			if _, e = tx.ExecContext(ctx, `UPDATE d2_message_capture_grants_v1 SET revoked=1,title='' WHERE id=?`, id); e != nil {
				return e
			}
			if _, e = tx.ExecContext(ctx, `UPDATE d2_message_capture_observations_v1 SET body='',data_state='revoked',delivery_state=CASE WHEN delivery_state='delivered' THEN delivery_state ELSE 'suppressed' END WHERE grant_id=?`, id); e != nil {
				return e
			}
		}
	}
	// Bounded event tombstones prevent replay within the authenticated observation window.
	if _, e = tx.ExecContext(ctx, `DELETE FROM d2_message_capture_observations_v1 WHERE received_at<?`, now.Add(-7*24*time.Hour).UnixMilli()); e != nil {
		return e
	}
	if _, e = tx.ExecContext(ctx, `UPDATE d2_message_capture_grants_v1 SET revoked=1,title='' WHERE valid_until<=?`, now.UnixMilli()); e != nil {
		return e
	}
	_, e = tx.ExecContext(ctx, `DELETE FROM d2_message_capture_grants_v1 WHERE revoked=1 AND valid_until<? AND NOT EXISTS(SELECT 1 FROM d2_message_capture_observations_v1 o WHERE o.grant_id=d2_message_capture_grants_v1.id)`, now.Add(-7*24*time.Hour).UnixMilli())
	return e
}

type CaptureObservation struct {
	EventID       string          `json:"eventId"`
	DeviceID      string          `json:"deviceId"`
	ObservedAt    int64           `json:"observedAt"`
	ReceivedAt    int64           `json:"receivedAt"`
	MessageCount  int             `json:"messageCount"`
	DataState     string          `json:"dataState"`
	DeliveryState string          `json:"deliveryState"`
	BodyExpires   int64           `json:"bodyExpires"`
	BodyAvailable bool            `json:"bodyAvailable"`
	ProfileID     string          `json:"profileId"`
	AppVersion    string          `json:"appVersion"`
	Body          json.RawMessage `json:"body,omitempty"`
}
type CapturePage struct {
	Target      string               `json:"target"`
	Enabled     bool                 `json:"enabled"`
	PolicyState string               `json:"policyState"`
	Semantics   string               `json:"snapshotSemantics"`
	Items       []CaptureObservation `json:"items"`
	Next        *int                 `json:"nextOffset"`
}

func (q *QueryRetention) CaptureObservations(ctx context.Context, target, event string, offset, limit int, now time.Time) (page CapturePage, err error) {
	page = CapturePage{Target: target, PolicyState: "disabled", Semantics: "visible_incoming_text_not_new_message", Items: []CaptureObservation{}}
	if target == "" || len(target) > 256 || len(event) > 256 || offset < 0 || limit < 1 || limit > 100 {
		return page, errors.New("invalid observation query")
	}
	err = q.transaction(ctx, func(tx *sql.Tx) error {
		var exists int
		if e := tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE name='d2_message_capture_config_v1'`).Scan(&exists); e != nil {
			return e
		}
		if exists == 0 {
			return nil
		}
		if e := q.sweepCaptureTx(ctx, tx, now); e != nil {
			return e
		}
		cfg, e := q.configTx(ctx, tx)
		if e != nil {
			return e
		}
		page.Enabled = q.captureEnabled && cfg.Enabled
		if page.Enabled {
			page.PolicyState = "approval_required"
			rows, e := tx.QueryContext(ctx, `SELECT id FROM d2_message_capture_grants_v1 WHERE target=? AND revoked=0 AND valid_until>?`, target, now.UnixMilli())
			if e != nil {
				return e
			}
			var ids []string
			for rows.Next() {
				var id string
				if e = rows.Scan(&id); e != nil {
					rows.Close()
					return e
				}
				ids = append(ids, id)
			}
			e = rows.Err()
			rows.Close()
			if e != nil {
				return e
			}
			for _, id := range ids {
				url, e := q.captureRouteTx(ctx, tx, id, now)
				if e != nil {
					return e
				}
				if url != "" {
					page.PolicyState = "ready"
					break
				}
			}
		}
		sqlText := `SELECT o.event_id,o.target,o.observed_at,o.received_at,o.message_count,o.data_state,o.delivery_state,o.body_expires,g.profile_id,g.app_version,o.body FROM d2_message_capture_observations_v1 o JOIN d2_message_capture_grants_v1 g ON g.id=o.grant_id WHERE o.target=?`
		args := []any{target}
		if event != "" {
			sqlText += ` AND o.event_id=?`
			args = append(args, event)
		}
		sqlText += ` ORDER BY o.received_at DESC,o.event_id LIMIT ? OFFSET ?`
		args = append(args, limit+1, offset)
		rows, e := tx.QueryContext(ctx, sqlText, args...)
		if e != nil {
			return e
		}
		defer rows.Close()
		for rows.Next() {
			var v CaptureObservation
			var body string
			if e = rows.Scan(&v.EventID, &v.DeviceID, &v.ObservedAt, &v.ReceivedAt, &v.MessageCount, &v.DataState, &v.DeliveryState, &v.BodyExpires, &v.ProfileID, &v.AppVersion, &body); e != nil {
				return e
			}
			v.BodyAvailable = body != "" && v.DataState == "observed"
			if event != "" && v.BodyAvailable {
				v.Body = json.RawMessage(body)
			}
			page.Items = append(page.Items, v)
		}
		if e = rows.Err(); e != nil {
			return e
		}
		if len(page.Items) > limit {
			next := offset + limit
			page.Next = &next
			page.Items = page.Items[:limit]
		}
		return nil
	})
	return
}
func (q *QueryRetention) CaptureApprovalContext(ctx context.Context, target string, now time.Time) (out map[string]any, err error) {
	out = map[string]any{"target": target, "policy": CapturePolicy, "enabled": q.captureEnabled}
	if !q.captureEnabled {
		return out, nil
	}
	err = q.transaction(ctx, func(tx *sql.Tx) error {
		cfg, e := q.configTx(ctx, tx)
		if e != nil {
			return e
		}
		if !cfg.Enabled {
			out["enabled"] = false
			return nil
		}
		owner, ok, e := q.db.CurrentPairingOwnerTx(ctx, tx, target)
		if e != nil {
			return e
		}
		if !ok || owner.RobotID == "" {
			return ErrCaptureApproval
		}
		var id, version int64
		if e = tx.QueryRowContext(ctx, `SELECT id,updated_ms FROM openapi_callbacks WHERE robot_id=? AND type=11 AND callback_url<>''`, owner.RobotID).Scan(&id, &version); e != nil {
			return ErrCaptureApproval
		}
		out["expectedOwner"] = map[string]any{"realm": owner.Realm, "incarnation": owner.Incarnation, "robotId": owner.RobotID}
		out["expectedCallback"] = map[string]any{"id": id, "version": version}
		out["maxValidUntil"] = now.Add(24 * time.Hour).UnixMilli()
		out["supportedCaptureModes"] = []string{CaptureSingleSnapshot}
		return nil
	})
	return
}
func (q *QueryRetention) PendingCapture(ctx context.Context, now time.Time) (keys []struct{ Target, Event string }, err error) {
	if !q.captureEnabled {
		return nil, nil
	}
	err = q.transaction(ctx, func(tx *sql.Tx) error {
		if e := q.sweepCaptureTx(ctx, tx, now); e != nil {
			return e
		}
		rows, e := tx.QueryContext(ctx, `SELECT target,event_id FROM d2_message_capture_observations_v1 WHERE data_state='observed' AND delivery_state IN('pending','retry') AND next_attempt<=? ORDER BY received_at,event_id LIMIT 32`, now.UnixMilli())
		if e != nil {
			return e
		}
		defer rows.Close()
		for rows.Next() {
			var key struct{ Target, Event string }
			if e = rows.Scan(&key.Target, &key.Event); e != nil {
				return e
			}
			keys = append(keys, key)
		}
		return rows.Err()
	})
	return
}
func (q *QueryRetention) AcquireCapture(ctx context.Context, target, event string, now time.Time) (p QuerySendPermit, ok bool, err error) {
	if !q.captureEnabled {
		return
	}
	err = q.transaction(ctx, func(tx *sql.Tx) error {
		if e := q.sweepCaptureTx(ctx, tx, now); e != nil {
			return e
		}
		cfg, e := q.configTx(ctx, tx)
		if e != nil {
			return e
		}
		if !cfg.Enabled {
			return nil
		}
		var body, grant, state, data, mode, spentEvent string
		var sequence, next int64
		e = tx.QueryRowContext(ctx, `SELECT o.body,o.grant_id,o.delivery_state,o.data_state,o.permit,o.next_attempt,g.capture_mode,g.spent_event FROM d2_message_capture_observations_v1 o JOIN d2_message_capture_grants_v1 g ON g.id=o.grant_id WHERE o.target=? AND o.event_id=?`, target, event).Scan(&body, &grant, &state, &data, &sequence, &next, &mode, &spentEvent)
		// PendingCapture is a bounded hint, not a lease. Maintenance may purge
		// an expired tombstone after selection (including a suspended worker).
		// Missing work grants no permit and must not abort the remaining batch.
		if errors.Is(e, sql.ErrNoRows) {
			return nil
		}
		if e != nil {
			return e
		}
		if body == "" || data != "observed" || (state != "pending" && state != "retry") || next > now.UnixMilli() {
			return nil
		}
		single := mode == CaptureSingleSnapshot
		if single && (spentEvent != event || sequence != 0) {
			return nil
		}
		url, e := q.captureRouteTx(ctx, tx, grant, now)
		if e != nil {
			return e
		}
		if url == "" {
			return nil
		}
		_, e = tx.ExecContext(ctx, `UPDATE d2_message_capture_observations_v1 SET delivery_state='inflight',permit=permit+1,permit_version=? WHERE target=? AND event_id=?`, cfg.Version, target, event)
		if e != nil {
			return e
		}
		p = QuerySendPermit{CaptureEventID: event, CaptureSingleAttempt: single, Target: target, RecipientURL: url, Body: json.RawMessage(body), Version: cfg.Version, Sequence: sequence + 1}
		ok = true
		return nil
	})
	if err != nil {
		p = QuerySendPermit{}
		ok = false
	}
	return
}
func (q *QueryRetention) completeCapture(ctx context.Context, p QuerySendPermit, status int, retry bool, now, next time.Time) error {
	if status < 0 || status > 599 || next.Before(now) {
		return errors.New("invalid capture permit completion")
	}
	return q.transaction(ctx, func(tx *sql.Tx) error {
		var state, grant, mode string
		var seq, version, expiry int64
		if e := tx.QueryRowContext(ctx, `SELECT o.delivery_state,o.grant_id,o.permit,o.permit_version,o.body_expires,g.capture_mode FROM d2_message_capture_observations_v1 o JOIN d2_message_capture_grants_v1 g ON g.id=o.grant_id WHERE o.target=? AND o.event_id=?`, p.Target, p.CaptureEventID).Scan(&state, &grant, &seq, &version, &expiry, &mode); e != nil {
			return e
		}
		if state != "inflight" || seq != p.Sequence || version != p.Version {
			return errors.New("stale capture permit")
		}
		cfg, e := q.configTx(ctx, tx)
		if e != nil {
			return e
		}
		url, e := q.captureRouteTx(ctx, tx, grant, now)
		if e != nil {
			return e
		}
		state = "failed"
		if status >= 200 && status < 300 {
			state = "delivered"
		} else if url == "" || url != p.RecipientURL || !cfg.Enabled || cfg.LastDisabledVersion > p.Version {
			state = "suppressed"
		} else if mode == CaptureSingleSnapshot && status == 0 {
			state = "delivery_unknown"
		} else if mode != CaptureSingleSnapshot && retry && expiry > now.UnixMilli() {
			state = "retry"
		}
		if _, e = tx.ExecContext(ctx, `UPDATE d2_message_capture_observations_v1 SET delivery_state=?,http_status=?,next_attempt=? WHERE target=? AND event_id=?`, state, status, next.UnixMilli(), p.Target, p.CaptureEventID); e != nil {
			return e
		}
		return q.sweepCaptureTx(ctx, tx, now)
	})
}
func (q *QueryRetention) captureBudgetTx(ctx context.Context, tx *sql.Tx, target string) (rows int, total int64, deviceRows int, deviceBytes int64, err error) {
	var n int
	if err = tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE name='d2_message_capture_observations_v1'`).Scan(&n); err != nil || n == 0 {
		return
	}
	err = tx.QueryRowContext(ctx, `SELECT count(*),COALESCE(sum(length(CAST(body AS BLOB))+length(target)+length(event_id)+length(digest)+512),0),COALESCE(sum(CASE WHEN target=? THEN 1 ELSE 0 END),0),COALESCE(sum(CASE WHEN target=? THEN length(CAST(body AS BLOB))+length(target)+length(event_id)+length(digest)+512 ELSE 0 END),0) FROM d2_message_capture_observations_v1`, target, target).Scan(&rows, &total, &deviceRows, &deviceBytes)
	return
}
func (q *QueryRetention) disableCaptureTx(ctx context.Context, tx *sql.Tx) error {
	var n int
	if e := tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE name='d2_message_capture_config_v1'`).Scan(&n); e != nil {
		return e
	}
	if n == 0 {
		return nil
	}
	if _, e := tx.ExecContext(ctx, `UPDATE d2_message_capture_grants_v1 SET revoked=1,title='' WHERE revoked=0`); e != nil {
		return e
	}
	_, e := tx.ExecContext(ctx, `UPDATE d2_message_capture_observations_v1 SET body='',data_state='revoked',delivery_state=CASE WHEN delivery_state='delivered' THEN delivery_state ELSE 'suppressed' END WHERE body<>'' OR delivery_state IN('pending','retry','inflight')`)
	return e
}
func (q *QueryRetention) CaptureGrants(ctx context.Context, target string, now time.Time) (out []map[string]any, err error) {
	out = []map[string]any{}
	if target == "" || len(target) > 256 {
		return out, errors.New("invalid target")
	}
	err = q.transaction(ctx, func(tx *sql.Tx) error {
		var exists int
		if e := tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE name='d2_message_capture_config_v1'`).Scan(&exists); e != nil {
			return e
		}
		if exists == 0 {
			return nil
		}
		if e := q.sweepCaptureTx(ctx, tx, now); e != nil {
			return e
		}
		rows, e := tx.QueryContext(ctx, `SELECT id,profile_id,app_version,approved_at,valid_until,approval_ref,revoked,capture_mode,spent_event FROM d2_message_capture_grants_v1 WHERE target=? ORDER BY approved_at DESC,id LIMIT 1000`, target)
		if e != nil {
			return e
		}
		defer rows.Close()
		for rows.Next() {
			var id, profile, app, ref, mode, spentEvent string
			var approved, until int64
			var revoked bool
			if e = rows.Scan(&id, &profile, &app, &approved, &until, &ref, &revoked, &mode, &spentEvent); e != nil {
				return e
			}
			row := map[string]any{"grantId": id, "target": target, "profileId": profile, "appVersion": app, "approvalRef": ref, "approvedAt": approved, "validUntil": until, "revoked": revoked, "scopeKind": "display_title_class", "allowVisibleSnapshots": true, "allowSameTitleRooms": true}
			if mode == CaptureSingleSnapshot {
				row["captureMode"] = CaptureSingleSnapshot
				row["budgetSpent"] = spentEvent != ""
			}
			out = append(out, row)
		}
		return rows.Err()
	})
	return
}
