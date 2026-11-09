package config

import (
	"errors"
	"flag"
	"io"
	"net"
	"path/filepath"
	"strconv"
	"strings"
)

// ControlledAdminConfig is deliberately separate from the legacy server config.
// There is no implicit environment enablement, migration, bootstrap or TLS path.
type ControlledAdminConfig struct {
	Listen string
	DBPath string
}

// Any occurrence selects the fail-closed parser, even =false or an argument after
// --. Ambiguous input must never fall through to the legacy server assembly.
func ControlledAdminRequested(argv []string) bool {
	for _, arg := range argv {
		name, _, _ := strings.Cut(strings.TrimLeft(arg, "-"), "=")
		if strings.HasPrefix(arg, "-") && name == "controlled-admin-registry" {
			return true
		}
	}
	return false
}

func LoadControlledAdmin(argv, environ []string) (ControlledAdminConfig, error) {
	var c ControlledAdminConfig
	invalid := errors.New("controlled admin requires explicit enablement, numeric loopback listen and absolute existing profile DB; other server options are unsupported")
	for _, kv := range environ {
		key, value, _ := strings.Cut(kv, "=")
		if strings.HasPrefix(key, "WT_") && value != "" {
			return c, invalid
		}
	}
	// Reject duplicates, positional arguments and every non-allowlisted option.
	seen := map[string]bool{}
	for i := 0; i < len(argv); i++ {
		arg := argv[i]
		if !strings.HasPrefix(arg, "-") || arg == "--" {
			return c, invalid
		}
		name, _, assigned := strings.Cut(strings.TrimLeft(arg, "-"), "=")
		if seen[name] {
			return c, invalid
		}
		seen[name] = true
		switch name {
		case "controlled-admin-registry":
		case "listen", "db":
			if !assigned {
				i++
				if i >= len(argv) {
					return c, invalid
				}
			}
		default:
			return c, invalid
		}
	}
	fs := flag.NewFlagSet("controlled-admin-registry", flag.ContinueOnError)
	fs.SetOutput(io.Discard)
	var enabled bool
	fs.BoolVar(&enabled, "controlled-admin-registry", false, "isolated registry Admin HTTP only")
	fs.StringVar(&c.Listen, "listen", "", "explicit numeric loopback address")
	fs.StringVar(&c.DBPath, "db", "", "existing guarded 6002 profile")
	if fs.Parse(argv) != nil || !enabled || fs.NArg() != 0 || !seen["listen"] || !seen["db"] {
		return ControlledAdminConfig{}, invalid
	}
	host, port, err := net.SplitHostPort(c.Listen)
	ip := net.ParseIP(host)
	if err != nil || ip == nil || !ip.IsLoopback() || port == "" || !filepath.IsAbs(c.DBPath) {
		return ControlledAdminConfig{}, invalid
	}
	for _, ch := range port {
		if ch < '0' || ch > '9' {
			return ControlledAdminConfig{}, invalid
		}
	}
	if n, e := strconv.Atoi(port); e != nil || n > 65535 {
		return ControlledAdminConfig{}, invalid
	}
	return c, nil
}
