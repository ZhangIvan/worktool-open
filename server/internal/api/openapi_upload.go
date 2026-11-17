// b2 端点补齐（REV-SRV-02；契约来源：docs/10 §B2「（server）fileUpload/upload +
// 回调配置组 4 端点」与 §D「fileUpload 文件/截图上传 → 自建文件 API」，上游
// apifox 页与 APK 实证语义由 parity 车道固化，字段面对齐 apifox 兼容面）：
//
//	POST /fileUpload/upload?robotId={id}   文件上传（multipart part 名 file；
//	                                      B2 交付=自建文件 API，docs/10 §D）
//	GET  /files/{fileId}                   上传文件取回（218 fileUrl 闭环：url 可被
//	                                      218 推送文件指令的 fileUrl 字段直接引用）
//	POST /robot/robotInfo/update?robotId={id} 机器人消息回调配置（QA 面：openCallback
//	                                      /replyAll/callbackUrl）
//
// 纪律：与兼容面扩展组同源——Bearer 鉴权（token 归属核对 robotId）+ 60QPM 限流
// （鉴权后计数，REV-SRV-04）+ 写操作强制 Idempotency-Key + 统一 {code,message,data}
// 信封 + 审计（SR-12）。文件落盘不进 SQLite（大对象走文件系统，元数据入库）。
package api

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"mime"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"cn.worktool.open/server/internal/wire"
)

// openapiUploadMaxBytes 单文件上限 50MiB（b2 §1 契约：大小上限建议 ≤50M）。
const openapiUploadMaxBytes = 50 << 20

// clientlogQuotaPerRobotPerDay 单 robot 当日 clientlog 磁盘配额（W-ops 审计项③）：
// 当日（服务端 UTC）累计超 200MiB → 429。var（非 const）仅为回归测试注入小配额。
var clientlogQuotaPerRobotPerDay int64 = 200 << 20

// fileUploadQuotaPerRobotPerDay 单 robot 当日 /fileUpload/upload 磁盘配额（安全
// 审计 M 系车道，形态与 clientlog ③同源）：当日（服务端 UTC）累计超 200MiB →
// 429 + 审计。var（非 const）仅为回归测试注入小配额。
var fileUploadQuotaPerRobotPerDay int64 = 200 << 20

// openapiCodeFileSignatureInvalid 为文件取回签名校验失败的自分配码（W-ops ④）：
// 服务端分配段 101001~101010 已用尽；101011~101018 与 201xxx 为上游业务语义段
// （不复用不覆盖纪律），顺延取空位 101031。
const openapiCodeFileSignatureInvalid = 101031

// clientlogUploadSchema 为 clientlog 上传元数据表（W-ops ③）：目录内磁盘名为
// UUID（防穿越命名），无法按 robot 归属——按本面「大对象走文件系统、元数据入库」
// 既有纪律补 robot 维度元数据行；配额口径 = 当日该 robot 元数据行对应文件的
// **现存**大小和（os.Stat 缺失文件不计，运维清理即释放配额）。
const clientlogUploadSchema = `
CREATE TABLE IF NOT EXISTS clientlog_uploads (
  file_id    TEXT PRIMARY KEY,
  robot_id   TEXT NOT NULL,
  size       INTEGER NOT NULL,
  created_ms INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_clientlog_robot_day ON clientlog_uploads(robot_id, created_ms);`

// openapiFileSchema 为上传文件元数据表（本包自治 schema，经 store 公共原语建表）。
const openapiFileSchema = `
CREATE TABLE IF NOT EXISTS openapi_files (
  file_id    TEXT PRIMARY KEY,
  robot_id   TEXT NOT NULL,
  name       TEXT NOT NULL,
  size       INTEGER NOT NULL,
  sha256     TEXT NOT NULL,
  path       TEXT NOT NULL,
  created_ms INTEGER NOT NULL
);`

// openapiRobotSettingsSchema 为机器人 QA 面设置表（b2 §2.1 robotInfo/update 持久化；
// openCallback/replyAll/callbackUrl 三字段）。
const openapiRobotSettingsSchema = `
CREATE TABLE IF NOT EXISTS openapi_robot_settings (
  robot_id     TEXT PRIMARY KEY,
  open_callback INTEGER NOT NULL,
  reply_all    TEXT NOT NULL,
  callback_url TEXT NOT NULL DEFAULT '',
  updated_ms   INTEGER NOT NULL
);`

// ensureOpenAPIUploadSchema 幂等建表（NewServeMux 装配时与 openapiCallbackSchema
// 同点调用）。
func (s *Server) ensureOpenAPIUploadSchema(ctx context.Context) error {
	for _, ddl := range []string{openapiFileSchema, openapiRobotSettingsSchema, clientlogUploadSchema} {
		if _, err := s.DB.Exec(ctx, ddl); err != nil {
			return fmt.Errorf("api/openapi: 建上传/设置表失败: %w", err)
		}
	}
	return nil
}

// fileDir 返回上传存储根目录（Server.FileDir 为空时默认 ./wt-files，随首个上传
// 创建；测试注入临时目录）。
func (s *Server) fileDir() string {
	if d := strings.TrimSpace(s.FileDir); d != "" {
		return d
	}
	return "wt-files"
}

// uploadGuard 上传/设置面统一前置（robotId 取自 query，b2 契约形态）：鉴权 →
// 60QPM 限流 → Idempotency-Key 强制。返回 false 时已写响应。
func (s *Server) uploadGuard(w http.ResponseWriter, r *http.Request) (string, bool) {
	robotID := strings.TrimSpace(r.URL.Query().Get("robotId"))
	if robotID == "" {
		writeOpenAPIErr(w, http.StatusBadRequest, openapiCodeRobotMismatch, "缺 robotId（query ?robotId=，b2 契约必填；对齐上游 501011 机器人ID错误语义）")
		return "", false
	}
	if _, ae := s.authenticate(r.Context(), r, robotID); ae != nil {
		writeOpenAPIErr(w, ae.Status, openapiHTTPCode(ae), ae.Message)
		return "", false
	}
	if !s.openapiLimiter.allow(robotID, s.Now().UTC()) {
		writeOpenAPIErr(w, http.StatusTooManyRequests, openapiCodeRateLimited, "请求超出限流（60QPM）")
		return "", false
	}
	if strings.TrimSpace(r.Header.Get("Idempotency-Key")) == "" {
		writeOpenAPIErr(w, http.StatusBadRequest, openapiCodeIdemKeyRequired,
			"缺少 Idempotency-Key 请求头（写操作强制，spec §5.6.1；b2 冒烟样例同款）")
		return "", false
	}
	return robotID, true
}

// uploadResultEvent 为 S3 上传终态事件字段（成功全量；失败按已知程度填——
// 失败也推，含错误信息，不虚构未到达阶段的字段）。
type uploadResultEvent struct {
	FileID      string
	FileName    string
	Size        int64
	Sha256      string
	URL         string // 成功终态的取回地址（与响应 data.url 同值）
	Success     bool
	ErrorCode   int    // 失败：与 HTTP 响应一致的业务码（openapi 面同源）
	ErrorReason string // 失败：与 HTTP 响应一致的 message
}

// notifyUploadResult S3（dodDeferred 闭环，2026-11-10）：/fileUpload/upload 到达
// 终态（成功/失败）→ 经回调 outbox 推送该 robot 的 QA 面 callbackUrl
//（openapi_robot_settings：openCallback=1 且 callback_url 非空——b2 §2.1
// robotInfo/update 登记处；openapi_callbacks 回调组枚举 0/1/5/6/11 无上传类型
// 粒度，上传事件按该注册面定向，登记于注释）。best-effort：推送失败仅日志，
// 不影响上传响应本身。开关：pushEventCallback 总门 + 注册门（不注册不推，
// 无全局 URL 回落——callbackURLFor upload_result 分支同规则兜底）。
func (s *Server) notifyUploadResult(ctx context.Context, robotID string, ev uploadResultEvent) {
	if robotID == "" {
		return
	}
	cfg := s.eventCallbackSettings(ctx)
	if !cfg.PushEventCallback {
		return // 总门关：不分发
	}
	registered, err := s.robotRegisteredUploadCallback(ctx, robotID)
	if err != nil {
		s.Log.Printf("api/openapi: 上传回调注册查询失败 robot=%s: %v", robotID, err)
		return
	}
	if !registered {
		return // 不注册不推
	}
	body := map[string]any{
		"type":      outboxKindUploadResult,
		"robotId":   robotID,
		"success":   ev.Success,
		"timestamp": s.Now().UTC().UnixMilli(),
	}
	if ev.FileID != "" {
		body["fileId"] = ev.FileID
	}
	if ev.FileName != "" {
		body["fileName"] = ev.FileName
	}
	if ev.Size > 0 {
		body["size"] = ev.Size
	}
	if ev.Sha256 != "" {
		body["sha256"] = ev.Sha256
	}
	if ev.Success && ev.URL != "" {
		body["url"] = ev.URL
	}
	if !ev.Success {
		body["errorCode"] = ev.ErrorCode
		body["errorReason"] = ev.ErrorReason
	}
	// CommandID="v1:<robotId>"（管线目标键命名空间直读形态）——callbackURLFor
	// upload_result 分支经 robotIDForTarget 反查后读 openapi_robot_settings。
	if _, err := s.enqueueEventCallback(ctx, outboxKindUploadResult, robotID, "v1:"+robotID, body); err != nil {
		s.Log.Printf("api/openapi: 上传结果 enqueue 失败 robot=%s: %v", robotID, err)
	}
}

// robotRegisteredUploadCallback 报告 robot 是否登记了生效的 QA 面 callbackUrl
//（openapi_robot_settings：openCallback=1 且 callback_url 非空；表未建=未注册）。
func (s *Server) robotRegisteredUploadCallback(ctx context.Context, robotID string) (bool, error) {
	rows, err := s.DB.QueryDump(ctx,
		`SELECT COUNT(*) FROM openapi_robot_settings WHERE robot_id = ? AND open_callback = 1 AND callback_url <> ''`, robotID)
	if err != nil {
		if strings.Contains(err.Error(), "no such table") {
			return false, nil // b2 设置面未装配（老库）=未注册
		}
		return false, err
	}
	if len(rows) != 1 {
		return false, nil
	}
	return rows[0][0] != "0", nil
}

// uploadFileName 清洗 multipart 文件名为基名（与主流程成功路径同口径；失败
// 终态时清洗后为空则事件体省略该字段——不虚构）。
func uploadFileName(raw string) string {
	n := filepath.Base(strings.TrimSpace(raw))
	if n == "" || n == "." || n == "/" {
		return ""
	}
	return n
}

// HandleFileUpload POST /fileUpload/upload?robotId=（multipart part 名 file）。
// 响应 data:{fileId,url,size,sha256}；url 为绝对地址（取自请求 Host/TLS 推断，
// 反向代理部署以 X-Forwarded-Proto 为准的改写属部署侧职责，登记于此）。
func (s *Server) HandleFileUpload(w http.ResponseWriter, r *http.Request) {
	if !methodGuard(w, r, "POST", http.MethodPost) {
		return
	}
	robotID, ok := s.uploadGuard(w, r)
	if !ok {
		return
	}
	// 请求级兜底上限：part 上限 + 1MiB 余量（边界/其他 part）；超限由 multipart
	// 读取错误路径落 400，part 内超 50MiB 才是契约 413。
	r.Body = http.MaxBytesReader(w, r.Body, openapiUploadMaxBytes+(1<<20))
	mr, err := r.MultipartReader()
	if err != nil {
		s.notifyUploadResult(r.Context(), robotID, uploadResultEvent{Success: false,
			ErrorCode: openapiUpstreamIllegalData, ErrorReason: "请求须为 multipart/form-data（part 名 file）"})
		writeOpenAPIErr(w, http.StatusBadRequest, openapiUpstreamIllegalData, "请求须为 multipart/form-data（part 名 file）")
		return
	}
	var part io.Reader
	var filename string
	for {
		p, perr := mr.NextPart()
		if perr == io.EOF {
			break
		}
		if perr != nil {
			s.notifyUploadResult(r.Context(), robotID, uploadResultEvent{Success: false,
				ErrorCode: openapiUpstreamIllegalData, ErrorReason: "multipart 解析失败: " + perr.Error()})
			writeOpenAPIErr(w, http.StatusBadRequest, openapiUpstreamIllegalData, "multipart 解析失败: "+perr.Error())
			return
		}
		if p.FormName() != "file" {
			continue // 兼容多 part 顺序上传：跳过非 file part
		}
		part, filename = p, p.FileName()
		break
	}
	if part == nil {
		s.notifyUploadResult(r.Context(), robotID, uploadResultEvent{Success: false,
			ErrorCode: openapiUpstreamIllegalData, ErrorReason: "缺名为 file 的 multipart part（b2 契约 part 名=file）"})
		writeOpenAPIErr(w, http.StatusBadRequest, openapiUpstreamIllegalData, "缺名为 file 的 multipart part（b2 契约 part 名=file）")
		return
	}
	// 流式落盘：fileId 为文件主键（能力 URL 依据），磁盘名与用户文件名解耦（防路径穿越）
	fileID := wire.NewUUID()
	dir := s.fileDir()
	if err := os.MkdirAll(dir, 0o755); err != nil {
		s.notifyUploadResult(r.Context(), robotID, uploadResultEvent{Success: false,
			ErrorCode: 101001, ErrorReason: "存储目录不可用: " + err.Error()})
		writeOpenAPIErr(w, http.StatusInternalServerError, 101001, "存储目录不可用: "+err.Error())
		return
	}
	dst := filepath.Join(dir, fileID)
	f, err := os.Create(dst)
	if err != nil {
		s.notifyUploadResult(r.Context(), robotID, uploadResultEvent{Success: false,
			ErrorCode: 101001, ErrorReason: err.Error()})
		writeOpenAPIErr(w, http.StatusInternalServerError, 101001, err.Error())
		return
	}
	hasher := sha256.New()
	size, err := io.Copy(io.MultiWriter(f, hasher), io.LimitReader(part, openapiUploadMaxBytes+1))
	closeErr := f.Close()
	if err == nil {
		err = closeErr
	}
	if err != nil {
		_ = os.Remove(dst)
		s.notifyUploadResult(r.Context(), robotID, uploadResultEvent{Success: false,
			FileID: fileID, ErrorCode: 101001, ErrorReason: err.Error()})
		writeOpenAPIErr(w, http.StatusInternalServerError, 101001, err.Error())
		return
	}
	if size == 0 {
		_ = os.Remove(dst)
		s.notifyUploadResult(r.Context(), robotID, uploadResultEvent{Success: false,
			FileID: fileID, FileName: uploadFileName(filename), ErrorCode: openapiUpstreamIllegalData,
			ErrorReason: "文件为空（b2 负例：空文件 101011）"})
		writeOpenAPIErr(w, http.StatusBadRequest, openapiUpstreamIllegalData, "文件为空（b2 负例：空文件 101011）")
		return
	}
	if size > openapiUploadMaxBytes {
		_ = os.Remove(dst)
		s.notifyUploadResult(r.Context(), robotID, uploadResultEvent{Success: false,
			FileID: fileID, FileName: uploadFileName(filename), Size: size, ErrorCode: openapiUpstreamIllegalData,
			ErrorReason: fmt.Sprintf("文件超上限（%d 字节 > %d；b2 契约 ≤50M）", size, openapiUploadMaxBytes)})
		writeOpenAPIErr(w, http.StatusRequestEntityTooLarge, openapiUpstreamIllegalData,
			fmt.Sprintf("文件超上限（%d 字节 > %d；b2 契约 ≤50M）", size, openapiUploadMaxBytes))
		return
	}
	sum := hex.EncodeToString(hasher.Sum(nil))
	name := filepath.Base(strings.TrimSpace(filename)) // 仅取基名，去路径成分
	if name == "" || name == "." || name == "/" {
		name = fileID
	}
	now := s.Now().UTC()
	// 当日磁盘配额（安全审计 M 系车道，复用 clientlog ③形态）：单 robot 当日
	//（UTC）累计 ≤ 200MiB，超限 429 + 审计。已知边界登记：精确 size 判定需已读
	// 流，故先流式落盘再判——超限即删文件（无元数据行：不计配额、不留字节）；
	// 同 robot 极小概率并发双写越限（本面已有 60QPM 限流兜底，与 clientlog 同口径）。
	used, qerr := s.openapiFileTodayBytesUsed(r.Context(), robotID, now)
	if qerr != nil {
		_ = os.Remove(dst)
		s.notifyUploadResult(r.Context(), robotID, uploadResultEvent{Success: false,
			FileID: fileID, FileName: name, Size: size, Sha256: sum, ErrorCode: 101001,
			ErrorReason: "配额统计失败: " + qerr.Error()})
		writeOpenAPIErr(w, http.StatusInternalServerError, 101001, "配额统计失败: "+qerr.Error())
		return
	}
	if used+size > fileUploadQuotaPerRobotPerDay {
		_ = os.Remove(dst)
		_ = s.DB.InsertAudit(r.Context(), nil, auditKindOpenAPI+"_file_upload_quota_rejected", robotID,
			fmt.Sprintf("fileUpload 当日磁盘配额已满（当日已存 %d 字节，配额 %d 字节，拒绝 size=%d）",
				used, fileUploadQuotaPerRobotPerDay, size), now)
		s.notifyUploadResult(r.Context(), robotID, uploadResultEvent{Success: false,
			FileID: fileID, FileName: name, Size: size, Sha256: sum, ErrorCode: openapiCodeRateLimited,
			ErrorReason: fmt.Sprintf("fileUpload 当日磁盘配额已满（robot=%s 当日已存 %d 字节，配额 %d 字节；次日 UTC 零点重置）",
				robotID, used, fileUploadQuotaPerRobotPerDay)})
		writeOpenAPIErr(w, http.StatusTooManyRequests, openapiCodeRateLimited,
			fmt.Sprintf("fileUpload 当日磁盘配额已满（robot=%s 当日已存 %d 字节，配额 %d 字节；次日 UTC 零点重置）",
				robotID, used, fileUploadQuotaPerRobotPerDay))
		return
	}
	if _, err := s.DB.Exec(r.Context(), `
INSERT INTO openapi_files(file_id, robot_id, name, size, sha256, path, created_ms) VALUES (?,?,?,?,?,?,?)`,
		fileID, robotID, name, size, sum, dst, now.UnixMilli()); err != nil {
		_ = os.Remove(dst)
		s.notifyUploadResult(r.Context(), robotID, uploadResultEvent{Success: false,
			FileID: fileID, FileName: name, Size: size, Sha256: sum, ErrorCode: 101001,
			ErrorReason: err.Error()})
		writeOpenAPIErr(w, http.StatusInternalServerError, 101001, err.Error())
		return
	}
	_ = s.DB.InsertAudit(r.Context(), nil, auditKindOpenAPI+"_file_upload", robotID,
		fmt.Sprintf("fileId=%s name=%s size=%d sha256=%s", fileID, name, size, sum), now)
	scheme := "http"
	if r.TLS != nil {
		scheme = "https"
	}
	fileURL := scheme + "://" + r.Host + "/files/" + fileID
	// S3：成功终态（元数据已落库）→ 推送（url 与响应 data.url 同值）。
	s.notifyUploadResult(r.Context(), robotID, uploadResultEvent{Success: true,
		FileID: fileID, FileName: name, Size: size, Sha256: sum, URL: fileURL})
	writeOpenAPIData(w, http.StatusOK, openapiCodeSuccess, map[string]any{
		"fileId": fileID,
		"url":    fileURL,
		"size":   size,
		"sha256": sum,
	})
}

// signFileAccess 计算文件取回签名（W-ops ④）：hex(HMAC-SHA256(secret,
// "files."+fileId+"."+expMillis))。exp 为毫秒时间戳（全仓 UnixMilli 口径）；
// 密钥复用 OutboxConfig.CallbackSecret（单一密钥源）。
func signFileAccess(secret, fileID string, expMillis int64) string {
	mac := hmac.New(sha256.New, []byte(secret))
	fmt.Fprintf(mac, "files.%s.%d", fileID, expMillis)
	return hex.EncodeToString(mac.Sum(nil))
}

// callbackSecret 返回回调签名密钥（复用 CallbackSecret；worker 未装配 → 空）。
func (s *Server) callbackSecret() string {
	if s.Outbox == nil {
		return ""
	}
	return s.Outbox.cfg.CallbackSecret
}

// verifyFileAccessSigned 校验 ?exp=&sig= 签名取回参数（W-ops ④ 防御纵深渐进）：
// 两参数须同场（缺一 400）；exp 早于当前时刻 403（过期）；密钥未配置（worker
// 未装配或 CallbackSecret 空）时 fail-closed 403（不降级为无鉴权取回）；sig 用
// 恒时比较。返回 false 时已写响应。
func (s *Server) verifyFileAccessSigned(w http.ResponseWriter, r *http.Request, fileID string) bool {
	q := r.URL.Query()
	expStr, sig := q.Get("exp"), q.Get("sig")
	if expStr == "" || sig == "" {
		writeOpenAPIErr(w, http.StatusBadRequest, openapiCodeInvalidBody, "签名取回须同时携带 exp（毫秒时间戳）与 sig")
		return false
	}
	exp, err := strconv.ParseInt(expStr, 10, 64)
	if err != nil || exp <= 0 {
		writeOpenAPIErr(w, http.StatusBadRequest, openapiCodeInvalidBody, "exp 须为正整数毫秒时间戳")
		return false
	}
	if s.Now().UTC().UnixMilli() > exp {
		writeOpenAPIErr(w, http.StatusForbidden, openapiCodeFileSignatureInvalid, "签名已过期（exp 早于当前时刻）")
		return false
	}
	secret := s.callbackSecret()
	if secret == "" {
		writeOpenAPIErr(w, http.StatusForbidden, openapiCodeFileSignatureInvalid,
			"签名密钥未配置（-callback-secret）——签名取回不可用（fail-closed）")
		return false
	}
	if !hmac.Equal([]byte(sig), []byte(signFileAccess(secret, fileID, exp))) {
		writeOpenAPIErr(w, http.StatusForbidden, openapiCodeFileSignatureInvalid, "签名校验失败")
		return false
	}
	return true
}

// HandleFileGet GET /files/{fileId}：上传文件取回（218 fileUrl 闭环的取数面）。
// 鉴权口径（登记）：**能力 URL**——fileId 为 128-bit 随机 UUID（不可枚举），不带
// Bearer；设备端（WS 会话主体，无 HTTP Bearer 凭据）据此直接拉取文件。若部署侧
// 需收紧，置于反代层加内网/签名约束（05 矩阵登记此取舍）。
//
// W-ops ④ 防御纵深渐进：?exp=&sig= 签名参数**在场**时强制校验（exp=毫秒时间戳，
// sig=signFileAccess，密钥复用 CallbackSecret）；无签名参数保持现状（能力 URL
// 不变，兼容 218 fileUrl 直引用），但响应头由 private,max-age=3600 改 no-store
// （能力 URL 不应被中间缓存驻留——渐进收紧第一步，强制全量签名待部署侧就绪）。
func (s *Server) HandleFileGet(w http.ResponseWriter, r *http.Request) {
	if !methodGuard(w, r, "GET, HEAD", http.MethodGet, http.MethodHead) {
		return
	}
	fileID := r.PathValue("fileId")
	if r.URL.Query().Get("exp") != "" || r.URL.Query().Get("sig") != "" {
		if !s.verifyFileAccessSigned(w, r, fileID) {
			return
		}
	}
	rows, err := s.DB.QueryDump(r.Context(),
		`SELECT name, path FROM openapi_files WHERE file_id = ?`, fileID)
	if err != nil {
		writeOpenAPIErr(w, http.StatusInternalServerError, 101001, err.Error())
		return
	}
	if len(rows) != 1 {
		writeOpenAPIErr(w, http.StatusNotFound, openapiCodeNotFound, "文件不存在")
		return
	}
	name, path := rows[0][0], rows[0][1]
	f, err := os.Open(path) //nolint:gosec // path 来自本服务落库的受控路径（非用户输入）
	if err != nil {
		writeOpenAPIErr(w, http.StatusNotFound, openapiCodeNotFound, "文件已缺失（元数据残留）")
		return
	}
	defer func() { _ = f.Close() }()
	ct := mime.TypeByExtension(filepath.Ext(name))
	if ct == "" {
		ct = "application/octet-stream"
	}
	w.Header().Set("Content-Type", ct)
	w.Header().Set("Content-Disposition", `attachment; filename="`+strings.ReplaceAll(strings.ReplaceAll(name, `"`, ``), "\n", "")+`"`)
	w.Header().Set("Cache-Control", "no-store")
	http.ServeContent(w, r, name, time.Time{}, f)
}

// openapiRobotSettingsUpdateRequest b2 §2.1 请求体（指针判空区分「未提供」与 0/空串）。
type openapiRobotSettingsUpdateRequest struct {
	OpenCallback *int    `json:"openCallback"` // 必填：0 关 / 1 开
	ReplyAll     *string `json:"replyAll"`     // 必填：回复策略（取值集上游未公布，非空即可）
	CallbackURL  string  `json:"callbackUrl"`  // 选填：QA 回调 url
}

// HandleRobotInfoUpdate POST /robot/robotInfo/update?robotId=（b2 §2.1 QA 面消息
// 回调配置）。持久化 openapi_robot_settings；响应 {code:0,message:success}。
//
// 语义边界（S3 闭环后更新，2026-11-10）：本端点落**配置事实**；该 callbackUrl
// 现承载文件上传结果推送（notifyUploadResult：/fileUpload/upload 终态 → outbox
// upload_result 行，openCallback=1 且 callback_url 非空才推）。QA 面「新消息
// 推送」分发仍不在本端点（消息事件走设备帧旁路 → openapi_callbacks type=11
// 绑定，events.go HandleTextMessagePush——两注册面并行，登记于此）。callbackUrl
// 提供时受 SR-09 loopback 纪律约束（与回调绑定同款，AllowNonLoopbackCallbacks
// 显式放行例外）。
func (s *Server) HandleRobotInfoUpdate(w http.ResponseWriter, r *http.Request) {
	if !methodGuard(w, r, "POST", http.MethodPost) {
		return
	}
	robotID, ok := s.uploadGuard(w, r)
	if !ok {
		return
	}
	var req openapiRobotSettingsUpdateRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req); err != nil {
		writeOpenAPIErr(w, http.StatusBadRequest, openapiUpstreamIllegalData, "请求体须为 JSON 对象 {openCallback, replyAll, callbackUrl}")
		return
	}
	if req.OpenCallback == nil || (*req.OpenCallback != 0 && *req.OpenCallback != 1) {
		writeOpenAPIErr(w, http.StatusBadRequest, openapiUpstreamIllegalData, "openCallback 必填且须为 0（关）/1（开）")
		return
	}
	if req.ReplyAll == nil || strings.TrimSpace(*req.ReplyAll) == "" {
		writeOpenAPIErr(w, http.StatusBadRequest, openapiUpstreamIllegalData, "replyAll 必填（回复策略，上游契约必填项）")
		return
	}
	if u := strings.TrimSpace(req.CallbackURL); u != "" {
		parsed, perr := url.Parse(u)
		if perr != nil || (parsed.Scheme != "http" && parsed.Scheme != "https") || parsed.Host == "" {
			writeOpenAPIErr(w, http.StatusBadRequest, openapiUpstreamIllegalData, "callbackUrl 须为合法 http(s) URL")
			return
		}
		if !s.AllowNonLoopbackCallbacks && !isLoopbackHostURL(parsed) {
			writeOpenAPIErr(w, http.StatusForbidden, openapiCodeNotWhitelisted,
				"默认禁外网：callbackUrl 仅允许 loopback 接收器（SR-09）；外网须部署侧显式放行并强制 TLS（SR-01）")
			return
		}
	}
	now := s.Now().UTC()
	if _, err := s.DB.Exec(r.Context(), `
INSERT INTO openapi_robot_settings(robot_id, open_callback, reply_all, callback_url, updated_ms)
VALUES (?,?,?,?,?)
ON CONFLICT(robot_id) DO UPDATE SET open_callback=excluded.open_callback,
 reply_all=excluded.reply_all, callback_url=excluded.callback_url, updated_ms=excluded.updated_ms`,
		robotID, *req.OpenCallback, strings.TrimSpace(*req.ReplyAll), strings.TrimSpace(req.CallbackURL), now.UnixMilli()); err != nil {
		writeOpenAPIErr(w, http.StatusInternalServerError, 101001, err.Error())
		return
	}
	_ = s.DB.InsertAudit(r.Context(), nil, auditKindOpenAPI+"_robot_info_update", robotID,
		fmt.Sprintf("openCallback=%d replyAll=%s callbackUrl=%s", *req.OpenCallback, strings.TrimSpace(*req.ReplyAll), strings.TrimSpace(req.CallbackURL)), now)
	writeOpenAPIData(w, http.StatusOK, openapiCodeSuccess, nil)
}

// clientlogTodayBytesUsed 统计该 robot 当日（服务端 UTC）clientlog 的现存磁盘
// 大小和（W-ops ③ 配额口径）：当日元数据行逐条 os.Stat 对应文件，已缺失（运维
// 清理）不计——即「clientlogs 目录现有文件大小和」；元数据表提供 robot 归属。
func (s *Server) clientlogTodayBytesUsed(ctx context.Context, robotID string, now time.Time) (int64, error) {
	dayStart := time.Date(now.Year(), now.Month(), now.Day(), 0, 0, 0, 0, time.UTC).UnixMilli()
	rows, err := s.DB.QueryDump(ctx,
		`SELECT file_id, size FROM clientlog_uploads WHERE robot_id = ? AND created_ms >= ?`, robotID, dayStart)
	if err != nil {
		return 0, err
	}
	dir := filepath.Join(s.fileDir(), "clientlogs")
	var total int64
	for _, row := range rows {
		size, _ := strconv.ParseInt(row[1], 10, 64)
		if _, serr := os.Stat(filepath.Join(dir, row[0]+".zip")); serr == nil {
			total += size
		}
	}
	return total, nil
}

// openapiFileTodayBytesUsed 统计该 robot 当日（服务端 UTC）/fileUpload/upload
// 现存磁盘大小和（口径与 clientlogTodayBytesUsed 同源）：当日 openapi_files
// 元数据行逐条 os.Stat 对应文件，已缺失（运维清理）不计——元数据表提供 robot
// 归属，path 为本服务落库的受控路径。
func (s *Server) openapiFileTodayBytesUsed(ctx context.Context, robotID string, now time.Time) (int64, error) {
	dayStart := time.Date(now.Year(), now.Month(), now.Day(), 0, 0, 0, 0, time.UTC).UnixMilli()
	rows, err := s.DB.QueryDump(ctx,
		`SELECT path, size FROM openapi_files WHERE robot_id = ? AND created_ms >= ?`, robotID, dayStart)
	if err != nil {
		return 0, err
	}
	var total int64
	for _, row := range rows {
		size, _ := strconv.ParseInt(row[1], 10, 64)
		if _, serr := os.Stat(row[0]); serr == nil {
			total += size
		}
	}
	return total, nil
}

// HandleClientLogUpload POST /robot/clientLog/upload（510 契约端点，W-M6 W2）：
// multipart form 字段 robotId/clientVersion/deviceInfo + 文件 part（名 file，
// 字段名上游未显式——按等价取 file）。zip 落盘 fileDir/clientlogs/（UUID 磁盘名
// 防穿越），元数据+审计入库。要求当前 v2 设备凭据和服务端 robot 绑定。
// 旧免鉴权客户端及 OpenAPI 业务令牌不可代替设备身份。
var clientlogWriteMu sync.Mutex

func (s *Server) HandleClientLogUpload(w http.ResponseWriter, r *http.Request) {
	if !methodGuard(w, r, "POST", http.MethodPost) {
		return
	}
	// Ignore proxy-supplied headers: only the socket peer is a trusted IP here.
	peer, err := netip.ParseAddrPort(r.RemoteAddr)
	ipKey := "invalid-peer"
	if err == nil {
		ipKey = peer.Addr().Unmap().String()
	} else if ip, e := netip.ParseAddr(r.RemoteAddr); e == nil {
		ipKey = ip.Unmap().String()
	}
	if !s.openapiLimiter.allow("clientlog-ip:"+ipKey, s.Now().UTC()) {
		writeOpenAPIErr(w, http.StatusTooManyRequests, openapiCodeRateLimited, "clientlog rate limit")
		return
	}
	auth := strings.Fields(r.Header.Get("Authorization"))
	if len(auth) != 2 || !strings.EqualFold(auth[0], "Bearer") {
		writeOpenAPIErr(w, http.StatusUnauthorized, 101001, "device authentication required")
		return
	}
	deviceID := r.Header.Get("X-Device-ID")
	dev, valid, err := s.Hub.AuthenticateDeviceToken(r.Context(), deviceID, auth[1])
	if err != nil {
		writeOpenAPIErr(w, http.StatusInternalServerError, 101001, "device authentication unavailable")
		return
	}
	if !valid {
		writeOpenAPIErr(w, http.StatusUnauthorized, 101001, "invalid device credential")
		return
	}
	robotID := dev.RobotID
	if robotID == "" {
		writeOpenAPIErr(w, http.StatusForbidden, 101001, "device has no robot binding")
		return
	}
	if claimed := strings.TrimSpace(r.URL.Query().Get("robotId")); claimed != "" && claimed != robotID {
		writeOpenAPIErr(w, http.StatusForbidden, 101001, "robot binding mismatch")
		return
	}
	if !s.openapiLimiter.allow("clientlog-device:"+dev.DeviceID, s.Now().UTC()) {
		writeOpenAPIErr(w, http.StatusTooManyRequests, openapiCodeRateLimited, "clientlog rate limit")
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, openapiUploadMaxBytes+(1<<20))
	mr, err := r.MultipartReader()
	if err != nil {
		writeOpenAPIErr(w, http.StatusBadRequest, openapiUpstreamIllegalData, "请求须为 multipart/form-data")
		return
	}
	var fileBuf bytes.Buffer
	var filename string
	form := map[string]string{}
	for {
		p, perr := mr.NextPart()
		if perr == io.EOF {
			break
		}
		if perr != nil {
			writeOpenAPIErr(w, http.StatusBadRequest, openapiUpstreamIllegalData, "multipart 解析失败: "+perr.Error())
			return
		}
		if p.FormName() == "file" {
			// file 内容必须在本轮循环内立即读完——继续 NextPart() 会消费掉当前
			// part（2026-11-04 E2E 实证「上传内容为空」根因）。filename 留审计。
			filename = p.FileName()
			if _, err := io.Copy(&fileBuf, io.LimitReader(p, openapiUploadMaxBytes+1)); err != nil {
				writeOpenAPIErr(w, http.StatusBadRequest, openapiUpstreamIllegalData, "文件读取失败: "+err.Error())
				return
			}
			continue
		}
		if f := p.FormName(); f == "robotId" || f == "clientVersion" || f == "deviceInfo" {
			buf, _ := io.ReadAll(io.LimitReader(p, 256))
			form[f] = string(buf)
		}
	}
	_ = filename
	if fileBuf.Len() == 0 {
		writeOpenAPIErr(w, http.StatusBadRequest, openapiUpstreamIllegalData, "缺文件 part（名 file）或内容为空")
		return
	}
	if claimed := strings.TrimSpace(form["robotId"]); claimed != "" && claimed != robotID {
		writeOpenAPIErr(w, http.StatusForbidden, 101001, "robot binding mismatch")
		return
	}
	if fileBuf.Len() > openapiUploadMaxBytes {
		writeOpenAPIErr(w, http.StatusBadRequest, openapiUpstreamIllegalData, "file exceeds 50MiB")
		return
	}
	// Serialize quota check, file write and metadata insertion across Server
	// instances in this process. Deployment must use a single writer process.
	clientlogWriteMu.Lock()
	defer clientlogWriteMu.Unlock()
	current, valid, err := s.Hub.AuthenticateDeviceToken(r.Context(), deviceID, auth[1])
	if err != nil {
		writeOpenAPIErr(w, http.StatusInternalServerError, 101001, "device authentication unavailable")
		return
	}
	if !valid || current.RobotID != robotID || current.TokenVersion != dev.TokenVersion {
		writeOpenAPIErr(w, http.StatusUnauthorized, 101001, "device credential or binding changed")
		return
	}
	used, qerr := s.clientlogTodayBytesUsed(ctxOf(r), robotID, s.Now().UTC())
	if qerr != nil {
		writeOpenAPIErr(w, http.StatusInternalServerError, 101001, "配额统计失败: "+qerr.Error())
		return
	}
	if used+int64(fileBuf.Len()) > clientlogQuotaPerRobotPerDay {
		writeOpenAPIErr(w, http.StatusTooManyRequests, openapiCodeRateLimited,
			fmt.Sprintf("clientlog 当日磁盘配额已满（robot=%s 当日已存 %d 字节，配额 %d 字节；次日 UTC 零点重置）",
				robotID, used, clientlogQuotaPerRobotPerDay))
		return
	}
	fileID := wire.NewUUID()
	dir := filepath.Join(s.fileDir(), "clientlogs")
	if err := os.MkdirAll(dir, 0o700); err != nil {
		writeOpenAPIErr(w, http.StatusInternalServerError, 101001, "存储目录不可用: "+err.Error())
		return
	}
	dst := filepath.Join(dir, fileID+".zip")
	size := int64(fileBuf.Len())
	if err := os.WriteFile(dst, fileBuf.Bytes(), 0o600); err != nil {
		writeOpenAPIErr(w, http.StatusInternalServerError, 101001, err.Error())
		return
	}
	now := s.Now().UTC()
	// 元数据落库（W-ops ③）：配额归属与 robot 维度对账依据；失败即清理落盘文件
	// （不留无元数据的孤儿字节——孤儿不计配额但占磁盘）。
	result, err := s.DB.Exec(ctxOf(r), `
INSERT INTO clientlog_uploads(file_id, robot_id, size, created_ms)
SELECT ?, robot_id, ?, ? FROM devices
WHERE device_id = ? AND robot_id = ? AND token_hash = ? AND token_version = ? AND status IN ('active','paused')`,
		fileID, size, now.UnixMilli(), dev.DeviceID, robotID, dev.TokenHash, dev.TokenVersion)
	if err != nil {
		_ = os.Remove(dst)
		writeOpenAPIErr(w, http.StatusInternalServerError, 101001, "clientlog metadata write failed")
		return
	}
	inserted, err := result.RowsAffected()
	if err != nil || inserted != 1 {
		_ = os.Remove(dst)
		writeOpenAPIErr(w, http.StatusUnauthorized, 101001, "device credential or binding changed")
		return
	}
	_ = s.DB.InsertAudit(ctxOf(r), nil, "clientlog_upload", robotID,
		fmt.Sprintf("fileId=%s size=%d clientVersion=%s deviceInfo=%s", fileID, size, form["clientVersion"], form["deviceInfo"]), now)
	writeOpenAPIData(w, http.StatusOK, openapiCodeSuccess, map[string]any{
		"fileId": fileID, "size": size, "robotId": robotID,
		"clientVersion": form["clientVersion"], "deviceInfo": form["deviceInfo"],
	})
}

// ctxOf 便捷取请求 ctx。
func ctxOf(r *http.Request) context.Context { return r.Context() }

// HandleRobotInfoProbe GET /robot/robotInfo（WP-7 2026-11-17：307 配置重拉面）。
// 上游文档形态：App 收到 307 ROBOT_CONFIG_UPDATED 通知后 GET 本端点做全量重拉，
// App 侧只消费 HTTP 可达性（DevicePortImpls.AppConfig.refreshRemoteConfig）。
// 该路由此前不存在，307 执行恒 404 失败。语义边界：本端点是**无鉴权的配置面
// 存活探测**——不查库、不携带任何设备/租户/机器人数据（无鉴权信息面=零泄露），
// 恒回 {code:0,data:{endpoint,reachable}}；真实配置下发走会话内控制帧
// （901~904/601），不经本端点。
func (s *Server) HandleRobotInfoProbe(w http.ResponseWriter, r *http.Request) {
	if !methodGuard(w, r, "GET", http.MethodGet) {
		return
	}
	writeOpenAPIData(w, http.StatusOK, openapiCodeSuccess, map[string]any{
		"endpoint":  "robotInfo",
		"reachable": true,
	})
}
