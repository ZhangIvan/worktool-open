package gateway

import (
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"errors"
	"fmt"
	"io"
	"log"
	"testing"
	"time"
)

// Unrelated results progress while a synthetic slow target holds dispatch.
// Real slow-reader deadline behavior is covered separately by slowclient_test.
func TestOrdinaryResultUnrelatedTargetProgressBounded(t *testing.T) {
	ctx := context.Background()
	db, err := sqlite.OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	machine := statemachine.Default()
	pipeline := scheduler.New(db, machine)
	h := New(db, pipeline, machine, log.New(io.Discard, "", 0))
	const commands = 32
	for i := 0; i < commands; i++ {
		if err = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: fmt.Sprint("contention-", i), Target: fmt.Sprint("target-", i), CommandType: 203, Payload: `{"type":203}`, State: "dispatched", CreatedAt: time.Now()}); err != nil {
			t.Fatal(err)
		}
	}
	type result struct {
		state     string
		err       error
		cancelled bool
	}
	done := make(chan result, commands*2+1)
	started := make(chan struct{}, commands*2+1)
	h.flushMu.Lock()
	releaseSlow, err := h.dispatchGates.acquire(ctx, "synthetic-slow-target")
	if err != nil {
		h.flushMu.Unlock()
		t.Fatal(err)
	}
	locked := true
	defer func() {
		if locked {
			releaseSlow()
			h.flushMu.Unlock()
		}
	}()
	for i := 0; i < commands; i++ {
		for duplicate := 0; duplicate < 2; duplicate++ {
			go func(i int) {
				started <- struct{}{}
				state, e := h.handleOrdinaryResultAfterDispatch(ctx, fmt.Sprint("target-", i), fmt.Sprint("contention-", i), &wire.ExecResult{Type: 203, ErrorCode: 201011})
				done <- result{state: state, err: e}
			}(i)
		}
	}
	cancelled, cancel := context.WithCancel(ctx)
	cancel()
	go func() {
		started <- struct{}{}
		state, e := h.handleOrdinaryResultAfterDispatch(cancelled, "target-0", "contention-0", &wire.ExecResult{Type: 203, ErrorCode: 201011})
		done <- result{state: state, err: e, cancelled: true}
	}()
	for i := 0; i < commands*2+1; i++ {
		<-started
	}
	released := time.Now()
	deadline := time.NewTimer(5 * time.Second)
	defer deadline.Stop()
	for i := 0; i < commands*2+1; i++ {
		select {
		case r := <-done:
			if r.cancelled {
				if !errors.Is(r.err, context.Canceled) {
					t.Fatalf("cancelled result: %+v", r)
				}
			} else if r.err != nil || r.state != "failed" {
				t.Fatalf("ordinary result: %+v", r)
			}
		case <-deadline.C:
			t.Fatal("bounded contention did not drain")
		}
	}
	for i := 0; i < commands; i++ {
		c, ok, e := db.GetCommand(ctx, fmt.Sprint("contention-", i))
		if e != nil || !ok || c.State != "failed" {
			t.Fatalf("command %d lost terminal state", i)
		}
	}
	rows, e := db.QueryDump(ctx, `SELECT count(*) FROM command_events WHERE to_state='failed'`)
	if e != nil {
		t.Fatal(e)
	}
	if len(rows) != 1 || len(rows[0]) != 1 || rows[0][0] != "32" {
		t.Fatalf("duplicate terminal transitions: %v", rows)
	}
	releaseSlow()
	h.flushMu.Unlock()
	locked = false
	h.dispatchGates.mu.Lock()
	remaining := len(h.dispatchGates.entries)
	h.dispatchGates.mu.Unlock()
	if remaining != 0 {
		t.Fatalf("leaked gates: %d", remaining)
	}
	t.Logf("commands=%d duplicate_results=%d cancelled=1 unrelated_drain_ms=%d gates_remaining=%d", commands, commands, time.Since(released).Milliseconds(), remaining)
}
