// controlled-bootstrap is a separate offline, explicitly authorized new-database
// bootstrap. It never starts a listener, pairs devices, or adopts existing files.
package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"

	"cn.worktool.open/server/internal/store/sqlite"
)

var errOutput = errors.New("database created; one-time credential output failed or was partial; credential may be lost; do not retry or reset this path")

// Entropy and creation are injected only through this unexported test seam. CLI
// flags/env never accept tokens, hashes, entropy seeds, recovery or overwrite.
func run(ctx context.Context, args []string, out io.Writer, entropy io.Reader, create func(context.Context, string, string) error) error {
	f := flag.NewFlagSet("controlled-bootstrap", flag.ContinueOnError)
	f.SetOutput(io.Discard)
	path := f.String("db", "", "new dedicated absolute .db path")
	confirmed := f.Bool("create-new-admin", false, "explicitly create a new database and initial persistent Admin credential")
	if err := f.Parse(args); err != nil {
		return errors.New("invalid bootstrap arguments")
	}
	if f.NArg() != 0 || !*confirmed || *path == "" {
		return errors.New("require -create-new-admin and -db; no existing-database mode")
	}
	if out == nil || entropy == nil || create == nil {
		return errors.New("bootstrap unavailable")
	}
	if ctx.Err() != nil {
		return errors.New("bootstrap canceled before creation")
	}
	secret := make([]byte, 32)
	defer clear(secret)
	if _, err := io.ReadFull(entropy, secret); err != nil {
		return errors.New("secure entropy unavailable; no database creation attempted")
	}
	token := "wt_admin_" + hex.EncodeToString(secret)
	hash := sha256.Sum256([]byte(token))
	if err := create(ctx, *path, hex.EncodeToString(hash[:])); err != nil {
		// Store errors are constant redacted classifications, never arbitrary driver
		// output. Do not wrap a potentially secret-bearing error from another source.
		switch {
		case errors.Is(err, sqlite.ErrBootstrapInput):
			return sqlite.ErrBootstrapInput
		case errors.Is(err, sqlite.ErrBootstrapPath):
			return sqlite.ErrBootstrapPath
		default:
			return sqlite.ErrBootstrapUncertain
		}
	}
	// One write, after acknowledged commit. A partial/failed write is not retried.
	// The caller must protect the console and must not redirect stdout to a file.
	message := []byte(token + "\n")
	defer clear(message)
	n, err := out.Write(message)
	if err != nil || n != len(message) {
		return errOutput
	}
	return nil
}

// Console availability is checked before entropy or creation. The check is only
// a guard against accidental file/pipe/device output, not terminal capture.
func runOnConsole(ctx context.Context, args []string, out io.Writer, entropy io.Reader, create func(context.Context, string, string) error, checkConsole func() error) error {
	if checkConsole == nil || checkConsole() != nil {
		return errors.New("bootstrap requires a private, supported output console; no database creation attempted")
	}
	return run(ctx, args, out, entropy, create)
}

func main() {
	if err := runSelectedProfile(context.Background(), os.Args[1:], os.Stdout, rand.Reader, sqlite.BootstrapControlledAdminRegistry, sqlite.BootstrapControlledAdminLifecycle, func() error { return bootstrapOutputConsole(os.Stdout) }); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
