//go:build !windows

package sqlite

import "os"

func bootstrapParentReparse(info os.FileInfo) bool { return info.Mode()&os.ModeSymlink != 0 }
