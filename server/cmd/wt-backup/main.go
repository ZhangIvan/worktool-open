// Command wt-backup 为 WorkTool 服务端 SQLite 库的最小运维备份命令
// （V2 合同 §十二.X12；server 主命令无运维子命令，故按 cmd/registry-init /
// cmd/x11-seed 同纪律落独立小命令）。
//
// 用法：
//
//	wt-backup -db SRC -out SNAP        在线成套快照（VACUUM INTO）+ 清单
//	wt-backup -verify SNAP [-manifest M] 对照清单核验快照（哈希/完整性/schema/计数）
//	wt-backup -restore SNAP -to DEST [-manifest M] 校验后放置恢复副本（拒绝覆盖）
//
// 退出码：0 成功；1 校验/快照失败；2 参数/环境错误。
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"path/filepath"

	"cn.worktool.open/server/internal/backup"
)

func main() {
	if err := run(context.Background(), os.Args[1:], os.Stdout, os.Stderr); err != nil {
		fmt.Fprintln(os.Stderr, "wt-backup:", err)
		os.Exit(exitCodeFor(err))
	}
}

func exitCodeFor(err error) int {
	if errors.Is(err, errUsage) {
		return 2
	}
	return 1
}

var errUsage = errors.New("参数不合法：需 -db+-out（快照）或 -verify SNAP 或 -restore SNAP -to DEST（-manifest 可选）")

func run(ctx context.Context, args []string, stdout, stderr io.Writer) error {
	fs := flag.NewFlagSet("wt-backup", flag.ContinueOnError)
	fs.SetOutput(stderr)
	dbPath := fs.String("db", "", "源库路径（快照模式）")
	outPath := fs.String("out", "", "快照输出路径（快照模式；不得已存在）")
	verifyPath := fs.String("verify", "", "待核验快照路径（核验模式）")
	restorePath := fs.String("restore", "", "待恢复快照路径（恢复模式）")
	toPath := fs.String("to", "", "恢复目标路径（恢复模式；不得已存在）")
	manifestPath := fs.String("manifest", "", "清单路径（默认 <快照>.manifest.json）")
	if err := fs.Parse(args); err != nil {
		return errUsage
	}
	if fs.NArg() != 0 {
		return errUsage
	}
	modes := 0
	for _, on := range []bool{*dbPath != "" || *outPath != "", *verifyPath != "", *restorePath != ""} {
		if on {
			modes++
		}
	}
	if modes != 1 {
		return errUsage
	}
	switch {
	case *verifyPath != "":
		report, err := backup.Verify(*verifyPath, *manifestPath)
		if err != nil && report == nil {
			return err
		}
		raw, _ := json.MarshalIndent(report, "", "  ")
		fmt.Fprintln(stdout, string(raw))
		if err != nil {
			return err
		}
		return nil
	case *restorePath != "":
		if *toPath == "" {
			return errUsage
		}
		if err := backup.RestoreCopy(*restorePath, *toPath, *manifestPath); err != nil {
			return err
		}
		fmt.Fprintf(stdout, "restored %s -> %s (sha256 复核通过)\n", filepath.Base(*restorePath), *toPath)
		return nil
	default:
		if *dbPath == "" || *outPath == "" {
			return errUsage
		}
		m, err := backup.Snapshot(*dbPath, *outPath)
		if err != nil {
			return err
		}
		fmt.Fprintf(stdout, "snapshot %s (%d bytes, sha256=%s) schema=%v started=%s finished=%s\n",
			filepath.Base(*outPath), m.Snapshot.SizeBytes, m.Snapshot.SHA256[:16]+"…",
			m.Snapshot.SchemaMigrations, m.BackupStartedAt.Format("2006-01-02T15:04:05.000Z07:00"), m.BackupFinishedAt.Format("2006-01-02T15:04:05.000Z07:00"))
		return nil
	}
}
