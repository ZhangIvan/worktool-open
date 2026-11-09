package sqlite

import (
	"context"
	"database/sql"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"
)

var (
	ErrBootstrapInput     = errors.New("bootstrap requires a new dedicated absolute .db path and lowercase SHA256 hash")
	ErrBootstrapPath      = errors.New("bootstrap path unavailable; existing files and SQLite sidecars are never adopted")
	ErrBootstrapUncertain = errors.New("bootstrap did not confirm completion; reserved path retained, do not retry, repair, or reset")
)

// BootstrapControlledAdminRegistry is an offline, new-file-only operation. The
// caller must obtain action-time authorization before creating a real persistent
// credential. Only a hash crosses this boundary; no plaintext is stored or logged.
// Schema, profile markers, initial Admin hash and immutable fences commit together.
// A failed operation leaves the reserved path untouched for explicit inspection.
// This does not defend against a hostile OS file owner, isolate legacy readers,
// pair a device, add expiry, migrate a database, or grant runtime token mutation.
func BootstrapControlledAdminRegistry(ctx context.Context, path, adminSHA256 string) error {
	return bootstrapControlledAdmin(ctx, path, adminSHA256, nil)
}

// beforeCommit is package-private fault injection, never exposed by the CLI.
func bootstrapControlledAdmin(ctx context.Context, path, hash string, beforeCommit func(*sql.Conn) error) error {
	return bootstrapControlledAdminProfile(ctx, path, hash, beforeCommit, false)
}

func bootstrapControlledAdminProfile(ctx context.Context, path, hash string, beforeCommit func(*sql.Conn) error, lifecycle bool) error {
	if _, err := pathDSN(path); err != nil {
		return ErrBootstrapInput
	}
	decoded, err := hex.DecodeString(hash)
	if err != nil || len(decoded) != 32 || hash != strings.ToLower(hash) ||
		filepath.Clean(path) != path || !strings.EqualFold(filepath.Ext(path), ".db") ||
		strings.ContainsAny(strings.TrimPrefix(path, filepath.VolumeName(path)), ":") ||
		strings.HasPrefix(path, `\\`) || !bootstrapSafeComponents(path) {
		return ErrBootstrapInput
	}
	if err := ctx.Err(); err != nil {
		return ErrBootstrapInput
	}
	// Refuse known stale sidecars. O_EXCL arbitrates cooperating concurrent creators;
	// filesystem ACLs/ownership remain the operator's responsibility (0600 is not a
	// complete Windows ACL policy). Do not use this in an untrusted shared directory.
	for _, suffix := range []string{"", "-journal", "-wal", "-shm"} {
		if _, err := os.Lstat(path + suffix); !errors.Is(err, os.ErrNotExist) {
			return ErrBootstrapPath
		}
	}
	if err := bootstrapCheckParents(path, os.Lstat); err != nil {
		return ErrBootstrapPath
	}
	f, err := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_RDWR, 0600)
	if err != nil {
		return ErrBootstrapPath
	}
	if err = f.Close(); err != nil {
		return ErrBootstrapUncertain
	}
	for _, suffix := range []string{"-journal", "-wal", "-shm"} {
		if _, err := os.Lstat(path + suffix); !errors.Is(err, os.ErrNotExist) {
			return ErrBootstrapUncertain
		}
	}
	s, err := connect(path)
	if err != nil {
		return ErrBootstrapUncertain
	}
	err = s.transaction(ctx, func(c *sql.Conn) error {
		var n int
		if err := c.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_master`).Scan(&n); err != nil {
			return err
		}
		if n != 0 {
			return ErrBootstrapPath
		}
		all := controlledAdminObjects()
		version, profile, manifest := ControlledAdminVersion, controlledAdminProfile, controlledAdminManifest()
		verifier := verifyControlledAdmin
		if lifecycle {
			all = controlledLifecycleObjects()
			version = ControlledAdminLifecycleVersion
			profile = controlledLifecycleProfile
			manifest = controlledLifecycleManifest()
			verifier = verifyControlledAdminLifecycle
		}
		tableCount := len(controlledAdminTables())
		for _, q := range all[:tableCount] {
			if _, err := c.ExecContext(ctx, q); err != nil {
				return err
			}
		}
		now := time.Now().UnixMilli()
		if _, err := c.ExecContext(ctx, `INSERT INTO registry_profile VALUES(1,?,?,?)`, profile, version, manifest); err != nil {
			return err
		}
		if _, err := c.ExecContext(ctx, `INSERT INTO schema_migrations VALUES(?,?)`, version, now); err != nil {
			return err
		}
		if _, err := c.ExecContext(ctx, `INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms) VALUES(?,'admin','default','active',?)`, hash, now); err != nil {
			return err
		}
		if _, err := c.ExecContext(ctx, `INSERT INTO audit_log(kind,subject,detail,at) VALUES('offline_admin_bootstrap','local_initializer','initial_admin; offline initialization, not authenticated user action',?)`, now); err != nil {
			return err
		}
		for _, q := range all[tableCount:] {
			if _, err := c.ExecContext(ctx, q); err != nil {
				return err
			}
		}
		if _, err := c.ExecContext(ctx, fmt.Sprintf("PRAGMA application_id=%d", ApplicationID)); err != nil {
			return err
		}
		if _, err := c.ExecContext(ctx, fmt.Sprintf("PRAGMA user_version=%d", version)); err != nil {
			return err
		}
		if err := verifier(ctx, c); err != nil {
			return err
		}
		if beforeCommit != nil {
			return beforeCommit(c)
		}
		return nil
	})
	closeErr := s.Close()
	// Deliberately redact underlying SQL/path errors and classify conservatively:
	// even if COMMIT succeeded but acknowledgement/close failed, never reveal/retry.
	if err != nil || closeErr != nil {
		return ErrBootstrapUncertain
	}
	return nil
}

// Be deliberately stricter than Windows normalization. Every component, including
// parent names, must have an unambiguous ordinary-file spelling. Reserved device
// names remain reserved with extensions; superscript digits are Windows aliases.
func bootstrapSafeComponents(path string) bool {
	tail := strings.TrimPrefix(path, filepath.VolumeName(path))
	for _, part := range strings.FieldsFunc(tail, func(r rune) bool { return r == '/' || r == 92 }) {
		if part == "" || part == "." || part == ".." || strings.HasSuffix(part, ".") || strings.HasSuffix(part, " ") || strings.ContainsAny(part, `<>:"|?*`) {
			return false
		}
		for _, r := range part {
			if r < 32 {
				return false
			}
		}
		stem := strings.ToUpper(strings.TrimRight(strings.SplitN(part, ".", 2)[0], " "))
		switch stem {
		case "CON", "PRN", "AUX", "NUL", "CLOCK$", "CONIN$", "CONOUT$":
			return false
		}
		if strings.HasPrefix(stem, "COM") || strings.HasPrefix(stem, "LPT") {
			suffix := stem[3:]
			if len([]rune(suffix)) == 1 && strings.Contains("123456789\u00b9\u00b2\u00b3", suffix) {
				return false
			}
		}
	}
	return true
}

// This preflight catches existing linked parents; it does NOT eliminate races
// against a malicious owner replacing directories after inspection. The operator
// must control the whole parent chain. No mkdir, adoption, or link traversal repair.
func bootstrapCheckParents(path string, lstat func(string) (os.FileInfo, error)) error {
	for parent := filepath.Dir(path); ; parent = filepath.Dir(parent) {
		info, err := lstat(parent)
		if err != nil || info == nil || !info.IsDir() || info.Mode()&os.ModeSymlink != 0 || bootstrapParentReparse(info) {
			return ErrBootstrapPath
		}
		if filepath.Dir(parent) == parent {
			return nil
		}
	}
}
