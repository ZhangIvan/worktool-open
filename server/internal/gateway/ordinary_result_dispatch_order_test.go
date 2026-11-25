package gateway

import (
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"io"
	"log"
	"testing"
	"time"
)

// Offline gateway -> scheduler -> actual SQLite integration. The held dispatch
// lock models the real interval after socket write and before E03 commit; no
// socket/device/authentication or durable receipt-delivery claim is made.
func TestOrdinaryResultWaitsForDispatchCommit(t *testing.T) {
	for _, version := range []string{"v1", "v1-pending", "v2"} {
		for _, committed := range []bool{false, true} {
			name := version + "/unmarked"
			if committed {
				name = version + "/committed"
			}
			t.Run(name, func(t *testing.T) {
				ctx := context.Background()
				db, err := sqlite.OpenMem()
				if err != nil {
					t.Fatal(err)
				}
				defer db.Close()
				now := time.Unix(1800000000, 0)
				machine := statemachine.Default()
				pipeline := scheduler.New(db, machine)
				pipeline.Now = func() time.Time { return now }
				h := New(db, pipeline, machine, log.New(io.Discard, "", 0))
				h.SetNow(pipeline.Now)
				target := "synthetic-order-target"
				if version != "v2" {
					target = v1Target(target)
				}
				id := "synthetic-order-command"
				if err = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: id, Target: target, CommandType: 203, Payload: `{"type":203}`, State: "queued", CreatedAt: now}); err != nil {
					t.Fatal(err)
				}
				list := json.RawMessage(`[{"type":203,"errorCode":201011,"errorReason":"NOT_ATTEMPTED: send authority store capacity exhausted","metaJson":"{\"dispatchId\":\"synthetic-order-command\"}"}]`)
				if version == "v1-pending" {
					list = json.RawMessage(`[{"type":203,"errorCode":201011,"errorReason":"NOT_ATTEMPTED: send authority store capacity exhausted"}]`)
				}
				env := &wire.Envelope{SocketType: wire.SocketRawConfirm, MessageID: "synthetic-message", List: list}
				c := &v1Conn{hub: h, target: target, pending: make(map[string]pendingRef)}
				s := &v2Session{ID: "synthetic-order-session", DeviceID: target, closed: true}
				if version == "v2" {
					if err = db.UpsertDevice(ctx, sqlite.Device{DeviceID: target, Status: "active", PairedAt: now, UpdatedAt: now}); err != nil {
						t.Fatal(err)
					}
					if err = db.CreateSession(ctx, sqlite.Session{SessionID: s.ID, DeviceID: target, CreatedAt: now}); err != nil {
						t.Fatal(err)
					}
				}
				h.flushMu.Lock()
				releaseTarget, gateErr := h.dispatchGates.acquire(ctx, target)
				if gateErr != nil {
					h.flushMu.Unlock()
					t.Fatal(gateErr)
				}
				locked := true
				defer func() {
					if locked {
						releaseTarget()
						h.flushMu.Unlock()
					}
				}()
				done := make(chan struct{})
				entered := make(chan struct{})
				go func() {
					defer close(done)
					close(entered)
					if version != "v2" {
						c.handleResult(ctx, env, now)
					} else {
						h.dispatchV2Payload(ctx, s, env, &wire.FrameMeta{EventID: "synthetic-order-event", CommandID: id}, list)
					}
				}()
				<-entered
				select {
				case <-done:
					t.Fatal("result handler completed before dispatch boundary released")
				case <-time.After(100 * time.Millisecond):
				}
				if committed {
					if err = pipeline.MarkDispatched(ctx, id, 1, 1, "synthetic-dispatch"); err != nil {
						t.Fatal(err)
					}
					if version == "v1-pending" {
						c.mu.Lock()
						c.pending[env.MessageID] = pendingRef{commandID: id, commandType: 203}
						c.ordered = append(c.ordered, env.MessageID)
						c.mu.Unlock()
					}
				}
				releaseTarget()
				h.flushMu.Unlock()
				locked = false
				select {
				case <-done:
				case <-time.After(5 * time.Second):
					t.Fatal("result handler deadlocked")
				}
				cmd, found, err := db.GetCommand(ctx, id)
				want := "queued"
				if committed {
					want = "failed"
				}
				if err != nil || !found || cmd.State != want {
					t.Fatalf("state=%s want=%s found=%v error=%v", cmd.State, want, found, err)
				}
			})
		}
	}
}
