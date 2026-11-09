package sqlite

import (
	"context"
	"errors"
	"math"
	"testing"
	"time"
)

func TestPairBindingContract(t *testing.T) {
	ctx := context.Background()
	db, err := OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	d := Device{DeviceID: "synthetic-pair-01", RobotID: "synthetic-robot", Ed25519PublicKey: "synthetic-key-a", TokenHash: "synthetic-hash-a", TokenVersion: 1, Status: "active", PairedAt: time.Now()}
	if err := db.UpsertDevice(ctx, d); err != nil {
		t.Fatal(err)
	}
	d.RobotID = ""
	d.TokenHash = "synthetic-hash-b"
	if err := db.UpsertDevice(ctx, d); err != nil {
		t.Fatal(err)
	}
	got, ok, err := db.GetDevice(ctx, d.DeviceID)
	if err != nil || !ok || got.RobotID != "synthetic-robot" {
		t.Fatalf("same key must preserve binding: %+v %v", got, err)
	}
	d.Ed25519PublicKey = "synthetic-key-b"
	d.RobotID = "synthetic-robot"
	if err := db.UpsertDevice(ctx, d); err != nil {
		t.Fatal(err)
	}
	got, ok, err = db.GetDevice(ctx, d.DeviceID)
	if err != nil || !ok || got.RobotID != "" {
		t.Fatalf("different key must clear binding: %+v %v", got, err)
	}
}

func TestRenewSessionPreservesCurrentMetadata(t *testing.T) {
	ctx := context.Background()
	db, err := OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	d := Device{DeviceID: "synthetic-renew-store", RobotID: "old-robot", DeviceName: "old-name", Ed25519PublicKey: "synthetic-key", DeviceX25519Public: "synthetic-x", TokenHash: "old-hash", TokenVersion: 1, Status: "active", Epoch: 2, PairedAt: time.Now()}
	if err := db.UpsertDevice(ctx, d); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, "UPDATE devices SET robot_id='new-robot', device_name='new-name', epoch=9 WHERE device_id=?", d.DeviceID); err != nil {
		t.Fatal(err)
	}
	s := Session{SessionID: "synthetic-session", DeviceID: d.DeviceID, CreatedAt: time.Now()}
	if err := db.RenewSession(ctx, d, "new-hash", s); err != nil {
		t.Fatal(err)
	}
	got, ok, err := db.GetDevice(ctx, d.DeviceID)
	if err != nil || !ok || got.RobotID != "new-robot" || got.DeviceName != "new-name" || got.Epoch != 9 || got.TokenHash != "new-hash" || got.TokenVersion != 2 {
		t.Fatalf("unexpected current row: %+v %v", got, err)
	}
	s.SessionID = "stale-session"
	if err := db.RenewSession(ctx, d, "stale-hash", s); !errors.Is(err, ErrCredentialChanged) {
		t.Fatalf("stale snapshot: %v", err)
	}
	s.DeviceID = "different-device"
	if err := db.RenewSession(ctx, got, "wrong-device-hash", s); !errors.Is(err, ErrCredentialChanged) {
		t.Fatalf("wrong device: %v", err)
	}
	s.DeviceID = d.DeviceID
	got.TokenVersion = math.MaxInt64
	if err := db.RenewSession(ctx, got, "overflow-hash", s); !errors.Is(err, ErrCredentialChanged) {
		t.Fatalf("overflow: %v", err)
	}
	rows, err := db.QueryDump(ctx, "SELECT COUNT(*) FROM device_sessions")
	if err != nil || rows[0][0] != "1" {
		t.Fatalf("failed renewal created session: %v %v", rows, err)
	}
}
