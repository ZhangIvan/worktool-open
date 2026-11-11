// 服务端版本端点（W4 缺口 B3）：admin 鉴权下只读返回构建身份。
package admin

import (
	"net/http"
	"strings"
)

// 构建期注入（示例：
//
//	go build -ldflags "\
//	  -X 'cn.worktool.open/server/internal/admin.BuildVersion=<version>' \
//	  -X 'cn.worktool.open/server/internal/admin.BuildRevision=<git revision>' \
//	  -X 'cn.worktool.open/server/internal/admin.BuildTime=<RFC3339 build time>'"
//
// ）。零值/空白 = 未注入，端点如实返回 "unknown"，绝不伪造（不读环境变量、
// 不做运行时猜测、不回退到常量假版本号）。测试与本地 dev 构建不注入即得
// "unknown"，正式发布装配负责注入。
var (
	BuildVersion  string
	BuildRevision string
	BuildTime     string
)

func buildInfoValue(v string) string {
	if strings.TrimSpace(v) == "" {
		return "unknown"
	}
	return v
}

// handleServerVersion GET /api/v1/admin/server-version →
// {version,revision,buildTime}。全局 admin 鉴权；无任何写路径。
func (s *Server) handleServerVersion(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"version":   buildInfoValue(BuildVersion),
		"revision":  buildInfoValue(BuildRevision),
		"buildTime": buildInfoValue(BuildTime),
	})
}
