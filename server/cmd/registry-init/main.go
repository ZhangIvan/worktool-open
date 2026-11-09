// registry-init is an offline, init/check-only tool. No network, credentials,
// environment configuration, normal server assembly, recovery, or workers.
package main

import (
	"context"

	"errors"
	"flag"
	"fmt"
	"io"
	"os"

	"cn.worktool.open/server/internal/store/sqlite"
)

func run(ctx context.Context, args []string, out io.Writer) error {
	f := flag.NewFlagSet("registry-init", flag.ContinueOnError)
	f.SetOutput(io.Discard)
	path := f.String("db", "", "absolute new/existing dedicated profile path")
	action := f.String("action", "check", "create or check")
	profile := f.String("profile", "registration6001", "registration6001 (default) or admin6002; no migration or credential bootstrap")
	if err := f.Parse(args); err != nil {
		return err
	}
	if f.NArg() != 0 {
		return errors.New("unexpected positional arguments")
	}
	if *action != "create" && *action != "check" {
		return errors.New("unsupported action")
	}
	if *profile != "registration6001" && *profile != "admin6002" {
		return errors.New("unsupported profile; choose registration6001 or admin6002")
	}
	if *profile == "admin6002" {
		var s *sqlite.ControlledAdminRegistry
		var err error
		if *action == "create" {
			s, err = sqlite.CreateControlledAdminRegistry(ctx, *path)
		} else {
			s, err = sqlite.OpenControlledAdminRegistry(ctx, *path)
		}
		if err != nil {
			return err
		}
		defer s.Close()
		_, err = fmt.Fprintln(out, "admin6002 schema init/check only; no credentials or devices created; bootstrap remains unsupported; no listeners or workers started; schema check does not establish service readiness")
		return err
	}
	var s *sqlite.ControlledRegistry
	var err error
	if *action == "create" {
		s, err = sqlite.CreateControlledRegistry(ctx, *path)
	} else {
		s, err = sqlite.OpenControlledRegistry(ctx, *path)
	}
	if err != nil {
		return err
	}
	defer s.Close()
	_, err = fmt.Fprintln(out, "init/check only; no credentials created, devices paired, listeners or workers started")
	return err
}
func main() {
	if err := run(context.Background(), os.Args[1:], os.Stdout); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
