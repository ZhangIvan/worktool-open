package gateway_test

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"strings"
	"testing"
	"time"
)

func TestRecent505SignedEncryptedOrdinaryBoundaries(t *testing.T) {
	for _, tc := range []struct {
		name, payload string
		body, receipt bool
	}{
		{"body", `[{"type":505,"messageList":["synthetic-sensitive"]}]`, true, false},
		{"receipt", `[{"type":505,"errorCode":0,"rawMsg":null,"successList":[],"failList":[]}]`, false, true},
		{"mixed", `[{"type":505,"messageList":["synthetic-sensitive"]},{"type":505,"errorCode":0}]`, false, false},
		{"receipt-extra", `[{"type":505,"errorCode":0,"messageList":["synthetic-sensitive"]}]`, false, false},
		{"receipt-raw", `[{"type":505,"errorCode":0,"rawMsg":"synthetic-sensitive"}]`, false, false},
		{"wrong-array", `[{"type":505,"messageList":[null]}]`, false, false},
		{"dry-run", `[{"type":505,"errorCode":0}]`, false, false},
		{"wrong-type", `[{"type":505,"errorCode":0}]`, false, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			a := newTestApp(t)
			ctx := context.Background()
			first := time.Now().UTC().Add(-time.Second)
			q, err := a.db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: first, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
			if err != nil {
				t.Fatal(err)
			}
			if err = a.apiSrv.EnableSyntheticQueryRetention(q); err != nil {
				t.Fatal(err)
			}
			m := a.pairDevice(t)
			c, sid := openV2Session(t, a, m, 2, 0, 0, 1)
			// A standalone marker is a processing barrier, not an ACK inference.
			c.send(c.buildFrame(wire.SocketMessageList, json.RawMessage(`[{"type":101,"list":[]}]`), "", nil))
			waitFor(t, 3*time.Second, func() (bool, string) {
				rows, e := a.db.QueryDump(ctx, `SELECT count(*) FROM outbox WHERE kind='report'`)
				return e == nil && rows[0][0] == "1", ""
			})
			id := wire.NewUUID()
			typ := 505
			if tc.name == "wrong-type" {
				typ = 512
			}
			if err = a.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: id, Target: m.deviceID, CommandType: typ, DryRun: tc.name == "dry-run", Payload: `{"type":505}`, State: "running", CreatedAt: time.Now().UTC()}); err != nil {
				t.Fatal(err)
			}
			frame := c.buildFrame(wire.SocketMessageList, json.RawMessage(tc.payload), id, nil)
			env, err := wire.DecodeEnvelope(frame)
			if err != nil {
				t.Fatal(err)
			}
			meta, err := env.V2Meta()
			if err != nil {
				t.Fatal(err)
			}
			cipher, err := wire.SealList(c.sessionKey(sid), wire.GCMNonce(meta.EventID), wire.GCMAAD(meta.Seq, meta.EventID, meta.Ts), []byte(tc.payload))
			if err != nil {
				t.Fatal(err)
			}
			digest, err := wire.PayloadDigest(2, nil, cipher)
			if err != nil {
				t.Fatal(err)
			}
			meta.HMAC, err = wire.ComputeHMAC(c.tokenHex, id, meta.EventID, meta.Seq, meta.Ts, meta.Nonce, digest)
			if err != nil {
				t.Fatal(err)
			}
			var enc map[string]any
			if err = json.Unmarshal(frame, &enc); err != nil {
				t.Fatal(err)
			}
			delete(enc, "list")
			enc["encryptType"] = 2
			enc["encryptedList"] = cipher
			enc["meta"] = meta
			frame, err = json.Marshal(enc)
			if err != nil {
				t.Fatal(err)
			}
			c.send(frame)
			c.send(c.buildFrame(wire.SocketMessageList, json.RawMessage(`[{"type":101,"list":[]}]`), "", nil))
			waitFor(t, 3*time.Second, func() (bool, string) {
				rows, e := a.db.QueryDump(ctx, `SELECT count(*) FROM outbox WHERE kind='report'`)
				return e == nil && rows[0][0] == "2", ""
			})
			rows, err := a.db.QueryDump(ctx, `SELECT body FROM query_retention_v1 WHERE command_id=?`, id)
			if err != nil || ((len(rows) == 1) != tc.body) {
				t.Fatal("D2 body", rows, err)
			}
			receipts, err := a.db.QueryDump(ctx, `SELECT receipt FROM inbound_events WHERE device_id=? AND event_id=?`, m.deviceID, meta.EventID)
			if err != nil || len(receipts) != 1 {
				t.Fatal(receipts, err)
			}
			if (receipts[0][0] != "") != tc.receipt || strings.Contains(receipts[0][0], "synthetic-sensitive") {
				t.Fatal("legacy receipt body/ACK", receipts)
			}
			copies, err := a.db.QueryDump(ctx, `SELECT payload FROM outbox`)
			if err != nil {
				t.Fatal(err)
			}
			for _, row := range copies {
				if strings.Contains(row[0], "synthetic-sensitive") {
					t.Fatal("ordinary body copy", row)
				}
			}
			cmd, _, err := a.db.GetCommand(ctx, id)
			want := "running"
			if tc.receipt {
				want = "succeeded"
			}
			if err != nil || cmd.State != want {
				t.Fatal("execution conflation", cmd, err)
			}
		})
	}
}
