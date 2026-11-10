package gateway

import "sync"

// Only lifecycle event ordering is serialized per device. Slow local hooks do
// not hold the Hub registry lock or prevent unrelated devices from progressing.
// Entries are reference-counted across waiters, so idle devices leave no map row.
type sessionLifecycleLock struct {
	mu   sync.Mutex
	refs int
}

func (h *Hub) lockSessionLifecycle(device string) func() {
	h.mu.Lock()
	if h.lifecycleLocks == nil {
		h.lifecycleLocks = make(map[string]*sessionLifecycleLock)
	}
	l := h.lifecycleLocks[device]
	if l == nil {
		l = &sessionLifecycleLock{}
		h.lifecycleLocks[device] = l
	}
	l.refs++
	h.mu.Unlock()
	l.mu.Lock()
	return func() {
		l.mu.Unlock()
		h.mu.Lock()
		l.refs--
		if l.refs == 0 {
			delete(h.lifecycleLocks, device)
		}
		h.mu.Unlock()
	}
}
