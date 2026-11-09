package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"testing"
	"time"
)

func TestOrdinaryExpiryEarlyReturnMatrix(t *testing.T) {
	for _, kind := range []string{"same", "different", "invalid-body", "wrong-owner", "terminal-conflict", "dedup-expired", "digest-error"} {
		t.Run(kind, func(t *testing.T) {
			ctx := context.Background()
			db, q, now := queryRetentionFixture(t)
			queryRetentionCommand(t, db, "ordinary-expiry", now)
			body := json.RawMessage(`{"type":506,"corpList":["synthetic-sensitive"]}`)
			if _, e := q.Admit(ctx, "synthetic-device", "ordinary-expiry", body, now); e != nil {
				t.Fatal(e)
			}
			at := now.Add(48 * time.Hour)
			target := "synthetic-device"
			wantErr := false
			switch kind {
			case "different":
				body = json.RawMessage(`{"type":506,"corpList":["different"]}`)
			case "invalid-body":
				body = json.RawMessage(`{"type":506,"corpList":[null]}`)
				wantErr = true
			case "wrong-owner":
				target = "other"
				wantErr = true
			case "terminal-conflict":
				if e := q.transaction(ctx, func(tx *sql.Tx) error {
					return q.MarkTerminalConflictTx(ctx, tx, "ordinary-expiry", now.Add(time.Hour))
				}); e != nil {
					t.Fatal(e)
				}
				wantErr = true
			case "dedup-expired":
				queryRetentionTerminal(t, db, "ordinary-expiry", "succeeded", now)
				if _, e := q.Record(ctx, target, "ordinary-expiry", now, true); e != nil {
					t.Fatal(e)
				}
				at = now.Add(30 * 24 * time.Hour)
				wantErr = true
			case "digest-error":
				q.options.Digest = func([]byte) (string, error) { return "", errors.New("synthetic provider failure") }
				wantErr = true
			}
			rec, e := q.Admit(ctx, target, "ordinary-expiry", body, at)
			if (e != nil) != wantErr {
				t.Fatalf("error contract %v expectedError=%v", e, wantErr)
			}
			if kind == "terminal-conflict" && !errors.Is(e, ErrQueryTerminalConflict) {
				t.Fatal("lost terminal-conflict error", e)
			}
			rows, e := db.QueryDump(ctx, `SELECT body FROM query_retention_v1 WHERE command_id='ordinary-expiry'`)
			if e != nil {
				t.Fatal(e)
			}
			if len(rec.Body) > 0 {
				t.Fatalf("returned expired body %s", rec.Body)
			}
			for _, row := range rows {
				if row[0] != "" {
					t.Fatalf("retained expired body %v", rows)
				}
			}
			if kind == "dedup-expired" && len(rows) != 0 {
				t.Fatal("dedup evidence not purged", rows)
			}
		})
	}
}
func TestOrdinaryExpiryCallerTxConflictSnapshot(t *testing.T) {
	ctx := context.Background()
	db, q, now := queryRetentionFixture(t)
	queryRetentionCommand(t, db, "tx-conflict", now)
	if _, e := q.Admit(ctx, "synthetic-device", "tx-conflict", json.RawMessage(`{"type":506,"corpList":["original"]}`), now); e != nil {
		t.Fatal(e)
	}
	var r QueryRetentionRecord
	e := q.transaction(ctx, func(tx *sql.Tx) error {
		var e error
		r, e = q.AdmitTx(ctx, tx, "synthetic-device", "tx-conflict", json.RawMessage(`{"type":506,"corpList":["different"]}`), now, now.Add(48*time.Hour))
		return e
	})
	if e != nil {
		t.Fatal(e)
	}
	rows, e := db.QueryDump(ctx, `SELECT body,delivery_state FROM query_retention_v1 WHERE command_id='tx-conflict'`)
	if e != nil {
		t.Fatal(e)
	}
	if len(r.Body) > 0 || len(rows) != 1 || rows[0][0] != "" || r.DeliveryState != rows[0][1] {
		t.Fatal("stale committed conflict snapshot", r, rows)
	}
}
