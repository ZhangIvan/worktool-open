package gateway

import (
	"context"
	"sync"
)

// References cover holders AND waiters. Registry mutex is never held while
// waiting for a target. Gates belong to the Hub, not to a transport session.
type targetGate struct {
	token chan struct{}
	refs  int
}
type targetGateRegistry struct {
	mu      sync.Mutex
	entries map[string]*targetGate
}

func (r *targetGateRegistry) acquire(ctx context.Context, target string) (func(), error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	r.mu.Lock()
	if r.entries == nil {
		r.entries = make(map[string]*targetGate)
	}
	gate := r.entries[target]
	if gate == nil {
		gate = &targetGate{token: make(chan struct{}, 1)}
		r.entries[target] = gate
	}
	gate.refs++
	r.mu.Unlock()
	drop := func() {
		r.mu.Lock()
		defer r.mu.Unlock()
		gate.refs--
		if gate.refs == 0 && r.entries[target] == gate {
			delete(r.entries, target)
		}
	}
	select {
	case gate.token <- struct{}{}:
		// Cancellation racing admission must not enter the protected operation.
		if err := ctx.Err(); err != nil {
			<-gate.token
			drop()
			return nil, err
		}
		var once sync.Once
		return func() { once.Do(func() { <-gate.token; drop() }) }, nil
	case <-ctx.Done():
		drop()
		return nil, ctx.Err()
	}
}
