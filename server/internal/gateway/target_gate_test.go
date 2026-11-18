package gateway

import (
	"context"
	"errors"
	"runtime"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func waitGateRefs(t *testing.T, r *targetGateRegistry, target string, n int) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		r.mu.Lock()
		g := r.entries[target]
		got := 0
		if g != nil {
			got = g.refs
		}
		r.mu.Unlock()
		if got == n {
			return
		}
		runtime.Gosched()
	}
	t.Fatal("gate references did not reach expected value")
}
func TestTargetGateCancellationAndReclaim(t *testing.T) {
	var r targetGateRegistry
	ctx := context.Background()
	release, e := r.acquire(ctx, "same-target")
	if e != nil {
		t.Fatal(e)
	}
	wait, cancel := context.WithCancel(ctx)
	done := make(chan error, 1)
	go func() {
		unlock, e := r.acquire(wait, "same-target")
		if unlock != nil {
			unlock()
		}
		done <- e
	}()
	waitGateRefs(t, &r, "same-target", 2)
	cancel()
	select {
	case e = <-done:
		if !errors.Is(e, context.Canceled) {
			t.Fatal(e)
		}
	case <-time.After(time.Second):
		t.Fatal("cancel did not unblock waiter")
	}
	waitGateRefs(t, &r, "same-target", 1)
	// Cancellation before entry does not allocate another gate.
	_, e = r.acquire(wait, "other-target")
	if !errors.Is(e, context.Canceled) {
		t.Fatal(e)
	}
	release()
	release()
	waitGateRefs(t, &r, "same-target", 0)
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.entries) != 0 {
		t.Fatal("registry leaked")
	}
}
func TestTargetGateConcurrentReentryNoABA(t *testing.T) {
	var r targetGateRegistry
	var active [8]atomic.Int32
	var failures atomic.Int32
	var wg sync.WaitGroup
	for worker := 0; worker < 64; worker++ {
		wg.Add(1)
		go func(w int) {
			defer wg.Done()
			for i := 0; i < 100; i++ {
				k := (w + i) % 8
				release, e := r.acquire(context.Background(), string(rune('a'+k)))
				if e != nil {
					failures.Add(1)
					return
				}
				if active[k].Add(1) != 1 {
					failures.Add(1)
				}
				runtime.Gosched()
				if active[k].Add(-1) != 0 {
					failures.Add(1)
				}
				release()
			}
		}(worker)
	}
	done := make(chan struct{})
	go func() { wg.Wait(); close(done) }()
	select {
	case <-done:
	case <-time.After(10 * time.Second):
		t.Fatal("gate churn deadlocked")
	}
	if failures.Load() != 0 {
		t.Fatalf("mutual exclusion failures=%d", failures.Load())
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.entries) != 0 {
		t.Fatalf("gate entries leaked=%d", len(r.entries))
	}
}

func TestTargetGateCancelReleaseRaceAndSharedSession(t *testing.T) {
	var r targetGateRegistry
	oldSession := &v2Session{ID: "old-session", DeviceID: "shared-target"}
	newSession := &v2Session{ID: "new-session", DeviceID: "shared-target"}
	for i := 0; i < 200; i++ {
		release, e := r.acquire(context.Background(), oldSession.DeviceID)
		if e != nil {
			t.Fatal(e)
		}
		ctx, cancel := context.WithCancel(context.Background())
		done := make(chan error, 1)
		go func() {
			unlock, err := r.acquire(ctx, newSession.DeviceID)
			if unlock != nil {
				unlock()
			}
			done <- err
		}()
		waitGateRefs(t, &r, oldSession.DeviceID, 2)
		var wg sync.WaitGroup
		wg.Add(2)
		go func() { defer wg.Done(); cancel() }()
		go func() { defer wg.Done(); release() }()
		wg.Wait()
		select {
		case err := <-done:
			if err != nil && !errors.Is(err, context.Canceled) {
				t.Fatal(err)
			}
		case <-time.After(time.Second):
			t.Fatal("cancel-release race stuck")
		}
		r.mu.Lock()
		n := len(r.entries)
		r.mu.Unlock()
		if n != 0 {
			t.Fatalf("iteration %d leaked %d gates", i, n)
		}
	}
}
