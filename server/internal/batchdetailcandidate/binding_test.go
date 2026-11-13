package batchdetailcandidate

import (
	"context"
	"database/sql"
	"encoding/json"
	"strings"
	"testing"

	"cn.worktool.open/server/internal/store/sqlite"
)

// Only a synthetic in-memory table. No Open/Migrate, real DB, gateway, scheduler,
// receipt authentication, JCS, canonicalization, reliable or replay execution.
func bindingFixture(t *testing.T, typ int) (*sql.DB, ReceiptContext, []byte) {
	t.Helper()
	db, err := sql.Open("sqlite", ":memory:")
	if err != nil {
		t.Fatal(err)
	}
	db.SetMaxOpenConns(1)
	t.Cleanup(func() { db.Close() })
	_, err = db.Exec(`CREATE TABLE commands(command_id TEXT PRIMARY KEY,target TEXT,command_type INTEGER,payload TEXT,state TEXT,epoch INTEGER,seq INTEGER,event_id TEXT,risk_class TEXT,dry_run INTEGER,created_at INTEGER,dispatched_at INTEGER,ack_deadline INTEGER,terminal_at INTEGER,terminal_state TEXT,batch_id TEXT NOT NULL DEFAULT '',child_key TEXT NOT NULL DEFAULT '',revision INTEGER NOT NULL DEFAULT 0,sort_key INTEGER NOT NULL DEFAULT 0)`)
	if err != nil {
		t.Fatal(err)
	}
	payload := `{"type":229,"nameList":["",7," ",null],"weworkMessageList":[null,7,{"receivedContent":" "},{"receivedContent":"unit-a"},{"fileUrl":"synthetic"}]}`
	if typ == 238 {
		payload = `{"type":238,"titleList":["",7," ",null],"receivedContent":"[\"unit-a\",null,7,\" \",\"unit-b\"]"}`
	}
	_, err = db.Exec(`INSERT INTO commands(command_id,target,command_type,payload,state,epoch,seq,event_id,risk_class,dry_run,created_at,dispatched_at,ack_deadline,terminal_at,terminal_state) VALUES ('cmd-a','device-a',?,?,'running',1,1,'event-a','L1',0,1,2,3,NULL,NULL)`, typ, payload)
	if err != nil {
		t.Fatal(err)
	}
	d := fixture()
	d.CommandType = typ
	return db, ReceiptContext{true, "device-a", "cmd-a", typ, "failed"}, encoded(d)
}
func invokeBinding(t *testing.T, db *sql.DB, rc ReceiptContext, id string, raw []byte, code int, enabled bool) (*BoundDetail, string) {
	t.Helper()
	tx, err := db.BeginTx(context.Background(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	// GetCommandForUpdate uses only the explicit tx; zero DB is no replacement
	// implementation and does not open an alternate authentication entry point.
	return (BindingOptions{enabled}).BindTx(context.Background(), &sqlite.DB{}, tx, rc, id, raw, code)
}
func TestBindingNormalized229And238(t *testing.T) {
	for _, typ := range []int{229, 238} {
		t.Run(string(rune(typ)), func(t *testing.T) {
			db, rc, raw := bindingFixture(t, typ)
			got, status := invokeBinding(t, db, rc, "cmd-a", raw, 201001, true)
			if status != "ACCEPTED" || got.CommandID != "cmd-a" || got.DeviceID != "device-a" || got.Detail.TargetCount != 2 || got.Detail.UnitCount != 2 {
				t.Fatal(status, got)
			}
			// UNKNOWN is a cell state, not a prohibition on aggregate terminal success.
			d := fixture()
			d.CommandType = typ
			for i := range d.Cells {
				d.Cells[i].State = "UNKNOWN"
				d.Cells[i].ErrorCode = 0
			}
			rc.TerminalState = "succeeded"
			if _, s := invokeBinding(t, db, rc, "cmd-a", encoded(d), 0, true); s != "ACCEPTED" {
				t.Fatal(s)
			}
			var state string
			db.QueryRow(`SELECT state FROM commands`).Scan(&state)
			if state != "running" {
				t.Fatal(state)
			}
		})
	}
}
func TestBindingContextAndLegacyIsolation(t *testing.T) {
	db, rc, raw := bindingFixture(t, 238)
	for _, tc := range []struct {
		name    string
		edit    func(*ReceiptContext)
		id      string
		raw     []byte
		code    int
		enabled bool
		want    string
	}{
		{"default-off", nil, "cmd-a", raw, 201001, false, "DISABLED"},
		{"old-client", nil, "cmd-a", nil, 201001, true, "ABSENT"},
		{"missing-explicit-id-no-fallback", nil, "", raw, 201001, true, "REJECTED"},
		{"other-command-same-shape", nil, "cmd-b", raw, 201001, true, "REJECTED"},
		{"untrusted", func(c *ReceiptContext) { c.Verified = false }, "cmd-a", raw, 201001, true, "REJECTED"},
		{"other-device", func(c *ReceiptContext) { c.DeviceID = "device-b" }, "cmd-a", raw, 201001, true, "REJECTED"},
		{"v1", func(c *ReceiptContext) { c.DeviceID = "v1:robot" }, "cmd-a", raw, 201001, true, "REJECTED"},
		{"other-type", func(c *ReceiptContext) { c.CommandType = 229 }, "cmd-a", raw, 201001, true, "REJECTED"},
		{"other-context-command", func(c *ReceiptContext) { c.CommandID = "cmd-b" }, "cmd-a", raw, 201001, true, "REJECTED"},
		{"terminal-mismatch", func(c *ReceiptContext) { c.TerminalState = "succeeded" }, "cmd-a", raw, 201001, true, "REJECTED"},
		{"nonterminal", func(c *ReceiptContext) { c.TerminalState = "running" }, "cmd-a", raw, 201001, true, "REJECTED"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			c := rc
			if tc.edit != nil {
				tc.edit(&c)
			}
			got, s := invokeBinding(t, db, c, tc.id, tc.raw, tc.code, tc.enabled)
			if got != nil || s != tc.want {
				t.Fatal(s, got)
			}
		})
	}
}
func TestBindingStoredOwnershipAndState(t *testing.T) {
	for _, change := range []string{
		`target='device-b'`, `command_type=229`, `state='queued'`, `state='succeeded'`, `state='failed'`, `state='cancelled'`, `state='paused'`, `state='invented'`, `dry_run=1`, `terminal_state='succeeded'`, `terminal_at=9`,
		`payload='{"type":238,"titleList":["one"],"receivedContent":"[\"a\",\"b\"]"}'`,
		`payload='{"type":229,"titleList":["one","two"],"receivedContent":"[\"a\",\"b\"]"}'`,
	} {
		t.Run(change, func(t *testing.T) {
			db, rc, raw := bindingFixture(t, 238)
			if _, err := db.Exec(`UPDATE commands SET ` + change); err != nil {
				t.Fatal(err)
			}
			if got, s := invokeBinding(t, db, rc, "cmd-a", raw, 201001, true); s != "REJECTED" || got != nil {
				t.Fatal(s, got)
			}
		})
	}
	db, rc, raw := bindingFixture(t, 238)
	db.Exec(`UPDATE commands SET state='execution_unknown',terminal_state='execution_unknown',terminal_at=9`)
	if _, s := invokeBinding(t, db, rc, "cmd-a", raw, 201001, true); s != "ACCEPTED" {
		t.Fatal(s)
	}
	db.Exec(`DELETE FROM commands`)
	if _, s := invokeBinding(t, db, rc, "cmd-a", raw, 201001, true); s != "REJECTED" {
		t.Fatal(s)
	}
}
func TestBindingStrictDetailMetadata(t *testing.T) {
	db, rc, raw := bindingFixture(t, 238)
	for _, pair := range [][2]string{
		{`"version":1`, `"version":2`}, {`"version":1`, `"version":1,"version":1`},
		{`"unitCount":2`, `"unitCount":2.0`}, {`"unitCount":2`, `"unitCount":257`},
		{`"unitCount":2`, `"unitCount":1`}, {`"state":"UNKNOWN"`, `"state":"DELIVERED"`},
		{`"coverage":"COMPLETE"`, `"coverage":"COMPLETE","private":"text"`},
	} {
		modified := []byte(strings.Replace(string(raw), pair[0], pair[1], 1))
		got, s := invokeBinding(t, db, rc, "cmd-a", modified, 201001, true)
		if got != nil || (s != "REJECTED" && s != "UNSUPPORTED") {
			t.Fatal(pair, s)
		}
	}
	if _, s := invokeBinding(t, db, rc, "cmd-a", []byte(strings.Repeat(" ", MaxBytes+1)), 201001, true); s != "REJECTED" {
		t.Fatal(s)
	}
}
func TestBindingNormalizationEdges(t *testing.T) {
	for _, tc := range []struct {
		payload             string
		typ, targets, units int
		valid               bool
	}{
		{`{"type":229,"nameList":[""," ","dup","dup",4],"weworkMessageList":[{},null,[],{"receivedContent":"\u0085"},{"receivedContent":"\u00a0"},{"fileUrl":"x"}]}`, 229, 4, 2, true},
		{`{"type":238,"titleList":[""," ","dup","dup",4],"receivedContent":"[\"\u0085\",\"\u00a0\",\"x\",4]"}`, 238, 4, 2, true},
		{`{"type":238,"titleList":["x"],"receivedContent":"[\"x\",\" \" ]"}`, 238, 0, 0, false},
		{`{"type":238,"titleList":["x"],"receivedContent":["a","b"]}`, 238, 0, 0, false},
		{`{"type":238,"type":238}`, 238, 0, 0, false},
	} {
		a, b, ok := normalizedDimensions([]byte(tc.payload), tc.typ)
		if ok != tc.valid || ok && (a != tc.targets || b != tc.units) {
			t.Fatal(tc, a, b, ok)
		}
	}
	for _, s := range []string{"", " ", "\t\n", "\u001c", "\u00a0", "\u202f", "\u3000"} {
		if !kotlinBlank(s) {
			t.Fatal(s)
		}
	}
	if kotlinBlank("\u0085") {
		t.Fatal("NEL differs from Kotlin")
	}
}
func TestBindingReadUseBoundary(t *testing.T) {
	db, rc, raw := bindingFixture(t, 238)
	first, s := invokeBinding(t, db, rc, "cmd-a", raw, 201001, true)
	if s != "ACCEPTED" {
		t.Fatal(s)
	}
	// Sequential change demonstrates why a previous accepted snapshot is NOT a
	// reusable admission token. This is not a concurrent-writer isolation proof.
	db.Exec(`UPDATE commands SET target='device-b'`)
	if _, s := invokeBinding(t, db, rc, "cmd-a", raw, 201001, true); s != "REJECTED" {
		t.Fatal(s)
	}
	if first.DeviceID != "device-a" {
		t.Fatal("snapshot unexpectedly mutated")
	}
	b, _ := json.Marshal(first.Detail)
	if strings.Contains(string(b), "device") || strings.Contains(string(b), "cmd-a") {
		t.Fatal("detail leaks binding identifiers")
	}
}

// Direct helper branches only; no production transaction or authentication chain.
func TestBindingDirectBranches(t *testing.T) {
	for _, name := range []string{"nil-db", "nil-tx", "cancelled-context", "closed-tx", "dispatched", "acked", "duplicate-nested-item"} {
		t.Run(name, func(t *testing.T) {
			typ := 238
			if name == "duplicate-nested-item" {
				typ = 229
			}
			db, rc, raw := bindingFixture(t, typ)
			want := "REJECTED"
			if name == "dispatched" || name == "acked" {
				if _, err := db.Exec(`UPDATE commands SET state=?`, name); err != nil {
					t.Fatal(err)
				}
				want = "ACCEPTED"
			}
			if name == "duplicate-nested-item" {
				// Both last-key-wins and first-key-wins would retain two units. Only
				// rejecting the duplicate object key prevents accepting this payload.
				payload := `{"type":229,"nameList":["one","two"],"weworkMessageList":[{"receivedContent":"a","receivedContent":"b"},{"receivedContent":"c"}]}`
				if _, err := db.Exec(`UPDATE commands SET payload=?`, payload); err != nil {
					t.Fatal(err)
				}
			}
			tx, err := db.BeginTx(context.Background(), nil)
			if err != nil {
				t.Fatal(err)
			}
			defer tx.Rollback()
			ctx := context.Background()
			store := &sqlite.DB{}
			argTx := tx
			switch name {
			case "nil-db":
				store = nil
			case "nil-tx":
				argTx = nil
			case "cancelled-context":
				var cancel context.CancelFunc
				ctx, cancel = context.WithCancel(ctx)
				cancel()
			case "closed-tx":
				if err := tx.Rollback(); err != nil {
					t.Fatal(err)
				}
			}
			got, status := (BindingOptions{Enabled: true}).BindTx(ctx, store, argTx, rc, "cmd-a", raw, 201001)
			if status != want {
				t.Fatalf("status=%s want=%s", status, want)
			}
			if want == "REJECTED" && got != nil {
				t.Fatal("rejected metadata returned")
			}
			if want == "ACCEPTED" && (got == nil || got.CommandID != "cmd-a" || got.Detail.TargetCount != 2 || got.Detail.UnitCount != 2) {
				t.Fatal(got)
			}
		})
	}
}
