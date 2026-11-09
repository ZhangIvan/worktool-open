//go:build windows

package sqlite

import (
	"os"
	"syscall"
)

func bootstrapParentReparse(info os.FileInfo) bool {
	attrs, ok := info.Sys().(*syscall.Win32FileAttributeData)
	// Unknown metadata cannot prove this is an ordinary parent directory.
	return !ok || attrs == nil || attrs.FileAttributes&syscall.FILE_ATTRIBUTE_REPARSE_POINT != 0
}
