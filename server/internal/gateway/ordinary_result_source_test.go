package gateway

import (
	"context"
	"encoding/json"
	"io"
	"log"
	"testing"
	"time"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

func TestOrdinaryGatewayResultSourceNoSocket(t *testing.T) {
	const (
		localID   = "synthetic-local-command"
		foreignID = "synthetic-foreign-command"
		eventID   = "synthetic-result-event"
	)
	list := json.RawMessage(`[
		{"type":203,"errorCode":0,"metaJson":"{\"dispatchId\":\"synthetic-local-command\"}"},
		{"type":203,"errorCode":0,"metaJson":"{\"dispatchId\":\"synthetic-foreign-command\",\"deviceId\":\"synthetic-foreign\"}"}
	]`)
	for _, version := range []string{"v1", "v2"} {
		t.Run(version, func(t *testing.T) {
			ctx := context.Background()
			db, err := sqlite.OpenMem()
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = db.Close() })
			now := time.Unix(1800000000, 0)
			machine := statemachine.Default()
			pipeline := scheduler.New(db, machine)
			pipeline.Now = func() time.Time { return now }
			h := New(db, pipeline, machine, log.New(io.Discard, "", 0))
			h.SetNow(pipeline.Now)
			target := "synthetic-local"
			if version == "v1" {
				target = v1Target(target)
			}
			for id, owner := range map[string]string{localID: target, foreignID: "synthetic-foreign"} {
				if err := db.InsertCommand(ctx, nil, sqlite.Command{CommandID: id, Target: owner, CommandType: 203,
					Payload: `{"type":203}`, State: "running", CreatedAt: now}); err != nil {
					t.Fatal(err)
				}
			}
			env := &wire.Envelope{SocketType: wire.SocketRawConfirm, List: list}
			if version == "v1" {
				c := &v1Conn{hub: h, target: target}
				c.handleResult(ctx, env, now)
			} else {
				// Only in-memory routing rows. A closed stub prevents frame signing
				// and socket writes even if receipt generation regresses.
				s := &v2Session{ID: "synthetic-routing-row", DeviceID: target, closed: true}
				if err := db.UpsertDevice(ctx, sqlite.Device{DeviceID: target, Status: "active", PairedAt: now, UpdatedAt: now}); err != nil {
					t.Fatal(err)
				}
				if err := db.CreateSession(ctx, sqlite.Session{SessionID: s.ID, DeviceID: target, CreatedAt: now}); err != nil {
					t.Fatal(err)
				}
				if _, _, err := db.RememberInboundEvent(ctx, target, eventID, "synthetic-digest", "", now); err != nil {
					t.Fatal(err)
				}
				h.dispatchV2Payload(ctx, s, env, &wire.FrameMeta{EventID: eventID}, list)
				if receipt, found, err := db.GetInboundReceipt(ctx, target, eventID); err != nil || !found || receipt != "" {
					t.Fatalf("mixed-source frame receipt = %q, found=%t, err=%v", receipt, found, err)
				}
			}
			for id, want := range map[string]string{localID: "succeeded", foreignID: "running"} {
				if cmd, found, err := db.GetCommand(ctx, id); err != nil || !found || cmd.State != want {
					t.Fatalf("%s state = %q, want %q, found=%t, err=%v", id, cmd.State, want, found, err)
				}
			}
		})
	}
}
