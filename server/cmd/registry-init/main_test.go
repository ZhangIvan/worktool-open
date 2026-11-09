package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"database/sql"
	"errors"
	"strings"

	"cn.worktool.open/server/internal/store/sqlite"
	"os"
	"path/filepath"
	"testing"
)

func TestRegistryInitOnly(t *testing.T) {
	p := filepath.Join(t.TempDir(), "new.db")
	var out bytes.Buffer
	if e := run(context.Background(), []string{"-db", p, "-action", "create"}, &out); e != nil {
		t.Fatal(e)
	}
	if e := run(context.Background(), []string{"-db", p}, &out); e != nil {
		t.Fatal(e)
	}
	for _, args := range [][]string{{"-db", p, "-action", "register"}, {"-db", p, "-action", "list"}, {"-db", p, "-listen", ":9999"}, {"-db", p, "-issue-admin-token"}, {"-db", p, "-robot", "R"}} {
		if e := run(context.Background(), args, &out); e == nil {
			t.Fatal("unsupported product surface", args)
		}
	}
	missing := filepath.Join(t.TempDir(), "missing.db")
	if e := run(context.Background(), []string{"-db", missing}, &out); e == nil {
		t.Fatal("check created DB")
	}
	if _, e := os.Stat(missing); !os.IsNotExist(e) {
		t.Fatal("check changed disk", e)
	}
}

func TestRegistryInitAdmin6002ExplicitEmpty(t *testing.T) {
	ctx := context.Background()
	p := filepath.Join(t.TempDir(), "admin6002.db")
	var out bytes.Buffer
	args := []string{"-db", p, "-profile", "admin6002"}
	if e := run(ctx, append(args, "-action", "create"), &out); e != nil {
		t.Fatal(e)
	}
	if !strings.Contains(out.String(), "bootstrap remains unsupported") || !strings.Contains(out.String(), "does not establish service readiness") {
		t.Fatal("misleading readiness output", out.String())
	}
	if e := run(ctx, args, &out); e != nil {
		t.Fatal(e)
	}
	s, e := sqlite.OpenControlledAdminRegistry(ctx, p)
	if e != nil {
		t.Fatal(e)
	}
	if e = s.CheckAdminConfigured(ctx); !errors.Is(e, sqlite.ErrAdminMutationUnauthorized) {
		t.Fatal("fresh file must not be ready", e)
	}
	s.Close()
	// Inspect real application tables, not a CLI banner, for absence of bootstrap.
	db, e := sql.Open("sqlite", p)
	if e != nil {
		t.Fatal(e)
	}
	defer db.Close()
	var n int
	if e = db.QueryRow(`SELECT (SELECT count(*) FROM api_tokens)+(SELECT count(*) FROM devices)+(SELECT count(*) FROM pairing_codes)+(SELECT count(*) FROM device_sessions)+(SELECT count(*) FROM robot_registry_candidate)+(SELECT count(*) FROM registry_admission)`).Scan(&n); e != nil || n != 0 {
		t.Fatal("fresh profile populated application authority", n, e)
	}
	if e = run(ctx, append(args, "-action", "create"), &out); e == nil {
		t.Fatal("recreated existing file")
	}
}

func TestRegistryInitCrossProfileRefusal(t *testing.T) {
	ctx := context.Background()
	for _, profile := range []string{"registration6001", "admin6002"} {
		t.Run(profile, func(t *testing.T) {
			p := filepath.Join(t.TempDir(), "profile.db")
			var out bytes.Buffer
			if e := run(ctx, []string{"-db", p, "-profile", profile, "-action", "create"}, &out); e != nil {
				t.Fatal(e)
			}
			before, e := os.ReadFile(p)
			if e != nil {
				t.Fatal(e)
			}
			other := "admin6002"
			if profile == other {
				other = "registration6001"
			}
			for _, action := range []string{"check", "create"} {
				if e := run(ctx, []string{"-db", p, "-profile", other, "-action", action}, &out); e == nil {
					t.Fatal("cross-profile adoption", profile, other, action)
				}
			}
			after, e := os.ReadFile(p)
			if e != nil || sha256.Sum256(before) != sha256.Sum256(after) {
				t.Fatal("cross-profile attempt changed file", e)
			}
			if e := run(ctx, []string{"-db", p, "-profile", profile}, &out); e != nil {
				t.Fatal("original profile no longer checks", e)
			}
		})
	}
}

func TestRegistryInitAdmin6002NoExtraSurface(t *testing.T) {
	ctx := context.Background()
	for _, extra := range [][]string{{"-action", "register"}, {"-action", "list"}, {"-listen", ":9999"}, {"-issue-admin-token"}, {"-robot", "R"}, {"-seed"}, {"-token", "synthetic"}, {"-import", "synthetic"}} {
		p := filepath.Join(t.TempDir(), "missing.db")
		args := append([]string{"-db", p, "-profile", "admin6002"}, extra...)
		if e := run(ctx, args, &bytes.Buffer{}); e == nil {
			t.Fatal("extra surface accepted", extra)
		}
		if _, e := os.Stat(p); !os.IsNotExist(e) {
			t.Fatal("rejected arguments changed filesystem", e)
		}
	}
	for _, profile := range []string{"admin6002", "unknown", ""} {
		p := filepath.Join(t.TempDir(), "missing.db")
		if e := run(ctx, []string{"-db", p, "-profile", profile}, &bytes.Buffer{}); e == nil {
			t.Fatal("missing profile check succeeded", profile)
		}
		if _, e := os.Stat(p); !os.IsNotExist(e) {
			t.Fatal("check created database", e)
		}
	}
	p := filepath.Join(t.TempDir(), "unknown.db")
	if e := run(ctx, []string{"-db", p, "-profile", "unknown", "-action", "create"}, &bytes.Buffer{}); e == nil {
		t.Fatal("unknown profile created")
	}
	if _, e := os.Stat(p); !os.IsNotExist(e) {
		t.Fatal("unknown profile changed filesystem", e)
	}
}
