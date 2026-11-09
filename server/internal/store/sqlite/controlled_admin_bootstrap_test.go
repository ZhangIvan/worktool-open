package sqlite

import (
	"bytes"
	"context"
	"database/sql"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

const bootstrapSynthetic = "PUBLIC-SYNTHETIC-BOOTSTRAP-NOT-A-REAL-CREDENTIAL"

func TestControlledBootstrapAtomicProfile(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "synthetic.db")
	if err := BootstrapControlledAdminRegistry(ctx, path, controlledAdminHash(bootstrapSynthetic)); err != nil {
		t.Fatal(err)
	}
	s, err := OpenControlledAdminRegistry(ctx, path)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	if err := s.AuthenticateAdmin(ctx, bootstrapSynthetic); err != nil {
		t.Fatal(err)
	}
	if err := s.AuthenticateAdmin(ctx, "wrong-synthetic"); !errors.Is(err, ErrAdminMutationUnauthorized) {
		t.Fatal(err)
	}
	if err := s.Register(ctx, bootstrapSynthetic, "synthetic-robot", time.UnixMilli(5)); err != nil {
		t.Fatal(err)
	}
	db, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	var firstID, secondID, seq int64
	var kind, subject, detail string
	if err := db.QueryRow(`SELECT id,kind,subject,detail FROM audit_log ORDER BY id LIMIT 1`).Scan(&firstID, &kind, &subject, &detail); err != nil {
		t.Fatal(err)
	}
	if firstID != 1 || kind != "offline_admin_bootstrap" || subject != "local_initializer" || detail != "initial_admin; offline initialization, not authenticated user action" {
		t.Fatal("bootstrap audit mismatch")
	}
	if strings.Contains(detail, bootstrapSynthetic) || strings.Contains(detail, controlledAdminHash(bootstrapSynthetic)) {
		t.Fatal("audit contains credential material")
	}
	if err := db.QueryRow(`SELECT id FROM audit_log WHERE kind='admin_robot_registered'`).Scan(&secondID); err != nil || secondID != 2 {
		t.Fatalf("normal audit sequence mismatch: %d %v", secondID, err)
	}
	if err := db.QueryRow(`SELECT seq FROM sqlite_sequence WHERE name='audit_log'`).Scan(&seq); err != nil || seq != 2 {
		t.Fatalf("sqlite sequence mismatch: %d %v", seq, err)
	}
	var count int
	if err := db.QueryRow(`SELECT count(*) FROM api_tokens WHERE robot_id='admin' AND status='active' AND token_hash=? AND last_used_ms IS NULL`, controlledAdminHash(bootstrapSynthetic)).Scan(&count); err != nil || count != 1 {
		t.Fatalf("admin count=%d err=%v", count, err)
	}
	for _, table := range []string{"devices", "pairing_codes", "device_sessions", "commands", "outbox", "registry_admission", "registry_empty_parent"} {
		if err := db.QueryRow("SELECT count(*) FROM " + table).Scan(&count); err != nil || count != 0 {
			t.Fatalf("%s count=%d err=%v", table, count, err)
		}
	}
	for _, query := range []string{
		`INSERT INTO api_tokens(token_hash,robot_id,created_ms) VALUES('synthetic-other','admin',1)`,
		`UPDATE api_tokens SET status='revoked'`,
		`DELETE FROM api_tokens`,
		`INSERT INTO devices(device_id,paired_at,updated_at) VALUES('D',1,1)`,
	} {
		if _, err := db.Exec(query); err == nil {
			t.Fatalf("fence admitted %s", query)
		}
	}
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if bytes.Contains(data, []byte(bootstrapSynthetic)) {
		t.Fatal("plaintext persisted")
	}
}

func TestControlledBootstrapRefusesExistingAndSidecars(t *testing.T) {
	for _, kind := range []string{"empty", "legacy", "6001", "6002", "directory", "-wal", "-shm", "-journal"} {
		t.Run(kind, func(t *testing.T) {
			ctx := context.Background()
			path := filepath.Join(t.TempDir(), "synthetic.db")
			switch kind {
			case "6001":
				s, e := CreateControlledRegistry(ctx, path)
				if e != nil {
					t.Fatal(e)
				}
				s.Close()
			case "6002":
				s, e := CreateControlledAdminRegistry(ctx, path)
				if e != nil {
					t.Fatal(e)
				}
				s.Close()
			case "directory":
				if e := os.Mkdir(path, 0700); e != nil {
					t.Fatal(e)
				}
			case "-wal", "-shm", "-journal":
				if e := os.WriteFile(path+kind, []byte("synthetic-sidecar"), 0600); e != nil {
					t.Fatal(e)
				}
			default:
				if e := os.WriteFile(path, []byte(kind), 0600); e != nil {
					t.Fatal(e)
				}
			}
			before, _ := os.ReadFile(path)
			if e := BootstrapControlledAdminRegistry(ctx, path, controlledAdminHash(bootstrapSynthetic)); !errors.Is(e, ErrBootstrapPath) {
				t.Fatal(e)
			}
			after, _ := os.ReadFile(path)
			if !bytes.Equal(before, after) {
				t.Fatal("existing file changed")
			}
			if strings.HasPrefix(kind, "-") {
				if _, e := os.Stat(path); !errors.Is(e, os.ErrNotExist) {
					t.Fatal("sidecar path created")
				}
			}
		})
	}
}

func TestControlledBootstrapInput(t *testing.T) {
	good := filepath.Join(t.TempDir(), "synthetic.db")
	for _, path := range []string{"", ":memory:", "relative.db", good + "?mode=rwc", good + "#x", good + ":stream.db", filepath.Join(t.TempDir(), "wrong.sqlite")} {
		if e := BootstrapControlledAdminRegistry(context.Background(), path, controlledAdminHash(bootstrapSynthetic)); !errors.Is(e, ErrBootstrapInput) {
			t.Fatalf("path %q: %v", path, e)
		}
	}
	for _, hash := range []string{"", bootstrapSynthetic, strings.Repeat("z", 64), strings.ToUpper(controlledAdminHash(bootstrapSynthetic))} {
		if e := BootstrapControlledAdminRegistry(context.Background(), good, hash); !errors.Is(e, ErrBootstrapInput) {
			t.Fatal(e)
		}
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if e := BootstrapControlledAdminRegistry(ctx, good, controlledAdminHash(bootstrapSynthetic)); !errors.Is(e, ErrBootstrapInput) {
		t.Fatal(e)
	}
	if _, e := os.Stat(good); !errors.Is(e, os.ErrNotExist) {
		t.Fatal("invalid request created file")
	}
}

func TestControlledBootstrapRollbackAndUnknownCommit(t *testing.T) {
	for _, commit := range []bool{false, true} {
		name := "rollback"
		if commit {
			name = "commit_acknowledgement_lost"
		}
		t.Run(name, func(t *testing.T) {
			ctx := context.Background()
			path := filepath.Join(t.TempDir(), "synthetic.db")
			e := bootstrapControlledAdmin(ctx, path, controlledAdminHash(bootstrapSynthetic), func(c *sql.Conn) error {
				if commit {
					if _, err := c.ExecContext(ctx, "COMMIT"); err != nil {
						return err
					}
				}
				return errors.New("synthetic injected failure")
			})
			if !errors.Is(e, ErrBootstrapUncertain) {
				t.Fatal(e)
			}
			if _, e := os.Stat(path); e != nil {
				t.Fatal("reserved file missing", e)
			}
			if e := BootstrapControlledAdminRegistry(ctx, path, controlledAdminHash("another-synthetic")); !errors.Is(e, ErrBootstrapPath) {
				t.Fatal(e)
			}
			if commit {
				s, e := OpenControlledAdminRegistry(ctx, path)
				if e != nil {
					t.Fatal(e)
				}
				defer s.Close()
				if e := s.AuthenticateAdmin(ctx, bootstrapSynthetic); e != nil {
					t.Fatal(e)
				}
			} else {
				db, e := sql.Open("sqlite", path)
				if e != nil {
					t.Fatal(e)
				}
				defer db.Close()
				var n int
				if e := db.QueryRow("SELECT count(*) FROM sqlite_master").Scan(&n); e != nil || n != 0 {
					t.Fatalf("partial schema persisted: %d %v", n, e)
				}
			}
		})
	}
}

func TestControlledBootstrapConcurrentCreate(t *testing.T) {
	path := filepath.Join(t.TempDir(), "synthetic.db")
	var wg sync.WaitGroup
	results := make(chan error, 2)
	start := make(chan struct{})
	for i := 0; i < 2; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			<-start
			results <- BootstrapControlledAdminRegistry(context.Background(), path, controlledAdminHash(bootstrapSynthetic))
		}()
	}
	close(start)
	wg.Wait()
	close(results)
	success, refused := 0, 0
	for e := range results {
		if e == nil {
			success++
		} else if errors.Is(e, ErrBootstrapPath) {
			refused++
		} else {
			t.Fatal(e)
		}
	}
	if success != 1 || refused != 1 {
		t.Fatalf("success=%d refused=%d", success, refused)
	}
}

func TestControlledBootstrapWindowsAliases(t *testing.T) {
	root := t.TempDir()
	for _, component := range []string{"NUL.db", "CON.db", "prn.log", "AUX", "COM1.db", "COM9", "LPT1", "LPT9.db", "COM\u00b9.db", "LPT\u00b2.db", "LPT\u00b3.db", "CLOCK$", "CONIN$", "CONOUT$", "NUL .db", "parent.", "parent ", "bad|name", "bad\x01name"} {
		path := filepath.Join(root, component, "synthetic.db")
		if bootstrapSafeComponents(path) {
			t.Fatalf("ambiguous component allowed: %q", component)
		}
		if e := BootstrapControlledAdminRegistry(context.Background(), path, controlledAdminHash(bootstrapSynthetic)); !errors.Is(e, ErrBootstrapInput) {
			t.Fatalf("%q: %v", component, e)
		}
	}
	for _, component := range []string{"ordinary", "COM10", "LPT10", "NULL", "console", "synthetic.db"} {
		if !bootstrapSafeComponents(filepath.Join(root, component, "new.db")) {
			t.Fatalf("ordinary component rejected: %s", component)
		}
	}
}

type bootstrapFakeInfo struct {
	mode os.FileMode
	sys  any
}

func (f bootstrapFakeInfo) Name() string       { return "synthetic-parent" }
func (f bootstrapFakeInfo) Size() int64        { return 0 }
func (f bootstrapFakeInfo) Mode() os.FileMode  { return f.mode }
func (f bootstrapFakeInfo) ModTime() time.Time { return time.Time{} }
func (f bootstrapFakeInfo) IsDir() bool        { return f.mode.IsDir() }
func (f bootstrapFakeInfo) Sys() any           { return f.sys }

func TestControlledBootstrapParentInspection(t *testing.T) {
	root := t.TempDir()
	real, e := os.Lstat(root)
	if e != nil {
		t.Fatal(e)
	}
	path := filepath.Join(root, "synthetic-subdir", "new.db")
	normal := bootstrapFakeInfo{mode: os.ModeDir | 0700, sys: real.Sys()}
	calls := 0
	if e := bootstrapCheckParents(path, func(string) (os.FileInfo, error) { calls++; return normal, nil }); e != nil || calls < 2 {
		t.Fatalf("parent chain not checked: calls=%d err=%v", calls, e)
	}
	for _, kind := range []string{"symlink", "file", "missing", "nil"} {
		calls = 0
		e := bootstrapCheckParents(path, func(string) (os.FileInfo, error) {
			calls++
			if calls == 1 {
				return normal, nil
			}
			switch kind {
			case "symlink":
				return bootstrapFakeInfo{mode: os.ModeDir | os.ModeSymlink, sys: real.Sys()}, nil
			case "file":
				return bootstrapFakeInfo{mode: 0600, sys: real.Sys()}, nil
			case "missing":
				return nil, os.ErrNotExist
			default:
				return nil, nil
			}
		})
		if !errors.Is(e, ErrBootstrapPath) {
			t.Fatalf("unsafe parent %s accepted", kind)
		}
	}
}
