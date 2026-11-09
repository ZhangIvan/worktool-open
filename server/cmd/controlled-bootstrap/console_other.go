//go:build !windows

package main

import (
	"errors"
	"os"
)

// Other platforms are not yet validated for real credential issuance. Compile
// and pure synthetic tests are supported; production issuance fails closed.
func bootstrapOutputConsole(*os.File) error {
	return errors.New("console verification unsupported on this platform")
}
