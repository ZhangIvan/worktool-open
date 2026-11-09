package scheduler

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"testing"
)

func TestRetentionFixTerminalEntryMatrix(t *testing.T) {
	for _, firstRoute := range []string{"ordinary", "reliable"} {
		for _, secondRoute := range []string{"ordinary", "reliable"} {
			for _, firstCode := range []int{0, 1} {
				for _, secondCode := range []int{0, 1} {
					for _, inflight := range []bool{false, true} {
						if inflight && firstCode != 0 {
							continue
						}
						t.Run(fmt.Sprintf("%s-%s-%d-%d-inflight-%v", firstRoute, secondRoute, firstCode, secondCode, inflight), func(t *testing.T) {
							f := newFixture(t)
							ctx := context.Background()
							now := *f.now
							q, e := f.db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
							if e != nil {
								t.Fatal(e)
							}
							f.svc.QueryRetention = q
							ctx = queryPairFixture(t, f.db, testTarget, "synthetic", *f.now)
							if _, e = f.db.OpenSyntheticReliableInbox(ctx, sqlite.DefaultReliableLimits()); e != nil {
								t.Fatal(e)
							}
							if e = f.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "matrix", Target: testTarget, CommandType: 506, Payload: `{}`, State: "running", CreatedAt: now}); e != nil {
								t.Fatal(e)
							}
							if _, e = q.Admit(ctx, testTarget, "matrix", json.RawMessage(`{"type":506,"corpList":[]}`), now); e != nil {
								t.Fatal(e)
							}
							apply := func(route string, code int) error {
								r := &wire.ExecResult{Type: 506, ErrorCode: code}
								if route == "ordinary" {
									_, err := f.svc.HandleResult(ctx, "matrix", r)
									return err
								}
								tx, err := f.db.Tx(ctx)
								if err != nil {
									return err
								}
								_, err = f.svc.HandleReliableResultTx(ctx, tx, testTarget, "matrix", r, json.RawMessage(fmt.Sprintf(`[{"type":506,"errorCode":%d}]`, code)))
								if err != nil {
									tx.Rollback()
									return err
								}
								return tx.Commit()
							}
							if e = apply(firstRoute, firstCode); e != nil {
								t.Fatal(e)
							}
							if inflight {
								if _, ok, e := q.AcquirePermit(ctx, "matrix", now); e != nil || !ok {
									t.Fatal(ok, e)
								}
							}
							e = apply(secondRoute, secondCode)
							historicalSame := firstRoute == "ordinary" && secondRoute == "reliable" && firstCode == secondCode
							if historicalSame {
								if e == nil {
									t.Fatal("historical receipt upgraded")
								}
							} else if e != nil {
								t.Fatal(e)
							}
							cmd, ok, e := f.db.GetCommand(ctx, "matrix")
							if e != nil || !ok {
								t.Fatal(e)
							}
							want := "succeeded"
							if firstCode != 0 {
								want = "failed"
							}
							if cmd.State != want {
								t.Fatalf("execution state changed: %s", cmd.State)
							}
							rec, e := q.Record(ctx, testTarget, "matrix", now, true)
							if e != nil {
								t.Fatal(e)
							}
							if firstCode != secondCode {
								if rec.DataState != "terminal_conflict" {
									t.Fatal(rec)
								}
								if inflight {
									if rec.DeliveryState != "inflight" {
										t.Fatal("inflight retracted", rec)
									}
								} else if rec.DeliveryState != "suppressed" {
									t.Fatal(rec)
								}
							}
							_, permit, e := q.AcquirePermit(ctx, "matrix", now)
							if e != nil {
								t.Fatal(e)
							}
							expect := firstCode == 0 && secondCode == 0 && !inflight
							if permit != expect {
								t.Fatalf("permit=%v expected=%v", permit, expect)
							}
							if firstRoute == "ordinary" && secondRoute == "reliable" {
								rows, e := f.db.QueryDump(ctx, `SELECT command_id FROM reliable_result_v1 WHERE command_id='matrix'`)
								if e != nil || len(rows) > 0 {
									t.Fatal("legacy binding upgraded", rows, e)
								}
							}
						})
					}
				}
			}
		}
	}
}
