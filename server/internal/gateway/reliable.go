package gateway

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"github.com/gorilla/websocket"
	"regexp"
)

// reliableRuntime is the immutable runtime published once at assembly time
// (before serving sessions). Identity never comes from hello/event payloads:
// both resolvers are injected at assembly. resolve performs the
// credential-fenced lookup for hello admission (tokenHash = sha256 of the
// session token, tokenVersion = the session credential); resolveRetained
// re-verifies a retained record's incarnation binding against the current
// authority without a session token, joining the caller's transaction when one
// is held (the pool is single-connection: an independent read inside that
// transaction would self-deadlock, and joining makes the re-verification
// atomic with the effects it gates). Synthetic fixtures implement both as map
// lookups; production assembly implements them as DB queries.
type reliableRuntime struct {
	inbox           *sqlite.ReliableInbox
	scope           string
	resolve         func(ctx context.Context, deviceID, tokenHash string, tokenVersion int64) (string, error)
	resolveRetained func(ctx context.Context, tx *sql.Tx, deviceID string) (string, error)
	reports         func(context.Context, *sql.Tx, string, string, json.RawMessage) (int, error)
}

// EnableSyntheticReliableIngest must be called before serving sessions. It is
// the synthetic fixture entry only: production assembly goes through
// EnableProductionReliable, armed by cmd/server via -enable-reliable, and the
// synthetic entry must never be reachable from a production CLI. Incarnations
// must be assigned by the synthetic fixture, never copied from incoming
// hello/events.
func (h *Hub) EnableSyntheticReliableIngest(ctx context.Context, scope string, incarnations map[string]string, limits sqlite.ReliableLimits, reports func(context.Context, *sql.Tx, string, string, json.RawMessage) (int, error)) error {
	if reports == nil {
		return errors.New("complete reliable v1 requires transaction-aware report handler")
	}
	if h.reliable != nil || scope == "" || len(scope) > 128 || len(incarnations) == 0 {
		return errors.New("invalid synthetic reliable configuration")
	}
	copyMap := map[string]string{}
	for device, incarnation := range incarnations {
		if !wire.DeviceIDPattern.MatchString(device) || incarnation == "" || len(incarnation) > 128 {
			return errors.New("invalid configured pairing incarnation")
		}
		copyMap[device] = incarnation
	}
	resolve := func(ctx context.Context, deviceID, _ string, _ int64) (string, error) {
		return copyMap[deviceID], nil
	}
	resolveRetained := func(ctx context.Context, _ *sql.Tx, deviceID string) (string, error) {
		return copyMap[deviceID], nil
	}
	in, err := h.DB.OpenReliableInbox(ctx, limits)
	if err != nil {
		return err
	}
	// Retention may be assembled first for ordinary authenticated sessions.
	// Bind the inbox before publishing reliable availability in either order.
	if h.queryRetention != nil {
		if err := in.EnableSyntheticQueryRetention(ctx, h.queryRetention); err != nil {
			return err
		}
	}
	h.reliable = &reliableRuntime{inbox: in, scope: scope, resolve: resolve, resolveRetained: resolveRetained, reports: reports}
	return nil
}

// reliableScopePattern is the realm shape of recovery_authority.realm
// (crypto/rand 32 bytes, lowercase hex). A CLI scope is only a candidate label
// until proven equal to the authenticated in-database realm.
var reliableScopePattern = regexp.MustCompile(`^[0-9a-f]{64}$`)

// EnableProductionReliable is the production boot-time assembly (pre-serving,
// single-shot, listener must not be up yet). It consumes the existing pairing
// authority and never registers identity of its own:
//  1. h.reliable must be nil (mutual exclusion with the synthetic entry, which
//     occupies the same runtime slot); reports must be a real
//     transaction-aware handler; scope must be 64-hex realm-shaped.
//  2. The database must carry a complete recovery_authority whose realm equals
//     scope exactly ("scope does not match authenticated recovery authority
//     realm" otherwise). A missing/partial schema or a missing pairing_owner
//     namespace fails closed: negotiated pairings always write both halves, so
//     one half alone is a database anomaly, not a configuration choice.
//  3. Incarnations are resolved per session through the credential-fenced
//     RecoveryIdentityFor (sha256 of the session token + tokenVersion), and
//     retained records are re-verified by device with the still-credential-
//     joined RecoveryIncarnationForDeviceTx (inside the processing
//     transaction).
//
// There is no automatic worker here: cmd/server starts the processing worker
// explicitly after this call succeeds.
func (h *Hub) EnableProductionReliable(ctx context.Context, scope string, limits sqlite.ReliableLimits, reports func(context.Context, *sql.Tx, string, string, json.RawMessage) (int, error)) error {
	if h.reliable != nil {
		return errors.New("reliable runtime already assembled")
	}
	if reports == nil {
		return errors.New("production reliable requires transaction-aware report handler")
	}
	if !reliableScopePattern.MatchString(scope) {
		return errors.New("production reliable scope must be a 64-hex realm")
	}
	realm, err := h.DB.RecoveryAuthorityRealm(ctx)
	if err != nil {
		return err
	}
	if realm != scope {
		return errors.New("scope does not match authenticated recovery authority realm")
	}
	ownerPresent, err := h.DB.PairingOwnerNamespacePresent(ctx)
	if err != nil {
		return err
	}
	if !ownerPresent {
		return errors.New("pairing owner namespace absent; negotiated pairing authority incomplete")
	}
	resolve := func(ctx context.Context, deviceID, tokenHash string, tokenVersion int64) (string, error) {
		identity, err := h.DB.RecoveryIdentityFor(ctx, deviceID, tokenHash, tokenVersion)
		if err != nil || identity == nil {
			return "", err
		}
		if identity.Realm != scope {
			return "", errors.New("recovery authority realm changed after assembly")
		}
		return identity.PairingIncarnation, nil
	}
	resolveRetained := func(ctx context.Context, tx *sql.Tx, deviceID string) (string, error) {
		return h.DB.RecoveryIncarnationForDeviceTx(ctx, tx, deviceID)
	}
	in, err := h.DB.OpenReliableInbox(ctx, limits)
	if err != nil {
		return err
	}
	// Retention may be assembled first for ordinary authenticated sessions.
	// Bind the inbox before publishing reliable availability in either order.
	if h.queryRetention != nil {
		if err := in.EnableSyntheticQueryRetention(ctx, h.queryRetention); err != nil {
			return err
		}
	}
	h.reliable = &reliableRuntime{inbox: in, scope: scope, resolve: resolve, resolveRetained: resolveRetained, reports: reports}
	return nil
}

func (h *Hub) sendReliableReady(s *v2Session, helloID string) error {
	ready := wire.ReliableReady{Kind: "reliable_ready", Protocol: wire.ReliableProtocol, Scope: h.reliable.scope, PairingIncarnation: s.ReliableIncarnation, DeviceID: s.DeviceID, TokenVersion: s.TokenVersion, HelloEventID: helloID}
	list, err := json.Marshal([]wire.ReliableReady{ready})
	if err != nil {
		return err
	}
	_, err = s.sendSignedFrame(h, wire.SocketRawConfirm, list, "")
	return err
}

func (h *Hub) handleReliableFrame(ctx context.Context, s *v2Session, conn *websocket.Conn, env *wire.Envelope, meta *wire.FrameMeta) bool {
	s.admissionMu.Lock()
	defer s.admissionMu.Unlock()
	s.mu.Lock()
	closed := s.closed
	s.mu.Unlock()
	if closed {
		return true
	}
	fail := func(err error) bool {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseFrameInvalid, Msg: err.Error()})
		return true
	}
	if err := h.validateSessionPairingContext(ctx, s); err != nil {
		return fail(err)
	}
	if env.SocketType == wire.SocketHeartbeat {
		return false
	} // never confirmation authority
	if env.EncryptType != 2 {
		return fail(errors.New("reliable business requires encryption type 2"))
	}
	if s.ReliableAttempts == nil {
		s.ReliableAttempts = map[string]bool{}
	}
	if s.ReliableAttempts[meta.EventID] || len(s.ReliableAttempts) >= 4096 {
		return fail(errors.New("reused attempt or session attempt budget exhausted"))
	}
	s.ReliableAttempts[meta.EventID] = true
	key, err := s.sessionKey()
	if err != nil {
		return fail(err)
	}
	plain, err := wire.OpenList(key, wire.GCMNonce(meta.EventID), wire.GCMAAD(meta.Seq, meta.EventID, meta.Ts), env.EncryptedList)
	if err != nil {
		return fail(errors.New("reliable decrypt failed"))
	}
	event, err := wire.DecodeReliableEvent(plain)
	if err != nil {
		return fail(err)
	}
	if event.Scope != h.reliable.scope || event.PairingIncarnation != s.ReliableIncarnation || event.DeviceID != s.DeviceID || event.TokenVersion != s.TokenVersion || event.CommandID != meta.CommandID || event.LogicalEventID == meta.EventID || event.SocketType != env.SocketType || env.APISend == nil || event.APISend != *env.APISend || event.EncryptType != env.EncryptType {
		return fail(errors.New("reliable binding/attempt mismatch"))
	}
	identity, err := event.Identity()
	if err != nil {
		return fail(err)
	}
	receipt, err := event.Receipt()
	if err != nil {
		return fail(err)
	}
	object, err := event.CanonicalObject()
	if err != nil {
		return fail(err)
	}
	persisted, err := h.reliable.inbox.Admit(ctx, sqlite.ReliableRecord{LogicalBytes: int64(len(object)), Scope: event.Scope, DeviceID: event.DeviceID, EventID: event.LogicalEventID, Identity: identity, Payload: string(event.Payload), Receipt: receipt}, h.Now().UTC(), func(tx *sql.Tx) error { return h.validateReliable(ctx, tx, event) })
	if err != nil {
		return fail(err)
	}
	_, err = s.sendSignedFrame(h, wire.SocketRawConfirm, json.RawMessage(persisted), event.CommandID)
	if err != nil {
		return true
	}
	return false
}

func (h *Hub) validateReliable(ctx context.Context, tx *sql.Tx, e *wire.ReliableEvent) error {
	var token int64
	var status string
	if err := tx.QueryRowContext(ctx, `SELECT token_version,status FROM devices WHERE device_id=?`, e.DeviceID).Scan(&token, &status); err != nil {
		return err
	}
	if token != e.TokenVersion || status == "revoked" {
		return errors.New("reliable credential no longer current")
	}
	var items []json.RawMessage
	if err := json.Unmarshal(e.Payload, &items); err != nil {
		return err
	}
	if e.Purpose == "result" && len(items) != 1 {
		return errors.New("one immutable result per command is required")
	}
	if e.CommandID != "" {
		cmd, ok, err := h.DB.GetCommandForUpdate(ctx, tx, e.CommandID)
		if err != nil {
			return err
		}
		if !ok || cmd.Target != e.DeviceID {
			return errors.New("reliable command does not belong to device")
		}
		if cmd.CommandType == 505 && (len(items) != 1 || wire.ListItemType(items[0]) != 505 || (e.Purpose != "report" && e.Purpose != "result")) {
			return errors.New("recent query requires an isolated body or execution receipt")
		}
	}
	for _, item := range items {
		// Capture uses its own GCM, lease and metadata receipt path. A durable
		// reliable ACK must never commit a private observation or its legacy shape.
		if wire.ListItemType(item) == 101 {
			var shape struct {
				MessageList    json.RawMessage
				SubMessageList json.RawMessage
				Capture        json.RawMessage
			}
			if err := json.Unmarshal(item, &shape); err != nil {
				return errors.New("invalid reliable report")
			}
			if shape.MessageList != nil || shape.SubMessageList != nil || shape.Capture != nil {
				return errors.New("capture report requires dedicated admission")
			}
		}
		var alias struct {
			Type  int    `json:"type"`
			Extra string `json:"extraText"`
		}
		_ = json.Unmarshal(item, &alias)
		if alias.Type == 501 || alias.Type == 508 || alias.Type == 514 {
			return errors.New("extended queries require ordinary controlled ingress")
		}
		if alias.Type == 504 && alias.Extra == "239" {
			return errors.New("239 attached body requires ordinary retained ingress")
		}
		if e.Purpose == "result" {
			if !wire.IsExecResult(item) {
				return errors.New("reliable result requires valid type and nonnull errorCode")
			}
			r, err := wire.DecodeExecResult(item)
			if err != nil {
				return err
			}
			cmd, _, err := h.DB.GetCommandForUpdate(ctx, tx, e.CommandID)
			if err != nil {
				return err
			}
			if cmd.CommandType != r.Type {
				return errors.New("reliable command type mismatch")
			}
			if r.Type == 505 {
				if err := sqlite.ValidateRecentQueryReceipt(item, e.CommandID); err != nil {
					return err
				}
			}
			if h.queryRetention != nil && (r.Type == 503 || r.Type == 505 || r.Type == 506 || r.Type == 507) {
				// Terminal evidence needs the same live-session owner check as
				// report bodies before any durable inbox ACK is committed.
				if err := h.queryRetention.ValidateEventOwnerTx(ctx, tx, e.DeviceID, e.CommandID); err != nil {
					return err
				}
			}
			continue
		}
		if wire.IsExecResult(item) {
			return errors.New("result cannot be disguised as report")
		}
		if t := wire.ListItemType(item); t == 503 || t == 505 || t == 506 || t == 507 {
			if h.queryRetention == nil || e.CommandID == "" || len(items) != 1 {
				return errors.New("retained query requires enabled candidate and single bound report")
			}
			if err := sqlite.ValidateRetentionBody(item); err != nil {
				return err
			}
			if err := h.queryRetention.ValidateEnrollmentTx(ctx, tx, e.DeviceID, e.CommandID, item); err != nil {
				return err
			}
		}
		switch wire.ListItemType(item) {
		case 503, 505, 506, 507, 511, 512, 513, 515:
			cmd, found, err := h.DB.GetCommandForUpdate(ctx, tx, e.CommandID)
			if err != nil {
				return err
			}
			if err := sqlite.ValidateQuerySource(e.DeviceID, e.CommandID, item, cmd, found); err != nil {
				return err
			}
		}
		switch t := wire.ListItemType(item); t {
		case 101, 301, 302, 904:
		case 102, 103, 104, 105, 503, 505, 506, 507, 511, 512, 513, 515:
			if h.reliable.reports == nil {
				return errors.New("reliable report handler unavailable")
			}
		default:
			return fmt.Errorf("unsupported reliable report type %d", t)
		}
	}
	return nil
}

// ProcessReliableBatch provides the neutral processing barrier used by the
// controlled synthetic tick and tests. ACK existence is not a processing
// barrier. At most limit records run; every failed record backs off, so later
// due records cannot be starved by it. The returned error aggregates record
// failures and batch faults without distinguishing them; production callers
// that must distinguish use StepReliableBatch.
func (h *Hub) ProcessReliableBatch(ctx context.Context, limit int) (int, error) {
	n, recordErrs, fatal := h.StepReliableBatch(ctx, limit)
	return n, errors.Join(recordErrs, fatal)
}

// StepReliableBatch runs one bounded worker step and separates the two error
// classes the production worker treats differently (W11 独立审计 F1 修复):
//   - recordErrs: failures of records that WERE processed (processed=true).
//     The inbox already durably moved them to backoff/HELD; the worker logs
//     and keeps ticking. Never a stop condition.
//   - fatal: nothing could be processed (poisoned owner "reopen required",
//     sweep/lock/transaction faults, disabled inbox, invalid limit). The
//     worker stops (fail-stop; recovery = process restart).
//
// A ProcessOne commit error marks the owner poisoned and returns
// (true, err): it is reported as recordErrs for this step and surfaces as
// fatal on the next step — one bounded tick of lag, never silently ignored.
func (h *Hub) StepReliableBatch(ctx context.Context, limit int) (n int, recordErrs, fatal error) {
	if h.reliable == nil {
		return 0, nil, errors.New("reliable inbox disabled")
	}
	if limit < 1 || limit > 64 {
		return 0, nil, errors.New("reliable batch limit must be 1..64")
	}
	if h.queryRetention != nil {
		if err := h.reliable.inbox.SweepSyntheticQueryRetention(ctx, h.Now().UTC()); err != nil {
			return 0, nil, err
		}
	}
	var failures error
	for n < limit {
		processed, err := h.reliable.inbox.ProcessOne(ctx, h.Now().UTC(), func(tx *sql.Tx, r sqlite.ReliableRecord) error {
			ctx := ctx
			var binding wire.ReliableBinding
			if err := json.Unmarshal([]byte(r.Identity), &binding); err != nil {
				return err
			}
			e := &wire.ReliableEvent{Kind: "reliable_event", ReliableBinding: binding, Payload: json.RawMessage(r.Payload)}
			encoded, err := json.Marshal([]*wire.ReliableEvent{e})
			if err != nil {
				return err
			}
			e, err = wire.DecodeReliableEvent(encoded)
			if err != nil {
				return err
			}
			identity, err := e.Identity()
			if err != nil {
				return err
			}
			receipt, err := e.Receipt()
			if err != nil {
				return err
			}
			if identity != r.Identity || receipt != r.Receipt {
				return errors.New("retained reliable record binding is corrupt")
			}

			// Ownership re-verification through the assembled resolver against
			// the current authority (synthetic map or production DB query, joined
			// to this transaction). A drifted incarnation (re-pairing, credential
			// break) rejects the record into the existing backoff/HELD path:
			// never deleted, never replayed under a new identity.
			incarnation, resolveErr := h.reliable.resolveRetained(ctx, tx, binding.DeviceID)
			if resolveErr != nil {
				return resolveErr
			}
			if binding.Scope != h.reliable.scope || binding.PairingIncarnation != incarnation {
				return errors.New("retained event scope is no longer configured")
			}
			var items []json.RawMessage
			if err := json.Unmarshal(e.Payload, &items); err != nil {
				return err
			}
			// This callback receives a committed inbox record, not a live client
			// frame. Reconstruct authority only for an actual single D2 body or
			// result. Unbound ordinary reports/logs/recovery observations keep
			// their existing processing semantics without a command lookup.
			if h.queryRetention != nil && len(items) == 1 && (e.Purpose == "report" || e.Purpose == "result") {
				typ := wire.ListItemType(items[0])
				if typ == 503 || typ == 505 || typ == 506 || typ == 507 {
					ctx, err = h.queryRetention.ContextForDurableEventTx(ctx, tx, e.DeviceID, e.CommandID)
					if err != nil {
						return err
					}
				}
			}
			if err := h.validateReliable(ctx, tx, e); err != nil {
				return err
			}
			if e.Purpose == "result" {
				result, err := wire.DecodeExecResult(items[0])
				if err != nil {
					return err
				}
				_, err = h.Pipeline.HandleReliableResultTx(ctx, tx, e.DeviceID, e.CommandID, result, e.Payload)
				return err
			}
			if h.reliable.reports != nil {
				if _, err := h.reliable.reports(ctx, tx, e.DeviceID, e.CommandID, e.Payload); err != nil {
					return err
				}
			}
			for _, item := range items {
				t := wire.ListItemType(item)
				if t == 904 {
					if err := h.DB.InsertAudit(ctx, tx, "reliable_recovery_observation", e.DeviceID, "durable client observation only; no business transition", h.Now().UTC()); err != nil {
						return err
					}
					continue
				}
				if t != 101 && t != 301 && t != 302 {
					continue
				}
				kind := "report"
				if t != 101 {
					kind = "device_log"
				}
				if err := h.DB.InsertAudit(ctx, tx, kind, e.DeviceID, string(truncateForAudit(item, 512)), h.Now().UTC()); err != nil {
					return err
				}
				if err := h.DB.EnqueueOutbox(ctx, tx, kind, "", map[string]any{"kind": kind, "deviceId": e.DeviceID, "reportType": t, "at": h.Now().UnixMilli()}, h.Now().UTC()); err != nil {
					return err
				}
			}
			return nil
		})
		if !processed {
			return n, failures, err
		}
		n++
		failures = errors.Join(failures, err)
	}
	return n, failures, nil
}

// Serialize sequence allocation and the actual socket write across ACKs,
// dispatch, resync and replay. A stale closed session cannot enqueue a send.
func (s *v2Session) sendSignedFrame(h *Hub, socket int, list json.RawMessage, commandID string) (*wire.FrameMeta, error) {
	s.sendMu.Lock()
	defer s.sendMu.Unlock()
	s.mu.Lock()
	closed := s.closed
	s.mu.Unlock()
	if closed {
		return nil, errors.New("session closed")
	}
	ctx := context.Background()
	owner, trusted, err := h.currentSessionPairingOwner(ctx, s)
	if err != nil {
		return nil, err
	}
	if trusted {
		ctx = sqlite.WithPairingOwner(ctx, owner)
	}
	// Covers command dispatch/redelivery, not durable ACKs or control frames.
	if socket == wire.SocketMessageList && commandID != "" && h.queryRetention != nil {
		if err := h.queryRetention.ValidateDispatchOwner(ctx, commandID, s.DeviceID); err != nil {
			return nil, err
		}
	}
	if !s.Reliable && socket == wire.SocketMessageList && commandID != "" &&
		(s.OrdinarySendAuthority || h.DB.ImmutableRobotOwnershipEnabled()) {
		list, err = h.attachOrdinarySendAuthority(ctx, s, owner, list, commandID)
		if err != nil {
			return nil, err
		}
	}
	frame, meta, err := s.buildSignedFrame(h, socket, list, commandID)
	if err != nil {
		return nil, err
	}
	err = writeRaw(&s.writeMu, s.conn, mustJSON(frame))
	return meta, err
}
