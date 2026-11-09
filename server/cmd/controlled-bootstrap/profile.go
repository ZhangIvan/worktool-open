package main

import (
	"context"
	"errors"
	"io"
	"strings"
)

// Default path calls the unchanged 6002 bootstrap. The profile selector is
// removed before the existing strict bootstrap parser, never inferred from DB.
func runSelectedProfile(ctx context.Context, args []string, out io.Writer, entropy io.Reader, legacy, lifecycle func(context.Context, string, string) error, checkConsole func() error) error {
	filtered := make([]string, 0, len(args))
	create := legacy
	seen := false
	for i := 0; i < len(args); i++ {
		arg := args[i]
		// Match flag.Parse boundaries: -- and the first positional argument
		// stop option parsing. Preserve the tail for run's existing rejection.
		if arg == "--" || arg == "-" || !strings.HasPrefix(arg, "-") {
			filtered = append(filtered, args[i:]...)
			break
		}
		// A standalone string flag consumes its next argument even if that
		// value resembles a flag. Never extract a profile from a DB value.
		if arg == "-db" || arg == "--db" {
			filtered = append(filtered, arg)
			if i+1 < len(args) {
				i++
				filtered = append(filtered, args[i])
			}
			continue
		}
		name, value, assigned := strings.Cut(strings.TrimLeft(arg, "-"), "=")
		if strings.HasPrefix(arg, "-") && name == "profile" {
			if seen || !assigned || value != "6003" || (arg != "-profile=6003" && arg != "--profile=6003") {
				return errors.New("only explicit -profile=6003 supported; omit for unchanged6002")
			}
			seen = true
			create = lifecycle
		} else {
			filtered = append(filtered, arg)
		}
	}
	return runOnConsole(ctx, filtered, out, entropy, create, checkConsole)
}
