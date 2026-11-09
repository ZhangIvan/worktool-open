package main

import (
	"bytes"
	"context"
	"errors"
	"io"
	"testing"
)

func TestControlledBootstrapProfileSelectionSynthetic(t *testing.T) {
	for _, profile := range []string{"", "-profile=6003"} {
		oldCalls, newCalls := 0, 0
		old := func(context.Context, string, string) error { oldCalls++; return nil }
		fresh := func(context.Context, string, string) error { newCalls++; return nil }
		args := []string{"-create-new-admin", "-db=public-synthetic-fake.db"}
		if profile != "" {
			args = append(args, profile)
		}
		// Fixed public bytes and fake create; no real console/store/entropy calls.
		err := runSelectedProfile(context.Background(), args, io.Discard, bytes.NewReader(bytes.Repeat([]byte{0x41}, 32)), old, fresh, func() error { return nil })
		if err != nil {
			t.Fatal(err)
		}
		if profile == "" && (oldCalls != 1 || newCalls != 0) || profile != "" && (oldCalls != 0 || newCalls != 1) {
			t.Fatal("wrong creator")
		}
	}
	for _, args := range [][]string{
		{"-create-new-admin", "-db=public-synthetic-fake.db", "-profile=6003", "--"},
		{"-profile=6003", "-create-new-admin", "-db", "public-synthetic-fake.db"},
		{"-create-new-admin", "--db", "public-synthetic-fake.db", "--profile=6003"},
	} {
		oldCalls, newCalls := 0, 0
		old := func(context.Context, string, string) error { oldCalls++; return nil }
		fresh := func(context.Context, string, string) error { newCalls++; return nil }
		err := runSelectedProfile(context.Background(), args, io.Discard, bytes.NewReader(bytes.Repeat([]byte{0x41}, 32)), old, fresh, func() error { return nil })
		if err != nil || oldCalls != 0 || newCalls != 1 {
			t.Fatalf("profile before boundary failed: err=%v old=%d new=%d", err, oldCalls, newCalls)
		}
	}
	// These are string values, not option selections. Preserve original6002
	// parser semantics; the real creator would separately reject these paths.
	for _, args := range [][]string{
		{"-create-new-admin", "-db", "-profile=6003"},
		{"-create-new-admin", "--db", "-profile=6003"},
		{"-create-new-admin", "-db=-profile=6003"},
		{"-create-new-admin", "-db=public-synthetic-fake.db", "--"},
	} {
		oldCalls, newCalls, originalCalls := 0, 0, 0
		oldPath, originalPath := "", ""
		old := func(_ context.Context, path, _ string) error { oldCalls++; oldPath = path; return nil }
		fresh := func(context.Context, string, string) error { newCalls++; return nil }
		original := func(_ context.Context, path, _ string) error { originalCalls++; originalPath = path; return nil }
		err := runSelectedProfile(context.Background(), args, io.Discard, bytes.NewReader(bytes.Repeat([]byte{0x41}, 32)), old, fresh, func() error { return nil })
		originalErr := runOnConsole(context.Background(), args, io.Discard, bytes.NewReader(bytes.Repeat([]byte{0x41}, 32)), original, func() error { return nil })
		if (err == nil) != (originalErr == nil) || newCalls != 0 || oldCalls != originalCalls || oldPath != originalPath {
			t.Fatalf("original6002 semantics changed: err=%v original=%v old=%d new=%d", err, originalErr, oldCalls, newCalls)
		}
	}
}

func TestControlledBootstrapProfileRejectsBeforeCreationSynthetic(t *testing.T) {
	// Exact independent-review red assertion, retained in the existing named
	// production test. Public fixed bytes and fake creators only.
	{
		calls := 0
		create := func(context.Context, string, string) error { calls++; return nil }
		args := []string{"-create-new-admin", "-db=public-synthetic-fake.db", "--", "-profile=6003"}
		err := runSelectedProfile(context.Background(), args, io.Discard, bytes.NewReader(bytes.Repeat([]byte{0x41}, 32)), create, create, func() error { return nil })
		if err == nil || calls != 0 {
			t.Fatalf("profile after terminator reached fake creator: err=%v calls=%d", err, calls)
		}
	}
	for _, args := range [][]string{
		{"-create-new-admin", "-db=public-synthetic-fake.db", "positional", "-profile=6003"},
		{"-create-new-admin", "-db=public-synthetic-fake.db", "-", "-profile=6003"},
		{"-profile=6003", "-create-new-admin", "-db=public-synthetic-fake.db", "--", "-profile=6003"},
		{"-create-new-admin", "-db", "-profile=6003", "public-synthetic-fake.db"},
	} {
		calls := 0
		create := func(context.Context, string, string) error { calls++; return nil }
		err := runSelectedProfile(context.Background(), args, io.Discard, bytes.NewReader(bytes.Repeat([]byte{0x41}, 32)), create, create, func() error { return nil })
		if err == nil || calls != 0 {
			t.Fatalf("profile parsing crossed boundary: err=%v calls=%d", err, calls)
		}
	}
	for _, args := range [][]string{{"-profile=6002"}, {"-profile"}, {"---profile=6003"}, {"-profile=6003", "-profile=6003"}, {"-profile=6003", "-issue-admin-token"}} {
		calls := 0
		create := func(context.Context, string, string) error { calls++; return nil }
		err := runSelectedProfile(context.Background(), args, io.Discard, bytes.NewReader(nil), create, create, func() error { return nil })
		if err == nil || calls != 0 {
			t.Fatal("invalid profile created")
		}
	}
	called := false
	create := func(context.Context, string, string) error { called = true; return nil }
	err := runSelectedProfile(context.Background(), []string{"-profile=6003", "-create-new-admin", "-db=x.db"}, io.Discard, bytes.NewReader(nil), create, create, func() error { return errors.New("fake console denial") })
	if err == nil || called {
		t.Fatal("console guard bypass")
	}
}
