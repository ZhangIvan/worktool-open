// W1 契约固化（P1+P2，2026-11-10）：compat-openapi.yaml 与路由注册的一致性锁。
//
// 事实源：protocol/openapi/compat-openapi.yaml（OpenAPI 3.0.3 机器件，REST 兼容面
// 在 protocol/spec.md §1 为 Out of scope——本测试把该面锁回库内代码事实）。
// 本文件断言：
//  1. spec paths 的 (method,path) 集合 == 下方 openapiSpecSyncRoutes 清单
//     （双向 diff，失败信息列单向差集）；
//  2. 清单 == api.NewServeMux + compat.Mount 实际注册的路由集合（经
//     (*http.ServeMux).Handler 的 pattern 匹配逐条验证 + 已知路径全方法横探，
//     防方法级漂移）。
//
// 残余风险（如实登记）：Go 1.23 ServeMux 无已注册 pattern 枚举 API，横探只能
// 覆盖清单内已知路径——新增**全新路径**的路由若不同步本清单与 yaml，本锁不可
// 见（code review 兜底）。清单内路径的方法级漂移（新挂方法前缀 pattern）会被
// 横探捕获。改路由必须同步 protocol/openapi/compat-openapi.yaml。
package api

import (
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"testing"
)

// specSyncRoute 为一条机器件契约路由（Method 大写；Path 为注册 pattern 形态，
// 路径参数以 {param} 表示）。OptInV1Compat=true 的路由仅 Options.EnableV1Compat
// 显式 opt-in 时注册（默认 mux 不得命中）。
type specSyncRoute struct {
	Method        string
	Path          string
	OptInV1Compat bool
}

// openapiSpecSyncRoutes 为代码事实路由清单（api.NewServeMux 注册序；方法守卫位置
// 注明：mux pattern 前缀 或 handler 内 methodGuard）。来源 api.go:144-186 +
// compat/router.go Mount。改 NewServeMux/compat.Mount 须同步此表与 yaml。
var openapiSpecSyncRoutes = []specSyncRoute{
	{Method: http.MethodGet, Path: "/healthz"},                                          // handleHealthz（handler 守卫 GET/HEAD）
	{Method: http.MethodHead, Path: "/healthz"},                                         // 同上
	{Method: http.MethodGet, Path: "/readyz"},                                           // handleReadyz（handler 不守卫方法；GET 为文档面）
	{Method: http.MethodPost, Path: "/api/v2/pair"},                                     // pattern 方法前缀 POST
	{Method: http.MethodPost, Path: "/api/v2/device-sessions"},                          // gateway v2.go（handler 守卫 POST）
	{Method: http.MethodGet, Path: "/api/v2/device-sessions/{sessionId}"},               // v2 WS 升级
	{Method: http.MethodPost, Path: "/openapi/v1/robots/{robotId}/commands"},            // openapi.go（handler 守卫 POST）
	{Method: http.MethodGet, Path: "/openapi/v1/robots/{robotId}/commands/{commandId}"}, // handler 守卫 GET
	{Method: http.MethodGet, Path: "/openapi/v1/robots/{robotId}/info"},                 // openapi_rest.go（methodGuard GET）
	{Method: http.MethodGet, Path: "/openapi/v1/robots/{robotId}/online"},
	{Method: http.MethodGet, Path: "/openapi/v1/robots/{robotId}/logs"},
	{Method: http.MethodGet, Path: "/openapi/v1/robots/{robotId}/corps"},
	{Method: http.MethodGet, Path: "/openapi/v1/robots/{robotId}/callbacks"}, // handler switch GET/POST/PUT/DELETE
	{Method: http.MethodPost, Path: "/openapi/v1/robots/{robotId}/callbacks"},
	{Method: http.MethodPut, Path: "/openapi/v1/robots/{robotId}/callbacks"},
	{Method: http.MethodDelete, Path: "/openapi/v1/robots/{robotId}/callbacks"},
	{Method: http.MethodGet, Path: "/openapi/v1/robots/{robotId}/groups"},
	{Method: http.MethodGet, Path: "/openapi/v1/robots/{robotId}/queue"}, // handler switch GET/DELETE
	{Method: http.MethodDelete, Path: "/openapi/v1/robots/{robotId}/queue"},
	{Method: http.MethodPost, Path: "/openapi/v1/robots/{robotId}/queue/priority"},      // methodGuard POST
	{Method: http.MethodDelete, Path: "/openapi/v1/robots/{robotId}/queue/{commandId}"}, // methodGuard DELETE
	{Method: http.MethodGet, Path: "/openapi/v1/robots/{robotId}/history/commands"},
	{Method: http.MethodGet, Path: "/openapi/v1/robots/{robotId}/history/results"},
	{Method: http.MethodGet, Path: "/openapi/v1/robots/{robotId}/history/callbacks"},
	{Method: http.MethodGet, Path: "/openapi/v1/robots/{robotId}/history/messages"},
	{Method: http.MethodPost, Path: "/fileUpload/upload"},                              // openapi_upload.go（methodGuard POST）
	{Method: http.MethodPost, Path: "/robot/clientLog/upload"},                         // 同上（510 契约端点）
	{Method: http.MethodPost, Path: "/robot/robotInfo/update"},                         // 同上
	{Method: http.MethodGet, Path: "/robot/robotInfo"},                                 // 同上（WP-7 307 存活探测，无鉴权零数据）
	{Method: http.MethodGet, Path: "/files/{fileId}"},                                  // pattern 方法前缀 GET（mux GET pattern 亦匹配 HEAD）
	{Method: http.MethodHead, Path: "/files/{fileId}"},                                 // methodGuard "GET, HEAD"
	{Method: http.MethodPost, Path: "/wework/sendRawMessage"},                          // compat.Mount（pattern 方法前缀 POST）
	{Method: http.MethodGet, Path: "/webserver/wework/{robotId}", OptInV1Compat: true}, // gateway v1.go WS（H-2 默认不挂载）
}

// specSyncYAMLPath 为机器件相对测试目录路径（server/internal/api → 仓根）。
var specSyncYAMLPath = filepath.Join("..", "..", "..", "protocol", "openapi", "compat-openapi.yaml")

// specSyncOperations 为 OpenAPI 合法 operation 键（小写）。
var specSyncOperations = map[string]bool{
	"get": true, "put": true, "post": true, "delete": true, "patch": true,
	"head": true, "options": true, "trace": true,
}

// extractSpecRoutesFromYAML 以最小缩进解析器从 compat-openapi.yaml 抽取
// (method,path) 集（go.mod 依赖钉死纪律：不引入 yaml 库；本仓 yaml 由
// openapi_spec_sync 生成约束——paths 顶层键、路径键 2 空格缩进、方法键 4 空格
// 缩进，结构漂移会以空集/缺 paths 段 fail-loud）。
func extractSpecRoutesFromYAML(t *testing.T, src []string) []specSyncRoute {
	t.Helper()
	inPaths := false
	curPath := ""
	var out []specSyncRoute
	for _, line := range src {
		trimmed := strings.TrimSpace(line)
		if trimmed == "" || strings.HasPrefix(trimmed, "#") {
			continue
		}
		indent := len(line) - len(strings.TrimLeft(line, " "))
		switch indent {
		case 0:
			inPaths = trimmed == "paths:"
			curPath = ""
		case 2:
			if !inPaths || !strings.HasPrefix(trimmed, "/") {
				continue
			}
			curPath = strings.TrimSuffix(trimmed, ":")
		case 4:
			if !inPaths || curPath == "" {
				continue
			}
			key := strings.TrimSuffix(trimmed, ":")
			if specSyncOperations[key] {
				out = append(out, specSyncRoute{
					Method: strings.ToUpper(key), Path: curPath,
				})
			}
		}
	}
	return out
}

// TestOpenAPISpecSyncSpecMatchesInventory 锁 1：yaml paths (method,path) 集合与
// 代码事实清单双向一致（失败列单向差集——spec 多出 = 文档夸大；清单多出 = 漏收录）。
func TestOpenAPISpecSyncSpecMatchesInventory(t *testing.T) {
	raw, err := os.ReadFile(specSyncYAMLPath)
	if err != nil {
		t.Fatalf("读机器件失败 %s: %v", specSyncYAMLPath, err)
	}
	spec := extractSpecRoutesFromYAML(t, strings.Split(string(raw), "\n"))
	if len(spec) == 0 {
		t.Fatalf("机器件未解析出任何 (method,path)——paths 段缺失或缩进结构漂移（本解析器约定：路径键 2 空格、方法键 4 空格）")
	}

	specSet := map[string]bool{}
	for _, r := range spec {
		k := r.Method + " " + r.Path
		if specSet[k] {
			t.Errorf("机器件重复条目: %s", k)
		}
		specSet[k] = true
	}
	invSet := map[string]bool{}
	for _, r := range openapiSpecSyncRoutes {
		invSet[r.Method+" "+r.Path] = true
	}

	var onlySpec, onlyInv []string
	for k := range specSet {
		if !invSet[k] {
			onlySpec = append(onlySpec, k)
		}
	}
	for k := range invSet {
		if !specSet[k] {
			onlyInv = append(onlyInv, k)
		}
	}
	if len(onlySpec) > 0 || len(onlyInv) > 0 {
		sort.Strings(onlySpec)
		sort.Strings(onlyInv)
		if len(onlySpec) > 0 {
			t.Errorf("spec 有而路由清单无（%d 条，文档夸大或清单漏同步）:\n  %s", len(onlySpec), strings.Join(onlySpec, "\n  "))
		}
		if len(onlyInv) > 0 {
			t.Errorf("路由清单有而 spec 无（%d 条，机器件漏收录）:\n  %s", len(onlyInv), strings.Join(onlyInv, "\n  "))
		}
	}
	if len(spec) != len(openapiSpecSyncRoutes) {
		t.Errorf("端点数不一致: spec=%d 清单=%d", len(spec), len(openapiSpecSyncRoutes))
	}
}

// TestOpenAPISpecSyncInventoryMatchesServeMux 锁 2：清单与 api.NewServeMux +
// compat.Mount 实际注册集合一致。验证经 (*http.ServeMux).Handler 的 pattern
// 匹配（不执行 handler）：
//   - 正向：每条清单路由在对应 mux（默认或 EnableV1Compat）须命中注册 pattern
//     （bare pattern 或 方法前缀 pattern；HEAD 额外接受 GET pattern——Go mux
//     GET pattern 亦匹配 HEAD）；
//   - 反向（opt-in 面）：/webserver/wework/{robotId} 在默认 mux 不得命中；
//   - 横探：清单内已知路径 × 全方法，凡命中方法前缀 pattern 的 (method,path)
//     必须在清单内（防方法级漂移：新增方法前缀注册而机器件未同步）。
func TestOpenAPISpecSyncInventoryMatchesServeMux(t *testing.T) {
	f := newOpenAPIFixture(t) // 真 SQLite + 管线 + 网关（NewServeMux 装配即建表）
	muxDefault := NewServeMux(Options{Server: f.api})
	muxV1 := NewServeMux(Options{Server: f.api, EnableV1Compat: true})

	subst := func(p string) string {
		return strings.NewReplacer(
			"{robotId}", "robot-spec-sync",
			"{commandId}", "cmd-spec-sync",
			"{sessionId}", "sess-spec-sync",
			"{fileId}", "file-spec-sync",
		).Replace(p)
	}
	// matchPattern 返回请求命中的注册 pattern（未命中/方法不符返回 ""）。
	matchPattern := func(mux *http.ServeMux, method, path string) string {
		req := httptest.NewRequest(method, subst(path), nil)
		_, pat := mux.Handler(req)
		return pat
	}

	invSet := map[string]bool{}
	for _, r := range openapiSpecSyncRoutes {
		invSet[r.Method+" "+r.Path] = true
	}

	for _, r := range openapiSpecSyncRoutes {
		mux := muxDefault
		if r.OptInV1Compat {
			mux = muxV1
		}
		pat := matchPattern(mux, r.Method, r.Path)
		bare := r.Path
		prefixed := r.Method + " " + r.Path
		headViaGet := r.Method == http.MethodHead && pat == http.MethodGet+" "+r.Path
		if pat != bare && pat != prefixed && !headViaGet {
			t.Errorf("清单路由未命中注册 pattern: %s %s（命中=%q）——路由已改名/移除/换方法？须同步 yaml 与清单", r.Method, r.Path, pat)
		}
		if r.OptInV1Compat {
			// H-2：默认 mux 不得暴露 opt-in 面
			if p2 := matchPattern(muxDefault, r.Method, r.Path); p2 != "" {
				t.Errorf("opt-in 路由默认 mux 不得命中: %s %s（默认命中=%q）", r.Method, r.Path, p2)
			}
		}
	}

	// 横探（方法级漂移锁）：已知路径全方法探测，方法前缀 pattern 命中须在清单。
	probeMethods := []string{
		http.MethodGet, http.MethodHead, http.MethodPost, http.MethodPut,
		http.MethodDelete, http.MethodPatch, http.MethodOptions, http.MethodTrace,
	}
	seenPath := map[string]bool{}
	for _, r := range openapiSpecSyncRoutes {
		if r.OptInV1Compat || seenPath[r.Path] {
			continue
		}
		seenPath[r.Path] = true
		for _, m := range probeMethods {
			pat := matchPattern(muxDefault, m, r.Path)
			if pat == "" || !strings.Contains(pat, " ") {
				continue // 未命中 或 bare pattern（方法守卫在 handler，横探不判）
			}
			pm, pp, _ := strings.Cut(pat, " ")
			if !invSet[pm+" "+pp] {
				t.Errorf("方法级漂移: 默认 mux 注册 %q 而清单/spec 无此条——须同步 yaml 与清单", pat)
			}
		}
	}
}
