package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"math"
	"reflect"
	"sync"
	"testing"
	"time"
)

func bindingCurrent(t *testing.T, s *ControlledAdminRegistry, robot string) BindingPrecondition {
	t.Helper()
	items, err := s.List(context.Background(), testControlledBearer)
	if err != nil {
		t.Fatal(err)
	}
	for _, r := range items {
		if r.RobotID == robot {
			return BindingPrecondition{DeviceID: r.DeviceID, Revision: r.BindingRevision}
		}
	}
	t.Fatal("robot not found", robot)
	return BindingPrecondition{}
}

// Existing business tests explicitly read a fresh snapshot before their intended
// write. Production has no automatic fresh-snapshot retry or unguarded Bind API.
func controlledBindCurrent(t *testing.T, s *ControlledAdminRegistry, ctx context.Context, raw, robot, device string, unbind bool, at time.Time) (bool, error) {
	t.Helper()
	r, e := s.Bind(ctx, raw, robot, device, unbind, at, bindingCurrent(t, s, robot))
	return r.Changed, e
}

func TestControlledBindingCASStaleAndABA(t *testing.T) {
	s, _ := controlledFixture(t, "succeeded", "delivered")
	ctx, at := context.Background(), time.UnixMilli(90)
	mutate := func(device string, unbind bool) ControlledBindingResult {
		r, err := s.Bind(ctx, testControlledBearer, "B", device, unbind, at, bindingCurrent(t, s, "B"))
		if err != nil || !r.Changed {
			t.Fatal(r, err)
		}
		return r
	}
	first := mutate("D", false)
	old := bindingCurrent(t, s, "B")
	mutate("", true)
	second := mutate("OTHER", false)
	if second.BindingRevision == first.BindingRevision {
		t.Fatal("same-millisecond revision reused")
	}
	if r, err := s.Bind(ctx, testControlledBearer, "B", "", true, at, old); err != ErrBindingStale || r != (ControlledBindingResult{}) {
		t.Fatal("stale page unbound replacement", r, err)
	}
	if bindingCurrent(t, s, "B").DeviceID != "OTHER" {
		t.Fatal("replacement changed")
	}
	mutate("", true)
	mutate("D", false)
	if r, err := s.Bind(ctx, testControlledBearer, "B", "", true, at, old); err != ErrBindingStale || r != (ControlledBindingResult{}) {
		t.Fatal("ABA accepted", r, err)
	}
	current := bindingCurrent(t, s, "B")
	if r, err := s.Bind(ctx, testControlledBearer, "B", "D", false, at, current); err != nil || r.Changed || r.BindingRevision != current.Revision {
		t.Fatal("same-device no-op changed revision", r, err)
	}
	mutate("", true)
	current = bindingCurrent(t, s, "B")
	if r, err := s.Bind(ctx, testControlledBearer, "B", "", true, at, current); err != nil || r.Changed || r.BindingRevision != current.Revision {
		t.Fatal("empty no-op changed revision", r, err)
	}
}

func TestControlledBindingCASConcurrent(t *testing.T) {
	s, raw := controlledFixture(t, "succeeded", "delivered")
	var seq int
	var name, path string
	if e := raw.QueryRow(`PRAGMA database_list`).Scan(&seq, &name, &path); e != nil {
		t.Fatal(e)
	}
	other, e := OpenControlledAdminRegistry(context.Background(), path)
	if e != nil {
		t.Fatal(e)
	}
	defer other.Close()
	expected := bindingCurrent(t, s, "B")
	start := make(chan struct{})
	var wg sync.WaitGroup
	type outcome struct {
		result ControlledBindingResult
		err    error
	}
	out := make(chan outcome, 2)
	for i, target := range []string{"D", "OTHER"} {
		writer := []*ControlledAdminRegistry{s, other}[i]
		wg.Add(1)
		go func(writer *ControlledAdminRegistry, device string) {
			defer wg.Done()
			<-start
			r, e := writer.Bind(context.Background(), testControlledBearer, "B", device, false, time.UnixMilli(99), expected)
			out <- outcome{r, e}
		}(writer, target)
	}
	close(start)
	wg.Wait()
	close(out)
	changed, stale := 0, 0
	for x := range out {
		if x.err == nil && x.result.Changed {
			changed++
		} else if x.err == ErrBindingStale && x.result == (ControlledBindingResult{}) {
			stale++
		} else {
			t.Fatal(x)
		}
	}
	if changed != 1 || stale != 1 {
		t.Fatal(changed, stale)
	}
	var audits, admissions int
	if e := raw.QueryRow(`SELECT (SELECT COUNT(*) FROM audit_log WHERE kind='admin_robot_bound' AND subject='B'),(SELECT COUNT(*) FROM registry_admission)`).Scan(&audits, &admissions); e != nil || audits != 1 || admissions != 0 {
		t.Fatal(audits, admissions, e)
	}
}

func TestControlledBindingCASRevisionScope(t *testing.T) {
	s, _ := controlledFixture(t, "succeeded", "delivered")
	ctx, at := context.Background(), time.UnixMilli(7)
	if _, e := s.Bind(ctx, testControlledBearer, "B", "D", false, at, bindingCurrent(t, s, "B")); e != nil {
		t.Fatal(e)
	}
	before := bindingCurrent(t, s, "B")
	if e := s.Register(ctx, testControlledBearer, "NEW", at); e != nil {
		t.Fatal(e)
	}
	if bindingCurrent(t, s, "NEW").Revision != "0" {
		t.Fatal("registration changed binding revision")
	}
	if _, e := s.Bind(ctx, testControlledBearer, "A", "OTHER", false, at, bindingCurrent(t, s, "A")); e != nil {
		t.Fatal(e)
	}
	if bindingCurrent(t, s, "B") != before {
		t.Fatal("unrelated audit changed binding revision")
	}
}

func TestControlledBindingCASRejectsPreconditions(t *testing.T) {
	s, raw := controlledFixture(t, "succeeded", "delivered")
	for _, tc := range []struct {
		value string
		valid bool
	}{{"0", true}, {"1", true}, {"9007199254740993", true}, {"9223372036854775807", true}, {"", false}, {"01", false}, {"-1", false}, {"+1", false}, {"1.0", false}, {" 1", false}, {"9223372036854775808", false}, {"1e2", false}} {
		if ValidBindingRevision(tc.value) != tc.valid {
			t.Fatal(tc)
		}
	}
	for _, expected := range []BindingPrecondition{{Revision: ""}, {Revision: "01"}, {DeviceID: "wrong", Revision: "0"}, {Revision: "1"}} {
		r, err := s.Bind(context.Background(), testControlledBearer, "B", "D", false, time.UnixMilli(1), expected)
		if err == nil || r != (ControlledBindingResult{}) {
			t.Fatal(r, err)
		}
	}
	var n int
	if e := raw.QueryRow(`SELECT (SELECT COUNT(*) FROM registry_admission)+(SELECT COUNT(*) FROM audit_log)`).Scan(&n); e != nil || n != 0 {
		t.Fatal("rejected write left rows", n, e)
	}
}

func TestControlledBindingCASLargeRevisionAndRollback(t *testing.T) {
	s, raw := controlledFixture(t, "succeeded", "delivered")
	ctx, at := context.Background(), time.UnixMilli(2)
	if _, e := s.Bind(ctx, testControlledBearer, "B", "D", false, at, bindingCurrent(t, s, "B")); e != nil {
		t.Fatal(e)
	}
	if _, e := raw.Exec(`UPDATE sqlite_sequence SET seq=? WHERE name='audit_log'`, int64(9007199254740992)); e != nil {
		t.Fatal(e)
	}
	r, e := s.Bind(ctx, testControlledBearer, "B", "", true, at, bindingCurrent(t, s, "B"))
	if e != nil || r.BindingRevision != "9007199254740993" {
		t.Fatal(r, e)
	}
	if _, e = s.Bind(ctx, testControlledBearer, "B", "D", false, at, bindingCurrent(t, s, "B")); e != nil {
		t.Fatal(e)
	}
	before := bindingCurrent(t, s, "B")
	if _, e = raw.Exec(`UPDATE sqlite_sequence SET seq=? WHERE name='audit_log'`, int64(math.MaxInt64)); e != nil {
		t.Fatal(e)
	}
	r, e = s.Bind(ctx, testControlledBearer, "B", "", true, at, before)
	if !errors.Is(e, ErrRobotBindingBlocked) || r != (ControlledBindingResult{}) || !reflect.DeepEqual(bindingCurrent(t, s, "B"), before) {
		t.Fatal("audit failure did not roll back", r, e)
	}
}

func TestControlledBindingCASMalformedHistory(t *testing.T) {
	for _, id := range []int64{0, -1} {
		s, _ := controlledFixture(t, "succeeded", "delivered")
		err := s.storage.transaction(context.Background(), func(c *sql.Conn) error {
			return controlledAdminGrant(context.Background(), c, controlledAdminHash(testControlledBearer), "unbind", "B", "D", time.UnixMilli(3), func() error {
				_, e := c.ExecContext(context.Background(), `INSERT INTO audit_log(id,kind,subject,detail,at) VALUES(?,'admin_robot_unbound','B','deviceId=D',3)`, id)
				return e
			})
		})
		if err != nil {
			t.Fatal(err)
		}
		if _, err = s.List(context.Background(), testControlledBearer); !errors.Is(err, ErrRobotBindingBlocked) {
			t.Fatal("nonpositive event adopted", id, err)
		}
	}
}
