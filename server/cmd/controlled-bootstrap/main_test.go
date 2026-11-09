package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"cn.worktool.open/server/internal/store/sqlite"
)

// Public, fixed test entropy only. No test invokes main or crypto/rand.
func syntheticEntropy() io.Reader  { return bytes.NewReader(bytes.Repeat([]byte{0x53}, 32)) }
func syntheticToken() string       { return "wt_admin_" + strings.Repeat("53", 32) }
func argsFor(path string) []string { return []string{"-create-new-admin", "-db", path} }

func TestBootstrapCLIAtomicSynthetic(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "synthetic.db")
	var out bytes.Buffer
	if e := run(ctx, argsFor(path), &out, syntheticEntropy(), sqlite.BootstrapControlledAdminRegistry); e != nil {
		t.Fatal(e)
	}
	if out.String() != syntheticToken()+"\n" {
		t.Fatal("unexpected one-time output")
	}
	s, e := sqlite.OpenControlledAdminRegistry(ctx, path)
	if e != nil {
		t.Fatal(e)
	}
	defer s.Close()
	if e := s.AuthenticateAdmin(ctx, syntheticToken()); e != nil {
		t.Fatal(e)
	}
	data, e := os.ReadFile(path)
	if e != nil {
		t.Fatal(e)
	}
	if bytes.Contains(data, []byte(syntheticToken())) {
		t.Fatal("plaintext persisted")
	}
	out.Reset()
	if e := run(ctx, argsFor(path), &out, syntheticEntropy(), sqlite.BootstrapControlledAdminRegistry); !errors.Is(e, sqlite.ErrBootstrapPath) {
		t.Fatal(e)
	}
	if out.Len() != 0 {
		t.Fatal("duplicate emitted credential")
	}
}

func TestBootstrapCLIRejectsArguments(t *testing.T) {
	for _, args := range [][]string{nil, {"-db", "synthetic.db"}, {"-create-new-admin"}, {"-create-new-admin", "-db", "synthetic.db", "extra"}, {"-token", syntheticToken()}, {"-hash", syntheticToken()}, {"-entropy", syntheticToken()}, {"-reset"}, {"-profile", "6001"}} {
		called := false
		var out bytes.Buffer
		e := run(context.Background(), args, &out, syntheticEntropy(), func(context.Context, string, string) error { called = true; return nil })
		if e == nil || called || out.Len() != 0 {
			t.Fatalf("arguments not refused: %v", args)
		}
		if strings.Contains(e.Error(), syntheticToken()) {
			t.Fatal("secret echoed in parse error")
		}
	}
}

func TestBootstrapCLIEntropyFailure(t *testing.T) {
	path := filepath.Join(t.TempDir(), "synthetic.db")
	var out bytes.Buffer
	called := false
	e := run(context.Background(), argsFor(path), &out, bytes.NewReader([]byte("short synthetic")), func(context.Context, string, string) error { called = true; return nil })
	if e == nil || called || out.Len() != 0 {
		t.Fatal("entropy failure did not fail closed")
	}
	if _, e := os.Stat(path); !errors.Is(e, os.ErrNotExist) {
		t.Fatal("path created")
	}
}

type failingOutput struct {
	writes  int
	partial bool
}

func (w *failingOutput) Write(p []byte) (int, error) {
	w.writes++
	if w.partial {
		return len(p) - 1, nil
	}
	return 0, errors.New("writer detail must not leak")
}
func TestBootstrapCLIOutputFailureKeepsCreated(t *testing.T) {
	for _, partial := range []bool{false, true} {
		ctx := context.Background()
		path := filepath.Join(t.TempDir(), "synthetic.db")
		out := &failingOutput{partial: partial}
		e := run(ctx, argsFor(path), out, syntheticEntropy(), sqlite.BootstrapControlledAdminRegistry)
		if !errors.Is(e, errOutput) || out.writes != 1 {
			t.Fatalf("%v writes=%d", e, out.writes)
		}
		if strings.Contains(e.Error(), syntheticToken()) || strings.Contains(e.Error(), "writer detail") {
			t.Fatal("error leak")
		}
		s, e := sqlite.OpenControlledAdminRegistry(ctx, path)
		if e != nil {
			t.Fatal(e)
		}
		if e := s.AuthenticateAdmin(ctx, syntheticToken()); e != nil {
			t.Fatal(e)
		}
		s.Close()
	}
}

func TestBootstrapCLINoOutputBeforeCommit(t *testing.T) {
	var out bytes.Buffer
	for _, failure := range []error{sqlite.ErrBootstrapInput, sqlite.ErrBootstrapPath, sqlite.ErrBootstrapUncertain, errors.New(syntheticToken())} {
		e := run(context.Background(), argsFor("synthetic.db"), &out, syntheticEntropy(), func(_ context.Context, _ string, hash string) error {
			expected := sha256.Sum256([]byte(syntheticToken()))
			if hash != hex.EncodeToString(expected[:]) {
				t.Fatal("store did not receive only the expected hash")
			}
			if out.Len() != 0 {
				t.Fatal("credential emitted before commit")
			}
			return failure
		})
		if e == nil || out.Len() != 0 || strings.Contains(e.Error(), syntheticToken()) {
			t.Fatal("failed create leaked output")
		}
	}
}

type bootstrapCountingEntropy struct{ reads int }

func (r *bootstrapCountingEntropy) Read(p []byte) (int, error) { r.reads++; return 0, io.EOF }
func TestBootstrapCLIConsolePreflight(t *testing.T) {
	for _, check := range []func() error{nil, func() error { return errors.New("NUL/pipe/file/unsupported synthetic console") }} {
		entropy := &bootstrapCountingEntropy{}
		created := false
		var out bytes.Buffer
		e := runOnConsole(context.Background(), argsFor("synthetic.db"), &out, entropy, func(context.Context, string, string) error { created = true; return nil }, check)
		if e == nil || entropy.reads != 0 || created || out.Len() != 0 {
			t.Fatal("console failure touched entropy/create/output")
		}
		if strings.Contains(e.Error(), "NUL/pipe") {
			t.Fatal("console diagnostic was not redacted")
		}
	}
	checked := false
	var out bytes.Buffer
	e := runOnConsole(context.Background(), argsFor("synthetic.db"), &out, syntheticEntropy(), func(context.Context, string, string) error {
		if !checked {
			t.Fatal("created before console preflight")
		}
		return nil
	}, func() error { checked = true; return nil })
	if e != nil || out.String() != syntheticToken()+"\n" {
		t.Fatal("synthetic console success failed", e)
	}
}
