//go:build windows

package sqlite

import (
	"errors"
	"os"
	"path/filepath"
	"syscall"
	"testing"
)

func TestControlledBootstrapWindowsReparseMetadata(t *testing.T) {
	path := filepath.Join(t.TempDir(), "synthetic.db")
	for _, sys := range []any{nil, "unknown", (*syscall.Win32FileAttributeData)(nil), &syscall.Win32FileAttributeData{FileAttributes: syscall.FILE_ATTRIBUTE_DIRECTORY | syscall.FILE_ATTRIBUTE_REPARSE_POINT}} {
		info := bootstrapFakeInfo{mode: os.ModeDir | 0700, sys: sys}
		if !bootstrapParentReparse(info) {
			t.Fatal("unknown/reparse metadata accepted")
		}
		if e := bootstrapCheckParents(path, func(string) (os.FileInfo, error) { return info, nil }); !errors.Is(e, ErrBootstrapPath) {
			t.Fatal("reparse parent accepted")
		}
	}
	normal := bootstrapFakeInfo{mode: os.ModeDir | 0700, sys: &syscall.Win32FileAttributeData{FileAttributes: syscall.FILE_ATTRIBUTE_DIRECTORY}}
	if bootstrapParentReparse(normal) {
		t.Fatal("ordinary directory rejected")
	}
}
