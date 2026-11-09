package sqlite

import (
	"context"
	"path/filepath"
	"testing"
	"time"
)

func TestRuntimeQueryRetentionStableMetadataAndMissingOwner(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "local.db")
	db, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	q, err := db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if err != nil {
		t.Fatal(err)
	}
	first, err := q.DigestBytes([]byte("local test input"))
	if err != nil {
		t.Fatal(err)
	}
	cohort := q.options.CohortStart
	if err = db.UpsertDevice(ctx, Device{DeviceID: Runtime503LabDevice, Status: "active", PairedAt: time.Now()}); err != nil {
		t.Fatal(err)
	}
	err = db.InsertCommand(ctx, nil, Command{CommandID: "must-not-enroll", Target: Runtime503LabDevice, CommandType: 503, Payload: `{}`, State: "queued", CreatedAt: time.Now()})
	if err == nil {
		t.Fatal("legacy owner automatically inherited")
	}
	rows, err := db.QueryDump(ctx, `SELECT count(*) FROM commands WHERE command_id='must-not-enroll'`)
	if err != nil || rows[0][0] != "0" {
		t.Fatal("failed admission not atomic", err)
	}
	rows, err = db.QueryDump(ctx, `SELECT count(*) FROM sqlite_schema WHERE name GLOB 'pairing_owner_*'`)
	if err != nil || rows[0][0] != "0" {
		t.Fatal("runtime created a pairing authority", err)
	}
	db.Close()
	db, err = Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if _, err = db.OpenRuntimeQueryRetention(ctx, false, "", ""); err == nil {
		t.Fatal("silently downgraded persistent D2")
	}
	q, err = db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if err != nil {
		t.Fatal(err)
	}
	second, err := q.DigestBytes([]byte("local test input"))
	if err != nil || first != second || !cohort.Equal(q.options.CohortStart) {
		t.Fatal("runtime identity/cohort changed")
	}
}

func TestRuntimeQueryRetentionNeverRekeysExistingCandidate(t *testing.T) {
	db, err := OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	ctx := context.Background()
	if _, err = db.OpenSyntheticQueryRetention(ctx, QueryRetentionOptions{CohortStart: time.Now(), Digest: func([]byte) (string, error) { return "fixture", nil }}); err != nil {
		t.Fatal(err)
	}
	if _, err = db.OpenRuntimeQueryRetention(ctx, true, "", ""); err == nil {
		t.Fatal("adopted unknown original digest key")
	}
	rows, err := db.QueryDump(ctx, `SELECT count(*) FROM sqlite_schema WHERE name='d2_runtime_v1'`)
	if err != nil || rows[0][0] != "0" {
		t.Fatal("replacement key metadata created", err)
	}
}
