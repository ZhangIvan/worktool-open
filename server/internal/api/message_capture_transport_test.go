package api

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"testing"
)

func TestCaptureConsumerRequiresTrustedTransportContext(t *testing.T) {
	f := newCaptureFixture(t)
	owner, ok := sqlite.PairingOwnerFromContext(f.ctx)
	if !ok {
		t.Fatal("fixture owner missing")
	}
	for _, ctx := range []context.Context{wire.WithAuthenticatedPayloadEncryption(f.ctx, false), sqlite.WithPairingOwner(context.Background(), owner)} {
		raw := json.RawMessage("[" + string(captureBodyFixture()) + "]")
		handled, _, _, receipt, err := f.s.HandleOrdinaryPassiveFrame(ctx, "capture-device", "", "no-transport", "digest", raw)
		if !handled || receipt != nil || err == nil || err.Error() != "MESSAGE_OBSERVATION_ENCRYPTED_TRANSPORT_REQUIRED" {
			t.Fatal("consumer accepted capture without verified transport", err)
		}
		if passiveCount(t, f.db, "d2_message_capture_observations_v1") != "0" || passiveCount(t, f.db, "outbox") != "0" {
			t.Fatal("unauthorized persistence")
		}
	}
}
