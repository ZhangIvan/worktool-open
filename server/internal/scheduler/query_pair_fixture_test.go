package scheduler

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"testing"
	"time"
)

func queryPairFixture(t *testing.T, db *sqlite.DB, id, robot string, now time.Time) context.Context {
	t.Helper()
	ctx := context.Background()
	owner, found, e := db.CurrentPairingOwnerTx(ctx, nil, id)
	if e != nil {
		t.Fatal(e)
	}
	if !found {
		if e = db.RegisterDevicePair(ctx, sqlite.Device{DeviceID: id, RobotID: robot, Status: "active", Ed25519PublicKey: "synthetic-key-" + id, DeviceX25519Public: "synthetic-x", TokenHash: "synthetic-hash-" + id, TokenVersion: 1, PairedAt: now}, sqlite.Session{SessionID: "synthetic-pair-" + id, DeviceID: id, CreatedAt: now}); e != nil {
			t.Fatal(e)
		}
		if _, e = db.Exec(ctx, `UPDATE devices SET robot_id=? WHERE device_id=?`, robot, id); e != nil {
			t.Fatal(e)
		}
		owner, found, e = db.CurrentPairingOwnerTx(ctx, nil, id)
		if e != nil || !found {
			t.Fatal(owner, e)
		}
	}
	return sqlite.WithPairingOwner(ctx, owner)
}
