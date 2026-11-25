// v2 安全会话端点（spec §5）：会话创建（含 §5.5.1 Ed25519 重协商换发）与
// WS 建连（hello 协商 / 逐帧验签 / seq/eventId / 45s 失联关闭 / 903 重同步）。
package gateway

import (
	"context"
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strconv"
	"sync"
	"time"

	"github.com/gorilla/websocket"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// v2Session 为一条已建立的 v2 设备会话（内存态；持久镜像在 device_sessions 表）。
type v2Session struct {
	OrdinarySendAuthority bool
	admissionMu           sync.Mutex
	sendMu                sync.Mutex
	ReliableReady         bool
	Reliable              bool
	ReliableAttempts      map[string]bool
	ReliableIncarnation   string
	ID                    string
	DeviceID              string
	TokenHex              string
	TokenVersion          int64
	// Captured only from the persisted session registration, never wire metadata.
	PairingOwner sqlite.PairingOwner

	ServerX25519Private string
	DeviceX25519Public  string
	EncryptMax          int
	LastEpoch           int64

	InSeq  int64 // 最近合法设备→服务端 seq（严格递增校验）
	OutSeq int64 // 已分配的最高服务端→设备 seq（自 hello.lastReceivedSeq 起步）

	KSession []byte // 懒派生会话密钥（X25519+HKDF，spec §5.3）

	mu      sync.Mutex
	conn    *websocket.Conn
	writeMu sync.Mutex
	nonces  map[string]time.Time // 设备→服务端 nonce 5 分钟去重窗
	closed  bool
}

// nonceSeen 登记/查询设备 nonce（5 分钟窗口；重复 → true）。
func (s *v2Session) nonceSeen(nonce string, now time.Time, window time.Duration) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.nonces == nil {
		s.nonces = map[string]time.Time{}
	}
	for k, ts := range s.nonces {
		if now.Sub(ts) > window {
			delete(s.nonces, k)
		}
	}
	if _, dup := s.nonces[nonce]; dup {
		return true
	}
	s.nonces[nonce] = now
	return false
}

// renegNonceWindow 重协商 nonce 单次化窗口（M-2，安全审计 TOP5：覆盖 §5.5.1
// ±30s ts 容差数倍，窗口滑出后同一 nonce 理论上可复用，但 ts 已失效兜底拒绝）。
const renegNonceWindow = 5 * time.Minute

// renegotiateNonceSeen 登记/查询凭据重协商 nonce（Hub 级 5 分钟去重窗；重复 →
// true）。M-2：重协商证据 Ed25519(deviceId|ts|nonce) 单次化——同一签名证据
// 在窗口内重放被拒；仅在 Ed25519 验签**通过后**登记（无私钥者无法抢占合法
// nonce 造成 DoS）。形态复刻 v2Session.nonceSeen（会话前无 v2Session 可挂）。
func (h *Hub) renegotiateNonceSeen(nonce string, now time.Time) bool {
	h.renegMu.Lock()
	defer h.renegMu.Unlock()
	if h.renegNonce == nil {
		h.renegNonce = map[string]time.Time{}
	}
	for k, ts := range h.renegNonce {
		if now.Sub(ts) > renegNonceWindow {
			delete(h.renegNonce, k)
		}
	}
	if _, dup := h.renegNonce[nonce]; dup {
		return true
	}
	h.renegNonce[nonce] = now
	return false
}

// ---- POST /api/v2/device-sessions ----

type createSessionRequest struct {
	DeviceID string `json:"deviceId"`
	// 可选：设备轮换新临时公钥（默认沿用设备登记值）
	X25519EphemeralPublicKey string `json:"x25519EphemeralPublicKey,omitempty"`
	// 凭据续期（§5.5.1）：服务端无活动凭据（重启后）时必填
	Renegotiate *renegotiateProof `json:"renegotiate,omitempty"`
}

type renegotiateProof struct {
	Ts        int64  `json:"ts"`
	Nonce     string `json:"nonce"`
	Signature string `json:"signature"` // hex Ed25519(UTF-8(deviceId|ts|nonce))
}

type createSessionResponse struct {
	RecoveryBinding       *sqlite.RecoveryIdentity `json:"recoveryBinding,omitempty"`
	SessionID             string                   `json:"sessionId"`
	WsPath                string                   `json:"wsPath"`
	ServerX25519PublicKey string                   `json:"serverX25519PublicKey"`
	HeartbeatIntervalSecs int                      `json:"heartbeatIntervalSeconds"`
	SessionTimeoutSecs    int                      `json:"sessionTimeoutSeconds"`
	// 凭据换发时携带（§5.5.1；deviceToken 仅此一次返回）
	CredentialRotated bool   `json:"credentialRotated,omitempty"`
	DeviceToken       string `json:"deviceToken,omitempty"`
	TokenVersion      int64  `json:"tokenVersion,omitempty"`
}

// HandleCreateSession 处理 POST /api/v2/device-sessions。
func (h *Hub) HandleCreateSession(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSONError(w, http.StatusMethodNotAllowed, "METHOD_NOT_ALLOWED", "仅 POST")
		return
	}
	var req createSessionRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<10)).Decode(&req); err != nil {
		writeJSONError(w, http.StatusBadRequest, "INVALID_BODY", "请求体解析失败")
		return
	}
	if !wire.DeviceIDPattern.MatchString(req.DeviceID) {
		writeJSONError(w, http.StatusBadRequest, "INVALID_DEVICE_ID", "deviceId 须匹配 ^[A-Za-z0-9._-]{8,64}$")
		return
	}
	dev, ok, err := h.DB.GetDevice(r.Context(), req.DeviceID)
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, "STORE", err.Error())
		return
	}
	if !ok {
		writeJSONError(w, http.StatusForbidden, "UNKNOWN_DEVICE", "设备未配对，请先走 POST /api/v2/pair")
		return
	}

	cred := h.getCred(req.DeviceID)
	resp := createSessionResponse{HeartbeatIntervalSecs: 15, SessionTimeoutSecs: 45}
	// Missing credentials or explicit signed renewal (including a client recovering
	// from 4404) must use the same verified, replay-protected renewal transaction.
	// Never ignore a supplied proof merely because the server still has a cache.
	if cred == nil || req.Renegotiate != nil {
		if req.Renegotiate == nil {
			writeJSONError(w, http.StatusUnauthorized, "RENEGOTIATION_REQUIRED",
				"服务端无活动凭据（重启/撤销后），须携带 renegotiate{ts,nonce,signature}=Ed25519(deviceId|ts|nonce)（spec §5.5.1）")
			return
		}
		newCred, err := h.prepareRenegotiation(dev, req)
		if err != nil {
			writeJSONError(w, http.StatusUnauthorized, "RENEGOTIATE_FAILED", err.Error())
			return
		}
		cred = newCred
		resp.CredentialRotated = true
		resp.DeviceToken = newCred.TokenHex
		resp.TokenVersion = newCred.TokenVersion
	}

	srvPriv, srvPub, err := wire.GenerateX25519()
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, "KEYGEN", err.Error())
		return
	}
	devicePub := req.X25519EphemeralPublicKey
	if devicePub == "" {
		devicePub = dev.DeviceX25519Public
	}
	if !wire.PublicKeyPattern.MatchString(devicePub) {
		writeJSONError(w, http.StatusBadRequest, "INVALID_X25519_PUBLIC_KEY", "x25519EphemeralPublicKey 须为 64 字符 hex")
		return
	}
	sessionID := wire.NewUUID()
	session := sqlite.Session{
		SessionID: sessionID, DeviceID: req.DeviceID,
		ServerX25519Private: srvPriv, ServerX25519Public: srvPub,
		DeviceX25519Public: devicePub, CreatedAt: h.Now().UTC(),
	}
	if resp.CredentialRotated {
		err = h.commitRenegotiatedSession(r.Context(), dev, cred, session)
	} else {
		err = h.DB.CreateSessionForRegistration(r.Context(), dev, session)
	}
	if err != nil {
		if errors.Is(err, sqlite.ErrCredentialChanged) {
			writeJSONError(w, http.StatusUnauthorized, "RENEGOTIATE_FAILED", err.Error())
		} else {
			writeJSONError(w, http.StatusInternalServerError, "STORE", err.Error())
		}
		return
	}
	// Only the authenticated credential-renewal branch may assert continuity.
	// The unproved create-session path deliberately cannot issue this assertion.
	if resp.CredentialRotated && r.Header.Get("X-WorkTool-Recovery-Binding") == "1" {
		binding, bindingErr := h.DB.RecoveryIdentityFor(r.Context(), dev.DeviceID, sha256Hex(cred.TokenHex), cred.TokenVersion)
		if bindingErr != nil {
			writeJSONError(w, http.StatusInternalServerError, "STORE", bindingErr.Error())
			return
		}
		resp.RecoveryBinding = binding
	}
	resp.SessionID = sessionID
	resp.WsPath = "/api/v2/device-sessions/" + sessionID
	resp.ServerX25519PublicKey = srvPub
	writeJSONStatus(w, http.StatusCreated, resp)
}

// prepareRenegotiation 验证 Ed25519(deviceId|ts|nonce) 并签发新凭据（复用配对注册的签名公钥）。
func (h *Hub) prepareRenegotiation(dev sqlite.Device, req createSessionRequest) (*LiveCred, error) {
	p := req.Renegotiate
	if p == nil || p.Nonce == "" || p.Signature == "" {
		return nil, errors.New("renegotiate 缺 ts/nonce/signature")
	}
	if d := h.Now().UTC().UnixMilli() - p.Ts; d > 30_000 || d < -30_000 {
		return nil, errors.New("renegotiate ts 超出 ±30s 容差")
	}
	pubBytes, err := hex.DecodeString(dev.Ed25519PublicKey)
	if err != nil || len(pubBytes) != ed25519.PublicKeySize {
		return nil, errors.New("设备签名公钥未注册或非法（须先完成配对）")
	}
	sig, err := hex.DecodeString(p.Signature)
	if err != nil {
		return nil, errors.New("signature 非 hex")
	}
	msg := []byte(fmt.Sprintf("%s|%d|%s", req.DeviceID, p.Ts, p.Nonce))
	if !ed25519.Verify(ed25519.PublicKey(pubBytes), msg, sig) {
		return nil, errors.New("Ed25519 签名验证失败")
	}
	// M-2（安全审计 TOP5）：nonce 单次化（Hub 级 5 分钟内存去重窗）——验签通过
	// 后登记，同一签名证据窗口内重放即拒（凭据换发为一次性操作）。
	if h.renegotiateNonceSeen(p.Nonce, h.Now().UTC()) {
		return nil, errors.New("renegotiate nonce 重放（证据单次有效）")
	}
	// 会话级打点（审计复核收口）：换发证据验签通过，准予轮换。
	h.logSessionEvent("renegotiate", dev.DeviceID, "", dev.TokenVersion)
	tokenHex, err := wire.RandomHex(32)
	if err != nil {
		return nil, err
	}
	return &LiveCred{DeviceID: dev.DeviceID, TokenHex: tokenHex, TokenVersion: dev.TokenVersion + 1}, nil
}

// Serialize this Hub's renewal commit/publication so a later renewal cannot be
// published before an earlier commit. Pair and existing live-session revocation
// semantics are separate; this is not a general credential revocation barrier.
func (h *Hub) commitRenegotiatedSession(ctx context.Context, dev sqlite.Device, cred *LiveCred, session sqlite.Session) error {
	h.renewCommitMu.Lock()
	err := h.DB.RenewSession(ctx, dev, sha256Hex(cred.TokenHex), session)
	if err == nil {
		h.putCred(cred)
	}
	h.renewCommitMu.Unlock()
	if err != nil {
		return err
	}
	h.logSessionEvent("token_version_rotated", dev.DeviceID, "", cred.TokenVersion)
	return nil
}

// ---- 会话级结构化日志（审计复核收口，2026-11-05）----
// 审计复核曾因服务端无会话打点，只能以 devices.token_version 间接佐证凭据自愈；
// 本组日志补齐会话生命周期四点：hello / hello_ack / renegotiate /
// token_version_rotated。行内仅含 deviceId 短哈希（SHA-256 前 8 hex，原始 ID 与
// token/签名/nonce/私钥等敏感材料绝不落日志）与事件元数据。

// shortDeviceHash 返回 deviceId 短哈希（SHA-256 前 4 字节 → 8 hex）：日志关联键，
// 替代原始 ID。
func shortDeviceHash(deviceID string) string {
	sum := sha256.Sum256([]byte(deviceID))
	return hex.EncodeToString(sum[:4])
}

// logSessionEvent 打一条会话级结构化日志行（sessionID 为空 = 事件发生在会话建立
// 前，如凭据换发，以 "-" 占位）。
func (h *Hub) logSessionEvent(event, deviceID, sessionID string, tokenVersion int64) {
	if sessionID == "" {
		sessionID = "-"
	}
	h.Log.Printf("gateway: session event=%s device=%s session=%s tokenVersion=%d ts=%s",
		event, shortDeviceHash(deviceID), sessionID, tokenVersion,
		h.Now().UTC().Format(time.RFC3339))
}

func sha256Hex(s string) string {
	sum := sha256.Sum256([]byte(s))
	return hex.EncodeToString(sum[:])
}

// notifySessionEvent 尽力通知会话生命周期事件（S1 type 5/6 触发点）。下线通知
// 发生在 serveV2 返回路径——请求 ctx 多已随连接关闭而取消，统一脱钩为独立有界
// ctx（上线路径同型，单一路径一致）；钩子失败仅日志，不影响会话生命周期与
// 既有清理（CloseSession 等照旧）。
func (h *Hub) notifySessionEvent(ctx context.Context, deviceID string, online bool) {
	if h.SessionEventHook == nil {
		return
	}
	nctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
	defer cancel()
	defer func() {
		if recovered := recover(); recovered != nil {
			h.Log.Printf("gateway: session event hook panicked; event not retried")
		}
	}()
	h.SessionEventHook(nctx, deviceID, online)
}

// ---- WS /api/v2/device-sessions/{sessionId} ----

// HandleDeviceSessionWS 处理 v2 会话 WebSocket。
func (h *Hub) HandleDeviceSessionWS(w http.ResponseWriter, r *http.Request) {
	sessionID := r.PathValue("sessionId")
	row, ok, err := h.DB.GetSession(r.Context(), sessionID)
	if err != nil {
		http.Error(w, "store error", http.StatusInternalServerError)
		return
	}
	if !ok || row.State == "closed" {
		http.Error(w, `{"error":"SESSION_NOT_FOUND"}`, http.StatusNotFound)
		return
	}
	owner, _, err := h.DB.SessionPairingOwner(r.Context(), sessionID, row.DeviceID)
	if err != nil {
		http.Error(w, `{"error":"PAIRING_CHANGED"}`, http.StatusUnauthorized)
		return
	}
	cred := h.getCred(row.DeviceID)
	if cred == nil {
		// 会话创建时的凭据已失忆（重启）：须重建会话并重协商换发
		http.Error(w, `{"error":"RENEGOTIATION_REQUIRED"}`, http.StatusUnauthorized)
		return
	}
	conn, err := h.upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	conn.SetReadLimit(wsReadLimit) // H-2 OOM 面：升级后即设单帧读上限（1 MiB）
	s := &v2Session{
		ID: sessionID, DeviceID: row.DeviceID,
		TokenHex: cred.TokenHex, TokenVersion: cred.TokenVersion,
		PairingOwner:        owner,
		ServerX25519Private: row.ServerX25519Private,
		DeviceX25519Public:  row.DeviceX25519Public,
		nonces:              map[string]time.Time{},
		conn:                conn,
	}
	h.serveV2(r.Context(), s, conn)
}

// serveV2 为 v2 会话主循环：hello 协商 → 读循环（§5.2.4 校验顺序）。
func (h *Hub) serveV2(ctx context.Context, s *v2Session, conn *websocket.Conn) {
	const sessionTimeout = 45 * time.Second // spec §3 冻结值

	// hello 首帧（10s 内）
	_ = conn.SetReadDeadline(h.Now().Add(10 * time.Second))
	_, data, err := conn.ReadMessage()
	if err != nil {
		closeWith(&s.writeMu, conn, wire.CloseFrameInvalid, "hello 超时/读失败")
		return
	}
	hello, frameErr := wire.DecodeHello(data)
	if frameErr != nil {
		h.rejectV2(s, conn, asFrameErr(frameErr))
		return
	}
	if hello.DeviceID != s.DeviceID {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseFrameInvalid, Msg: "deviceId 与会话不匹配"})
		return
	}
	// §5.2.4 校验顺序：格式（DecodeHello 已过）→ tokenVersion → ts → nonce → hmac → seq/eventId
	if hello.TokenVersion != s.TokenVersion || hello.Meta.TokenVersion != s.TokenVersion {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseTokenVersion, Msg: "tokenVersion 校验失败"})
		return
	}
	now := h.Now().UTC()
	if d := now.UnixMilli() - hello.Meta.Ts; d > 30_000 || d < -30_000 {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseClockSkew, Msg: "ts 超出 ±30s 容差"})
		return
	}
	if s.nonceSeen(hello.Meta.Nonce, now, 5*time.Minute) {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseNonceReplay, Msg: "nonce 重放"})
		return
	}
	digest, err := wire.PayloadDigest(0, nil, "") // hello 为空载荷帧
	if err != nil {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseFrameInvalid, Msg: err.Error()})
		return
	}
	if ok, _ := wire.VerifyHMAC(s.TokenHex, hello.Meta.HMAC, "", hello.Meta.EventID, 1, hello.Meta.Ts, hello.Meta.Nonce, digest); !ok {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseAuthFailure, Msg: "hello HMAC 验签失败"})
		return
	}
	// Authentication proves this session before its server-owned pairing can
	// become trusted dispatch context. Re-pairing fences old session rows.
	ctx, err = h.authenticatedSessionContext(ctx, s)
	if err != nil {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseAuthFailure, Msg: "session pairing changed"})
		return
	}
	if hello.Meta.Seq != 1 {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseSeqOrEventID, Msg: "hello seq 须为 1"})
		return
	}
	if dup, conflict, err := h.DB.RememberInboundEvent(ctx, s.DeviceID, hello.Meta.EventID, digest, "hello", now); err != nil || dup || conflict {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseSeqOrEventID, Msg: "hello eventId 冲突"})
		return
	}

	// 注册会话（一设备一活动会话：旧会话被顶替即关闭——501013 多端互踢语义在 v2
	// 由会话唯一性承载，spec §3）

	// announced（S1）：本会话是否已发出上线通知——hello_ack 前失败的会话从未
	//「上线」，关闭时不补发下线（未建立的会话无生命周期事件）。
	announced := false
	defer func() {
		unlock := h.lockSessionLifecycle(s.DeviceID)
		h.mu.Lock()
		current := h.v2ByDev[s.DeviceID] == s
		if h.v2[s.ID] == s {
			delete(h.v2, s.ID)
		}
		if current {
			delete(h.v2ByDev, s.DeviceID)
		}
		h.mu.Unlock()
		// Losing ownership is permanent, even after a successor has disconnected.
		if announced && current {
			h.notifySessionEvent(ctx, s.DeviceID, false)
		}
		unlock()
		cleanupCtx, cancelCleanup := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
		defer cancelCleanup()
		_ = h.DB.CloseSession(cleanupCtx, s.ID, h.Now().UTC())
	}()

	clientVersion := ""
	if hello.Capabilities != nil {
		clientVersion = hello.Capabilities.ClientVersion
	}
	if err := h.DB.RecordClientVersion(ctx, s.DeviceID, s.TokenVersion, sha256Hex(s.TokenHex), clientVersion, h.Now().UTC()); err != nil {
		h.Log.Printf("gateway: client version persistence failed: %v", err)
		closeWith(&s.writeMu, conn, websocket.CloseInternalServerErr, "client metadata persistence failed")
		return
	}

	// epoch 拒旧基线（docs/02 §5.1：服务端不得下发更小 epoch）
	s.LastEpoch = hello.LastEpoch
	s.EncryptMax = 0
	if hello.Capabilities != nil {
		s.EncryptMax = hello.Capabilities.EncryptMax
		s.OrdinarySendAuthority = hello.Capabilities.OrdinarySendAuthority
	}
	if err := h.enforceEncryption(ctx, s.EncryptMax, 0, false); err != nil {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseFrameInvalid, Msg: errEncryptionPolicy.Error()})
		return
	}
	if h.reliable != nil && hello.Capabilities != nil && hello.Capabilities.ReliableIngest == wire.ReliableProtocol {
		// Identity comes only from the assembled resolver: synthetic fixtures
		// resolve a fixture map; production resolves the credential-fenced DB
		// authority (tokenHash = sha256 of the authenticated session token).
		// "No identity" is a legitimate legacy/un-negotiated device: the session
		// continues as an ordinary session and no ready frame is sent. A
		// resolver error is a DB fault: fail closed for reliable (logged once,
		// Reliable stays false — never fabricate readiness) without
		// interrupting the ordinary channel.
		incarnation, resolveErr := h.reliable.resolve(ctx, s.DeviceID, sha256Hex(s.TokenHex), s.TokenVersion)
		if resolveErr != nil {
			h.Log.Printf("gateway: 可靠面身份解析失败（会话按普通通道继续，不发 ready）deviceId=%s: %v", s.DeviceID, resolveErr)
		} else {
			s.ReliableIncarnation = incarnation
			s.Reliable = s.ReliableIncarnation != "" && s.EncryptMax == 2
		}
	}
	s.InSeq = 1
	s.OutSeq = hello.LastReceivedSeq // 下一帧 = +1（自持久确认点补发，spec §5.4.2）
	if err := h.DB.EnsureEpochAtLeast(ctx, s.DeviceID, hello.LastEpoch); err != nil {
		h.Log.Printf("gateway: EnsureEpochAtLeast: %v", err)
	}
	if err := h.DB.OpenSession(ctx, s.ID, hello.LastEpoch, hello.LastReceivedSeq, int64(s.EncryptMax), h.Now().UTC()); err != nil {
		h.Log.Printf("gateway: OpenSession: %v", err)
	}
	// 会话级打点（审计复核收口）：hello 校验全通过、会话已登记。
	h.logSessionEvent("hello", s.DeviceID, s.ID, s.TokenVersion)

	// hello_ack（形状冻结，spec §5.4.1；meta 为服务端签名帧）
	ack, ackMeta, err := s.buildSignedFrame(h, wire.SocketMessageList, nil, "")
	if err != nil {
		h.Log.Printf("gateway: hello_ack 构造失败: %v", err)
		return
	}
	if err := writeRaw(&s.writeMu, conn, mustJSON(ackEnvelope(ack, ackMeta, hello.LastReceivedSeq+1))); err != nil {
		return
	}
	// 会话级打点（审计复核收口）：hello_ack 已成功写出（会话就绪）。
	h.logSessionEvent("hello_ack", s.DeviceID, s.ID, s.TokenVersion)
	if s.Reliable {
		if err := h.sendReliableReady(s, hello.Meta.EventID); err != nil {
			return
		}
		s.mu.Lock()
		s.ReliableReady = true
		s.mu.Unlock()
	}

	unlockLifecycle := h.lockSessionLifecycle(s.DeviceID)
	h.mu.Lock()
	old := h.v2ByDev[s.DeviceID]
	h.v2[s.ID] = s
	h.v2ByDev[s.DeviceID] = s
	h.mu.Unlock()
	if old != nil && old != s {
		old.closeLocal()
	}
	announced = true
	h.notifySessionEvent(ctx, s.DeviceID, true)
	unlockLifecycle()

	// 会话就绪：冲刷积压指令 + 恢复触发对账（UNKNOWN 任务入口之二：重连触发）
	if _, err := s.flushQueued(ctx, h); err != nil {
		h.Log.Printf("gateway: flushQueued: %v", err)
	}
	if pending, err := h.DB.PendingUnknownRisk(ctx); err == nil && len(pending) > 0 && !s.Reliable {
		// 重连触发对账：请求端侧 904 journal 补报（服务端不凭超时定性，三原则①）
		if err := s.sendJournalRequest(h); err != nil {
			h.Log.Printf("gateway: journal request: %v", err)
		}
	}

	for {
		_ = conn.SetReadDeadline(h.Now().Add(sessionTimeout))
		mt, data, err := conn.ReadMessage()
		if err != nil {
			return // 45s 失联/网络错误：会话关闭（defer 清理）
		}
		if mt != websocket.TextMessage {
			h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseFrameInvalid, Msg: "仅接受文本帧"})
			return
		}
		if h.handleV2Frame(ctx, s, conn, data) {
			return
		}
	}
}

// handleV2Frame 校验并分发一帧设备消息；返回 true 表示会话应终止。
func (h *Hub) handleV2Frame(ctx context.Context, s *v2Session, conn *websocket.Conn, data []byte) bool {
	var peek map[string]json.RawMessage
	if err := json.Unmarshal(data, &peek); err != nil {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseFrameInvalid, Msg: "JSON 解析失败"})
		return true
	}
	if _, isTD := peek["td"]; isTD {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseFrameInvalid, Msg: "v2 会话不接受 v1 td 帧"})
		return true
	}
	if len(peek) == 1 {
		if _, isBare := peek["type"]; isBare {
			h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseFrameInvalid, Msg: "v2 会话不接受裸 type 帧"})
			return true
		}
	}
	env, err := wire.DecodeEnvelope(data)
	if err != nil {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseFrameInvalid, Msg: "信封解析失败"})
		return true
	}
	if err := env.ValidateV2(); err != nil {
		h.rejectV2(s, conn, asFrameErr(err))
		return true
	}
	meta, _ := env.V2Meta()
	now := h.Now().UTC()

	// §5.2.4 顺序：tokenVersion → ts → nonce → hmac → seq/eventId →（加密帧）解密
	if meta.TokenVersion != s.TokenVersion {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseTokenVersion, Msg: "tokenVersion 校验失败"})
		return true
	}
	if d := now.UnixMilli() - meta.Ts; d > 30_000 || d < -30_000 {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseClockSkew, Msg: "ts 超出 ±30s 容差"})
		return true
	}
	if s.nonceSeen(meta.Nonce, now, 5*time.Minute) {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseNonceReplay, Msg: "nonce 重放"})
		return true
	}
	digest, err := wire.PayloadDigest(env.EncryptType, env.List, env.EncryptedList)
	if err != nil {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseFrameInvalid, Msg: "payloadDigest 计算失败"})
		return true
	}
	if ok, _ := wire.VerifyHMAC(s.TokenHex, meta.HMAC, meta.CommandID, meta.EventID, meta.Seq, meta.Ts, meta.Nonce, digest); !ok {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseAuthFailure, Msg: "HMAC 验签失败"})
		return true
	}
	if err := h.enforceEncryption(ctx, s.EncryptMax, env.EncryptType, hasBusinessList(env.List)); err != nil {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseFrameInvalid, Msg: errEncryptionPolicy.Error()})
		return true
	}
	ctx, err = h.authenticatedSessionContext(ctx, s)
	if err != nil {
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseAuthFailure, Msg: "session pairing changed"})
		return true
	}
	if meta.Seq != s.InSeq+1 {
		// 真实签名的乱序/回退：4405 + 903 重同步（spec §5.4.2/§5.4.4）
		s.sendResync(h)
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseSeqOrEventID,
			Msg: fmt.Sprintf("seq 乱序/回退：期望 %d 收到 %d", s.InSeq+1, meta.Seq)})
		return true
	}
	// seq 校验通过即推进计数（幂等重发帧同样按帧序消费 seq，防止双端计数失步）
	s.InSeq = meta.Seq
	if s.Reliable {
		return h.handleReliableFrame(ctx, s, conn, env, meta)
	}

	// 加密帧：验签已过 → 解密（解密失败 = 帧整体拒绝，spec §5.3）
	listJSON := env.List
	if env.EncryptType == 2 {
		key, err := s.sessionKey()
		if err != nil {
			h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseFrameInvalid, Msg: "会话密钥派生失败"})
			return true
		}
		plain, err := wire.OpenList(key, wire.GCMNonce(meta.EventID), wire.GCMAAD(meta.Seq, meta.EventID, meta.Ts), env.EncryptedList)
		if err != nil {
			h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseFrameInvalid, Msg: "GCM 解密/认证失败"})
			return true
		}
		listJSON = plain
	}

	ctx = wire.WithAuthenticatedPayloadEncryption(ctx, env.EncryptType == 2 && s.EncryptMax == 2)

	if handled, close := h.handleCaptureScopeFrame(ctx, s, env, meta, listJSON); handled {
		return close
	}
	if h.handleLog514Frame(ctx, s, env, meta, listJSON, digest) {
		return false
	}
	if h.handleQuery503DurableFrame(ctx, s, env, meta, listJSON, digest, now) {
		return false
	}
	if h.handleCaptureReceiptProbe(ctx, s, env, meta, listJSON) {
		return false
	}
	if env.SocketType == wire.SocketMessageList && h.OrdinaryPassiveAdmission != nil {
		handled, _, conflict, receipt, admitErr := h.OrdinaryPassiveAdmission(ctx, s.DeviceID, meta.CommandID, meta.EventID, digest, listJSON)
		if handled {
			// C1 §2：持久接纳（含冲突处置）后先回 marker，再做既有的冲突/失败
			// 关闭判定——marker 发送失败只记日志，不影响已落库接纳，也不改变
			// 既有会话关闭语义。
			if receipt != nil {
				h.sendCaptureReceiptMarker(s, receipt, meta.CommandID)
			}
			if conflict {
				h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseSeqOrEventID, Msg: "passive event identity conflict"})
				return true
			}
			if admitErr != nil {
				h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseFrameInvalid, Msg: "passive event admission unavailable"})
				return true
			}
			return false
		}
	}
	dup, conflict, err := h.DB.RememberInboundEvent(ctx, s.DeviceID, meta.EventID, digest, "", now)
	if err != nil {
		h.Log.Printf("gateway: eventId 记录失败: %v", err)
		return true
	}
	if conflict {
		// 同 ID 异内容 → 冲突关闭 4405（§5.4.3）
		s.sendResync(h)
		h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseSeqOrEventID, Msg: "eventId 同 ID 异内容冲突"})
		return true
	}
	if dup {
		// 同 ID 同内容 → 幂等回执原确认，不重复副作用（§5.4.3；无原回执则静默）。
		// H1 服务端半边：存下的回执内容按当前会话重签重建回写（fresh nonce/ts/seq
		// + 同载荷）——冻结签名帧原样重放会被设备侧入向规则拒收（ts/nonce/seq 冻结
		// 门）；非 JSON 内容（历史数据）原样回写兜底。
		if receipt, ok, _ := h.DB.GetInboundReceipt(ctx, s.DeviceID, meta.EventID); ok && receipt != "" {
			var rc receiptContent
			if err := json.Unmarshal([]byte(receipt), &rc); err != nil || len(rc.List) == 0 {
				// Historical opaque receipts cannot be proved encrypted or safely rebuilt.
				required, policyErr := h.DB.EncryptionRequired(ctx)
				if policyErr != nil || required {
					h.rejectV2(s, conn, &wire.FrameError{Code: wire.CloseFrameInvalid, Msg: errEncryptionPolicy.Error()})
					return true
				}
				_ = writeRaw(&s.writeMu, conn, []byte(receipt))
			} else if err := h.writeReceipt(s, []byte(receipt)); err != nil {
				h.Log.Printf("gateway: 重复帧回执回写失败 eventId=%s: %v", meta.EventID, err)
			}
		}
		return false
	}

	h.dispatchV2Payload(ctx, s, env, meta, listJSON)
	return false
}

// samePairing compares durable registration identity, not mutable robot routing
// or renewable transport credentials.
func samePairing(a, b sqlite.PairingOwner) bool {
	return a.Realm == b.Realm && a.DeviceID == b.DeviceID && a.Incarnation == b.Incarnation
}

// currentSessionPairingOwner never upgrades a legacy session by looking up only
// the current device. The session's durable registration must still match both
// the current pairing and the snapshot captured before WebSocket authentication.
func (h *Hub) currentSessionPairingOwner(ctx context.Context, s *v2Session) (sqlite.PairingOwner, bool, error) {
	owner, trusted, err := h.DB.SessionPairingOwner(ctx, s.ID, s.DeviceID)
	if err != nil {
		return sqlite.PairingOwner{}, false, err
	}
	if trusted != (s.PairingOwner.Incarnation != "") || (trusted && !samePairing(owner, s.PairingOwner)) {
		return sqlite.PairingOwner{}, false, errors.New("session pairing changed")
	}
	return owner, trusted, nil
}

// Called only after the hello or frame HMAC succeeds. No client-supplied field
// can supply the owner attached here, including reliable pairingIncarnation.
func (h *Hub) authenticatedSessionContext(ctx context.Context, s *v2Session) (context.Context, error) {
	owner, trusted, err := h.currentSessionPairingOwner(ctx, s)
	if err != nil {
		return nil, err
	}
	if trusted {
		return sqlite.WithPairingOwner(ctx, owner), nil
	}
	if _, hasOwner := sqlite.PairingOwnerFromContext(ctx); hasOwner {
		return nil, errors.New("legacy session cannot claim pairing context")
	}
	return ctx, nil
}

// Recheck at the trusted dispatch boundary. D2 admission repeats the comparison
// inside its write transaction, closing the gap after this read.
func (h *Hub) validateSessionPairingContext(ctx context.Context, s *v2Session) error {
	owner, trusted, err := h.currentSessionPairingOwner(ctx, s)
	if err != nil {
		return err
	}
	source, hasOwner := sqlite.PairingOwnerFromContext(ctx)
	if trusted != hasOwner || (trusted && !samePairing(owner, source)) {
		return errors.New("authenticated session pairing context required")
	}
	return nil
}

// sessionKey 懒派生并缓存会话密钥。
func (s *v2Session) sessionKey() ([]byte, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.KSession != nil {
		return s.KSession, nil
	}
	k, err := wire.DeriveSessionKey(s.ServerX25519Private, s.DeviceX25519Public, s.ID)
	if err != nil {
		return nil, err
	}
	s.KSession = k
	return k, nil
}

// dispatchV2Payload 按帧语义分发到统一命令管线。
func (h *Hub) dispatchV2Payload(ctx context.Context, s *v2Session, env *wire.Envelope, meta *wire.FrameMeta, listJSON []byte) {
	if err := h.validateSessionPairingContext(ctx, s); err != nil {
		h.Log.Printf("gateway: rejected stale session dispatch: %v", err)
		return
	}
	switch env.SocketType {
	case wire.SocketHeartbeat:
		return // 心跳：读活动即存活证据（45s 失联由读 deadline 关闭）
	case wire.SocketRawConfirm, wire.SocketMessageList:
	default:
		return
	}
	items, err := (&wire.Envelope{List: listJSON}).ListItems()
	if err != nil {
		h.Log.Printf("gateway: list 解析失败: %v", err)
		return
	}
	// W-M6 事件旁路：socketType=2 上报帧先过 HandleEventFrameItems（102~105 事件
	// + 511/512/513/515 查询推送 → 回调 outbox）；其分发器自过滤——101 消息上报/
	// 结果/日志类不消费，落回下方既有管线（不双发）。
	if err := h.validateRecentQueryFrame(ctx, s.DeviceID, meta.CommandID, items); err != nil {
		h.Log.Printf("gateway: recent query frame rejected: %v", err)
		return
	}
	if env.SocketType == wire.SocketMessageList && h.EventBypass != nil {
		if n, err := h.EventBypass(ctx, s.DeviceID, meta.CommandID, json.RawMessage(listJSON)); err != nil {
			h.Log.Printf("gateway: 事件旁路失败 deviceId=%s: %v", s.DeviceID, err)
		} else if n > 0 {
			h.Log.Printf("gateway: 事件旁路已接纳 deviceId=%s count=%d（非交付确认）", s.DeviceID, n)
		}
	}
	now := h.Now().UTC()
	hasResult := false
	resultOwnerRejected := false
	for _, item := range items {
		switch t := wire.ListItemType(item); {
		case t == wire.TypeJournalReplay:
			var payload struct {
				Entries []scheduler.JournalEntry `json:"entries"`
			}
			if err := json.Unmarshal(item, &payload); err != nil {
				h.Log.Printf("gateway: 904 载荷解析失败: %v", err)
				continue
			}
			if err := h.Pipeline.ReconcileJournal(ctx, s.DeviceID, payload.Entries); err != nil {
				h.Log.Printf("gateway: journal 对账: %v", err)
			}
		case wire.IsExecResult(item) || h.isBoundAkjkkvomandResult(ctx, s.DeviceID, meta.CommandID, item):
			hasResult = true
			r, err := wire.DecodeExecResult(item)
			if err != nil {
				h.Log.Printf("gateway: 结果载荷解析失败: %v", err)
				continue
			}
			commandID := meta.CommandID
			if commandID == "" {
				var probe struct {
					MetaJSON string `json:"metaJson"`
				}
				_ = json.Unmarshal(item, &probe)
				commandID = dispatchIDFromMetaJSON(probe.MetaJSON)
			}
			if commandID == "" {
				h.Log.Printf("gateway: 结果帧缺 commandId（meta.commandId / metaJson.dispatchId）")
				continue
			}
			started := time.Now()
			if _, err := h.handleOrdinaryResultAfterDispatch(ctx, s.DeviceID, commandID, r); err != nil {
				h.Log.Printf("gateway: 结果处理 commandId=%s: %v", commandID, err)
				// 2026-11-23：结果摄入失败此前仅日志——实时 exec_result 被静默丢弃 9 小时
				// 无从定谳。审计留痕含耗时与错误（会话 ctx 多半已取消，用独立短窗 ctx），
				// /api/v1/admin/logs/audit 即可区分「慢（拖过读超时）」与「错（确定性拒绝）」。
				actx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
				_ = h.DB.InsertAudit(actx, nil, "result_ingest_rejected", commandID,
					fmt.Sprintf("err=%q durationMs=%d", err.Error(), time.Since(started).Milliseconds()), now)
				cancel()
				if errors.Is(err, scheduler.ErrResultSourceTarget) || errors.Is(err, sqlite.ErrQueryOwnerChanged) || errors.Is(err, sqlite.ErrQueryEventOwnerMissing) {
					resultOwnerRejected = true
				}
			} else if r.Type == wire.TypeDeviceRuntimeWindow {
				// M3-4 设备域回报①（WAVE5-T2a）：601 成功回执 metaJson
				// configAck{domain,version} → 推进 persisted（伪版本拒收）。
				// 仅在结果帧被管线接纳（err==nil）后推进——拒源回执不授信。
				h.consumeDeviceConfigAck(ctx, s, r, commandID, now)
			}
		case t == wire.TypeReceiveMessageList || t == wire.TypeRobotLog || t == wire.TypeRobotErrorLog:
			// 上报：审计 + 回调 outbox（仅元数据不 echo 内容，docs/02 §6.1）
			kind := "report"
			if t != wire.TypeReceiveMessageList {
				kind = "device_log"
			}
			// W2C（CAP-VERSION P4）：直投路径 301 环境快照消费——补齐
			// reliable.go 同型的环境快照汇聚（101/301/302 旁路观测在 reliable
			// inbox 由 reports 回调+审计消费；生产直投路径此前只审计不落库）。
			if t == wire.TypeRobotLog {
				h.consumeEnvSnapshot301(ctx, s, item, now)
			}
			tx, txErr := h.DB.Tx(ctx)
			if txErr == nil {
				_ = h.DB.InsertAudit(ctx, tx, kind, s.DeviceID, string(truncateForAudit(item, 512)), now)
				_ = h.DB.EnqueueOutbox(ctx, tx, kind, "", map[string]any{
					"kind": kind, "deviceId": s.DeviceID, "reportType": t, "at": now.UnixMilli(),
				}, now)
				_ = tx.Commit()
			}
		case t == wire.TypeHeartbeat:
			// 信封化心跳（socketType=0 之外的 type=11 载荷）：无操作
		default:
			if env.SocketType == wire.SocketMessageList && h.EventBypass != nil && (t == 214 || t == 501 || t == 503 || t == 504 || t == 505 || t == 506 || t == 507 || t == 511 || t == 512 || t == 513 || t == 515) {
				h.Log.Printf("gateway: 主执行分发不处理 type=%d；旁路独立处理（本行不证明接纳或投递）", t)
			} else {
				h.Log.Printf("gateway: 未消费载荷 type=%d", t)
			}
		}
	}
	// H1 服务端半边（性能审计）：结果帧处理后即回写 receipt 并记忆——重复帧
	// （设备重发/重连重放）凭 inbound_events.receipt 原确认，设备 journal 得以
	// 确认（重连全量重放根因之一：结果帧当初以空 receipt 记忆，重复帧从不回包）。
	// The legacy ACK echoes the entire list. Do not confirm a rejected source
	// even when another result in the same frame was accepted.
	if hasResult && !resultOwnerRejected {
		h.rememberReceipt(ctx, s, meta, listJSON)
	}
}

// consumeEnvSnapshot301 消费直投 301 环境快照的企微版本（W2C，CAP-VERSION
// P4）。item 顶层 workVersion（端侧 SessionRuntime.sendEnvSnapshot301 会话建立
// 自动上报的 extras 键，WeworkMessageBean 序列化扁平于 item 顶层；未携带该键
// 的 301 普通日志形态如 {"type":301,"log":"…"} 无消费）是企微版本在服务端的
// 唯一可得来源——hello 无承载字段（已登记缺口，不动协议、不造新字段）。
//
// 尽力落库 device_client_reports.wecom_version（与 hello 观察的 client_version
// 同表不同列，token/pairing fence 同口径——非当前凭据会话不落）：失败仅日志+
// 审计，不阻断连接/不撕裂会话（301 是会话中旁路观测，非配对面，与 hello 版本
// 落库失败关闭语义不同）；不重放不补投——当帧尽力一次，无重试队列。幂等：同
// eventId 重复帧由 inbound_events 挡在 dispatch 之前；同值重发（重连后新帧）
// 经 UPSERT 单行收敛，不产生第二行。
func (h *Hub) consumeEnvSnapshot301(ctx context.Context, s *v2Session, item json.RawMessage, now time.Time) {
	var snap struct {
		WorkVersion string `json:"workVersion"`
	}
	if err := json.Unmarshal(item, &snap); err != nil {
		h.Log.Printf("gateway: 301 环境快照载荷解析失败: %v", err)
		return
	}
	if snap.WorkVersion == "" {
		return
	}
	if err := h.DB.RecordWecomVersion(ctx, s.DeviceID, s.TokenVersion, sha256Hex(s.TokenHex), snap.WorkVersion, now); err != nil {
		h.Log.Printf("gateway: 301 环境快照落库失败 deviceId=%s: %v", s.DeviceID, err)
		tx, txErr := h.DB.Tx(ctx)
		if txErr == nil {
			detail := "301 环境快照落库失败（尽力记录，不阻断会话）: " + err.Error()
			_ = h.DB.InsertAudit(ctx, tx, "device_log", s.DeviceID, string(truncateForAudit([]byte(detail), 512)), now)
			_ = tx.Commit()
		}
	}
	// M3-4 设备域回报②（WAVE5-T2a）：301 configVersions 块 → 推进 runtime。
	// 与企微版本汇聚同尺：尽力推进，失败仅日志+审计不阻断会话；未携块（旧端
	// 设备）= 无回报能力，域保持 unreportable 不动。
	h.consumeDeviceConfigVersions301(ctx, s, item, now)
}

// consumeDeviceConfigVersions301 消费 301 环境快照顶层 configVersions 块
// （端侧 SessionRuntime.sendEnvSnapshot301 会话建立自动上报的运行中生效版本，
// docs/17 §4.4「设备域回报②」）。试点域=runtime_window（全域键 device.<id>.
// runtime_window）；伪版本（> desired 或域未开通）拒收并审计（fail-closed，
// kind=config_ack_rejected），陈旧回报幂等跳过。
func (h *Hub) consumeDeviceConfigVersions301(ctx context.Context, s *v2Session, item json.RawMessage, now time.Time) {
	versions, err := wire.ConfigVersionsSnapshot(item)
	if err != nil {
		h.Log.Printf("gateway: 301 configVersions 块形状非法 deviceId=%s: %v", s.DeviceID, err)
		h.auditDeviceConfigRejected(ctx, s.DeviceID, "runtime", 0, "301 configVersions 形状非法: "+err.Error(), now)
		return
	}
	if versions == nil {
		return
	}
	version, ok := versions[wire.DeviceRuntimeWindowDomain]
	if !ok {
		return
	}
	adv, aerr := h.DB.AdvanceDeviceConfigRuntime(ctx, deviceRuntimeWindowDomain(s.DeviceID), version, now)
	if aerr != nil {
		h.Log.Printf("gateway: 301 configVersions 推进失败 deviceId=%s: %v", s.DeviceID, aerr)
		return
	}
	if adv.Pseudo {
		h.auditDeviceConfigRejected(ctx, s.DeviceID, "runtime", version, "伪版本（>desired 或域未开通）", now)
		return
	}
	if adv.Advanced {
		h.Log.Printf("gateway: 301 configVersions 推进 runtime deviceId=%s runtime_window→v%d", s.DeviceID, version)
	}
}

// consumeDeviceConfigAck 消费 601 成功回执 metaJson.configAck{domain,version}
// （docs/17 §4.4「设备域回报①」：设备已按该版本写入 AppSettings 落盘）→
// 推进 persisted；伪版本拒收并审计（fail-closed）。
func (h *Hub) consumeDeviceConfigAck(ctx context.Context, s *v2Session, r *wire.ExecResult, commandID string, now time.Time) {
	claim, present, err := wire.ConfigAckClaimFromResult(r)
	if err != nil {
		h.Log.Printf("gateway: 601 configAck 形状非法 deviceId=%s commandId=%s: %v", s.DeviceID, commandID, err)
		h.auditDeviceConfigRejected(ctx, s.DeviceID, "persisted", 0, "configAck 形状非法: "+err.Error(), now)
		return
	}
	if !present {
		// 成功回执未携 configAck：不推进（域保持既有态）；不做惩罚性审计
		//（旧端/异常端混合面，unreportable 语义由设置页如实呈现）。
		return
	}
	adv, aerr := h.DB.AdvanceDeviceConfigAck(ctx, deviceRuntimeWindowDomain(s.DeviceID), claim.Version, now)
	if aerr != nil {
		h.Log.Printf("gateway: configAck 推进失败 deviceId=%s commandId=%s: %v", s.DeviceID, commandID, aerr)
		return
	}
	if adv.Pseudo {
		h.auditDeviceConfigRejected(ctx, s.DeviceID, "persisted", claim.Version, "伪版本（>desired 或域未开通）", now)
		return
	}
	if adv.Advanced {
		h.Log.Printf("gateway: configAck 推进 persisted deviceId=%s runtime_window→v%d commandId=%s", s.DeviceID, claim.Version, commandID)
	}
}

// auditDeviceConfigRejected 伪版本/形状拒收留痕（config_ack_rejected；fail-closed
// 证据面——audit_log 不可毁，版本演进史依赖审计行，docs/17 §4.8.4）。
func (h *Hub) auditDeviceConfigRejected(ctx context.Context, deviceID, channel string, version int64, reason string, now time.Time) {
	tx, txErr := h.DB.Tx(ctx)
	if txErr != nil {
		return
	}
	detail := "channel=" + channel + " version=" + strconv.FormatInt(version, 10) + " reason=" + reason
	_ = h.DB.InsertAudit(ctx, tx, "config_ack_rejected", deviceID, string(truncateForAudit([]byte(detail), 512)), now)
	_ = tx.Commit()
}

// deviceRuntimeWindowDomain 拼设备域全域键（试点域 runtime_window）。
func deviceRuntimeWindowDomain(deviceID string) string {
	return "device." + deviceID + "." + wire.DeviceRuntimeWindowDomain
}

// receiptContent 为入向结果帧的回执内容（inbound_events.receipt 存储形态）。
// 存内容而非冻结帧文本：设备侧入向规则（ts ±30s / nonce 5min / seq 严格递增）
// 拒绝冻结签名帧的原样重放（端侧 AtLeastOnceQueue.refreshForResend 以「同 eventId
// + 新 nonce/ts/seq 重签」重建即为同一约束），服务端原确认同样按内容重签重建。
type receiptContent struct {
	SocketType int             `json:"socketType"`
	CommandID  string          `json:"commandId"`
	List       json.RawMessage `json:"list"`
}

// rememberReceipt 把结果帧的回执（socketType=3，result/ack，protocol/spec.md §5.4
// 帧表）内容存 inbound_events.receipt（先存后发——发送崩溃后重复帧仍可原确认），
// 随即向设备回写一帧重签名回执（fresh nonce/ts/seq + 同载荷，按能力自动加密）。
// 全程 best-effort：失败仅日志，不撕裂会话、不影响已完成的管线副作用。
func (h *Hub) rememberReceipt(ctx context.Context, s *v2Session, meta *wire.FrameMeta, listJSON []byte) {
	content, err := json.Marshal(receiptContent{
		SocketType: wire.SocketRawConfirm,
		CommandID:  meta.CommandID,
		List:       listJSON,
	})
	if err != nil {
		h.Log.Printf("gateway: receipt 内容序列化失败: %v", err)
		return
	}
	if err := h.DB.SetInboundReceipt(ctx, s.DeviceID, meta.EventID, string(content)); err != nil {
		h.Log.Printf("gateway: receipt 记忆失败 eventId=%s: %v", meta.EventID, err)
	}
	if err := h.writeReceipt(s, content); err != nil {
		h.Log.Printf("gateway: receipt 回写失败 eventId=%s: %v", meta.EventID, err)
	}
}

// writeReceipt 按回执内容构造并回写一帧重签名回执。
func (h *Hub) writeReceipt(s *v2Session, content []byte) error {
	var rc receiptContent
	if err := json.Unmarshal(content, &rc); err != nil || len(rc.List) == 0 {
		return fmt.Errorf("receipt 内容非法: %s", truncateForAudit(content, 120))
	}
	socketType := rc.SocketType
	if socketType == 0 {
		socketType = wire.SocketRawConfirm
	}
	_, err := s.sendSignedFrame(h, socketType, rc.List, rc.CommandID)
	return err
}

// v2FlushBatchSize 为单批冲刷上限（性能审计 H3；var 供测试注入小批大小验证
// 多批排空）。
var v2FlushBatchSize = 64

// flushQueued 把目标的 queued 指令构造为签名帧下发并落 E03（先发送后留痕），
// 冲刷至队空（性能审计 H3：原实现每秒泵至多一批 64 条，积压吞吐被泵周期封顶；
// 现单次调用循环排空）。
//
// 每批：取批 → 一事务批量分配 epoch（原每条一次 BumpEpoch 事务）→ 逐帧发送 →
// 一事务批量落 E03（原每条一次 MarkDispatched 事务）——每批 2 次事务替代每条
// 2 次。先发送后留痕语义不变（pipeline.go MarkDispatched 注释）：发送中断时已
// 发送前缀照常留痕、其余留队下轮补发（at-least-once）。
//
// 取批→发送→留痕整段仍持 Hub 级 flush 锁（与 hello 冲刷/调度泵并发时防止同一
// queued 指令被取走两次，T3.2）；批间释放——单批锁窗受帧写 deadline（writeRaw
// SetWriteDeadline）与批量事务封顶，大批量积压不独占全局锁。
func (s *v2Session) flushQueued(ctx context.Context, h *Hub) (int, error) {
	total := 0
	for {
		n, err := s.flushBatch(ctx, h)
		if err != nil {
			return total, err
		}
		if n == 0 {
			return total, nil
		}
		total += n
	}
}

// flushBatch 冲刷一批（≤v2FlushBatchSize 条）；返回本批已发送条数。
func (s *v2Session) flushBatch(ctx context.Context, h *Hub) (int, error) {
	owner, trusted, err := h.currentSessionPairingOwner(ctx, s)
	if err != nil {
		return 0, err
	}
	// Only authenticated sessions enter the active registry used by dispatch.
	if trusted {
		ctx = sqlite.WithPairingOwner(ctx, owner)
	}
	s.mu.Lock()
	closed := s.closed || (s.Reliable && !s.ReliableReady)
	s.mu.Unlock()
	if closed {
		return 0, nil
	}
	h.flushMu.Lock()
	defer h.flushMu.Unlock()
	releaseTarget, gateErr := h.dispatchGates.acquire(ctx, s.DeviceID)
	if gateErr != nil {
		return 0, gateErr
	}
	defer releaseTarget()
	var cmds []sqlite.Command
	if !s.Reliable && (s.OrdinarySendAuthority || h.DB.ImmutableRobotOwnershipEnabled()) {
		now := h.Pipeline.Now().UTC()
		cmds, err = h.DB.QueuedForOrdinarySession(ctx, s.DeviceID, v2FlushBatchSize, now.Add(-scheduler.QueuedTTLDefault),
			now, owner, s.OrdinarySendAuthority && s.EncryptMax == 2)
	} else {
		cmds, err = h.Pipeline.QueuedForTarget(ctx, s.DeviceID, v2FlushBatchSize)
	}
	if err != nil {
		return 0, err
	}
	if len(cmds) == 0 {
		return 0, nil
	}
	// 管理面暂停门（派发侧强制执行点，与 admin handleCommandSubmit 的
	// 409 DEVICE_PAUSED 提交门配套；v1/v2 共用 pauseSkipDispatch）。
	if paused, perr := h.pauseSkipDispatch(ctx, s.DeviceID, len(cmds)); perr != nil {
		return 0, perr
	} else if paused {
		return 0, nil
	}
	// 一事务批量分配本批 epoch（逐指令消费 base..base+len-1；H3）
	var base int64
	var errReserve error
	if !s.Reliable {
		base, errReserve = h.DB.AllocateEpochs(ctx, s.DeviceID, len(cmds))
	}
	err = errReserve
	if err != nil {
		return 0, err
	}
	sent := make([]scheduler.DispatchMark, 0, len(cmds))
	n := 0
	buildErr := error(nil)
	for i, cmd := range cmds {
		if s.Reliable && (cmd.CommandType == 508 || cmd.CommandType == 514) {
			buildErr = errors.New("extended queries require ordinary controlled session")
			break
		}
		if cmd.CreatedAt.Before(h.Pipeline.Now().UTC().Add(-scheduler.QueuedTTLDefault)) {
			continue
		}
		if h.queryRetention != nil {
			if err := h.queryRetention.ValidateDispatchOwner(ctx, cmd.CommandID, s.DeviceID); err != nil {
				buildErr = err
				break
			}
		}
		// 下发载荷注入 epoch（spec §5.7.2 v1.2.0 冻结：端侧 InboundCommandGate
		// 拒旧水位的线缆输入；载荷 additionalProperties:true 容纳该字段）
		epoch := base + int64(i)
		var list json.RawMessage
		if s.Reliable {
			reserved, err := h.reliable.inbox.PrepareCommand(ctx, cmd.CommandID, s.DeviceID, fmt.Sprintf("%q|%q|%d", h.reliable.scope, s.ReliableIncarnation, s.TokenVersion), s.TokenVersion)
			if err != nil {
				buildErr = err
				break
			}
			cmd = reserved
			epoch = cmd.Epoch
			var obj map[string]json.RawMessage
			if err := json.Unmarshal(withEpoch(cmd.Payload, epoch), &obj); err != nil || obj == nil {
				buildErr = errors.New("reliable command payload must be object")
				break
			}
			obj["ts"] = json.RawMessage(strconv.FormatInt(cmd.CreatedAt.UnixMilli(), 10))
			obj["originalCreatedAt"] = obj["ts"]
			raw, err := json.Marshal(obj)
			if err != nil {
				buildErr = err
				break
			}
			list = json.RawMessage(`[` + string(raw) + `]`)
			canonical, err := wire.ReliableCanonical(list)
			if err != nil {
				buildErr = err
				break
			}
			list = canonical
		} else {
			payload := withEpoch(cmd.Payload, epoch)
			// Business age belongs to the persisted command, not the fresh signed
			// transport frame or a caller-supplied timestamp. Android's enabled
			// expiry gate reads payload.ts before frame.meta.ts.
			var original map[string]json.RawMessage
			if e := json.Unmarshal(payload, &original); e != nil || original == nil {
				buildErr = errors.New("ordinary command payload must be object")
				break
			}
			delete(original, wire.OrdinarySendAuthorityField)
			original["ts"] = json.RawMessage(strconv.FormatInt(cmd.CreatedAt.UnixMilli(), 10))
			original["originalCreatedAt"] = original["ts"]
			payload, err = json.Marshal(original)
			if err != nil {
				buildErr = err
				break
			}
			if h.queryRetention != nil {
				durable, e := h.queryRetention.UsesQuery503Receipts(ctx, cmd.CommandID)
				if e != nil {
					buildErr = e
					break
				}
				if durable {
					var obj map[string]json.RawMessage
					if e = json.Unmarshal(payload, &obj); e != nil || obj == nil {
						buildErr = errors.New("invalid query503 command payload")
						break
					}
					obj["queryReceiptVersion"] = json.RawMessage(`1`)
					payload, e = json.Marshal(obj)
					if e != nil {
						buildErr = e
						break
					}
				}
			}
			if cmd.CommandType == 508 || cmd.CommandType == 514 {
				var obj map[string]json.RawMessage
				if e := json.Unmarshal(payload, &obj); e != nil || obj == nil {
					buildErr = errors.New("invalid extended query payload")
					break
				}
				obj["queryResultVersion"] = json.RawMessage(`1`)
				var e error
				payload, e = json.Marshal(obj)
				if e != nil {
					buildErr = e
					break
				}
			}
			list = json.RawMessage(`[` + string(payload) + `]`)
		}
		meta, err := s.sendSignedFrame(h, wire.SocketMessageList, list, cmd.CommandID)
		if errors.Is(err, errOrdinarySendAuthorityUnavailable) {
			continue // unprovisioned commands remain ineligible; no legacy redispatch
		}
		if err != nil {
			buildErr = err
			break
		}
		sent = append(sent, scheduler.DispatchMark{
			CommandID: cmd.CommandID, Epoch: epoch, Seq: meta.Seq, EventID: meta.EventID,
		})
		n++
	}
	// 一事务批量落 E03（仅已发送前缀；并发迁出竞态指令跳过不失败，H3）
	if _, err := h.Pipeline.MarkDispatchedBatch(ctx, sent); err != nil {
		return n, err
	}
	return n, buildErr
}

// withEpoch 把 dispatch 载荷单元（JSON 对象）注入 "epoch": <n>（已存在则覆盖为本次分配值）。
// 载荷非对象（畸形）时原样返回——后续 schema/门禁按缺 epoch 处理，fail-closed。
func withEpoch(payload string, epoch int64) []byte {
	var obj map[string]json.RawMessage
	if err := json.Unmarshal([]byte(payload), &obj); err != nil || obj == nil {
		return []byte(payload)
	}
	obj["epoch"] = json.RawMessage(strconv.FormatInt(epoch, 10))
	out, err := json.Marshal(obj)
	if err != nil {
		return []byte(payload)
	}
	return out
}

func (s *v2Session) closeLocal() {
	s.admissionMu.Lock()
	defer s.admissionMu.Unlock()
	s.sendMu.Lock()
	defer s.sendMu.Unlock()
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return
	}
	s.closed = true
	s.mu.Unlock()
	closeWith(&s.writeMu, s.conn, wire.CloseSeqOrEventID, "superseded by newer session")
}

// sendResync 下发 903 RESYNC_REQUEST（4405 关闭前）。
func (s *v2Session) sendResync(h *Hub) {
	_, _ = s.sendSignedFrame(h, wire.SocketMessageList, json.RawMessage(`[{"type":903}]`), "")
}

// sendJournalRequest 下发 904 journal 补报请求（重连触发对账）。
func (s *v2Session) sendJournalRequest(h *Hub) error {
	_, err := s.sendSignedFrame(h, wire.SocketMessageList, json.RawMessage(`[{"type":904,"request":"journal_replay"}]`), "")
	return err
}

func (h *Hub) rejectV2(s *v2Session, conn *websocket.Conn, fe *wire.FrameError) {
	h.Log.Printf("gateway: v2 拒帧 device=%s: %d %s", s.DeviceID, fe.Code, fe.Msg)
	closeWith(&s.writeMu, conn, fe.Code, fe.Msg)
}

func asFrameErr(err error) *wire.FrameError {
	var fe *wire.FrameError
	if errors.As(err, &fe) {
		return fe
	}
	return &wire.FrameError{Code: wire.CloseFrameInvalid, Msg: err.Error()}
}

func dispatchIDFromMetaJSON(metaJSON string) string {
	if metaJSON == "" {
		return ""
	}
	var probe struct {
		DispatchID string `json:"dispatchId"`
	}
	if err := json.Unmarshal([]byte(metaJSON), &probe); err != nil {
		return ""
	}
	return probe.DispatchID
}

func truncateForAudit(b []byte, n int) []byte {
	if len(b) <= n {
		return b
	}
	return append(append([]byte{}, b[:n:n]...), []byte("...")...)
}

// pauseSkipDispatch 管理面暂停门（v1/v2 派发侧强制执行点共用，2026-11-19 生产
// 收敛 WF1 补 v1 缺口——console.go 注记"v1 兼容面派发路径仍未检查"实证收口）：
// devices.status='paused' 的设备本轮跳过派发，指令留队、resume 后补发；设备行
// 缺失（无暂停语义可判）不拦派发。审计 pause_skip_dispatch 按设备 1h 时间窗
// 去重（RC 复核阻塞项②：派发泵 1s 周期 × 24h TTL 下不去重 ≈8.6 万行/天/设备）。
func (h *Hub) pauseSkipDispatch(ctx context.Context, deviceID string, queued int) (bool, error) {
	dev, found, err := h.DB.GetDevice(ctx, deviceID)
	if err != nil {
		return false, err
	}
	if !found || dev.Status != "paused" {
		return false, nil
	}
	// 注：audit_log 无 target 列（列集=id/kind/subject/detail/at）——原 v2 内联版
	// 误查 target=?（SQL 报错被 qerr==nil 条件吞掉→去重从未生效，每次冲刷都落
	// 审计）；提取共用时修正为 subject=?（2026-11-19 生产收敛 WF1 独审发现）。
	if last, qerr := h.DB.QueryDump(ctx,
		`SELECT MAX(at) FROM audit_log WHERE kind='pause_skip_dispatch' AND subject=?`, deviceID); qerr == nil && len(last) == 1 && last[0][0] != "" {
		if t, perr := strconv.ParseInt(last[0][0], 10, 64); perr == nil && h.Now().UTC().UnixMilli()-t < int64(time.Hour.Milliseconds()) {
			return true, nil
		}
	}
	if auditErr := h.DB.InsertAudit(ctx, nil, "pause_skip_dispatch", deviceID,
		fmt.Sprintf("设备已暂停，本轮跳过 %d 条 queued 指令派发（同设备 1h 内不重复留痕）", queued), h.Now().UTC()); auditErr != nil {
		h.Log.Printf("gateway: pause_skip_dispatch 审计失败 deviceID=%s: %v", deviceID, auditErr)
	}
	return true, nil
}

func writeJSONStatus(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func writeJSONError(w http.ResponseWriter, code int, errCode, msg string) {
	writeJSONStatus(w, code, map[string]string{"error": errCode, "message": msg})
}

// ackEnvelope 把签名帧包装为 hello_ack 形状（type/serverTime/resumeFromSeq + meta）。
func ackEnvelope(_ *wire.Envelope, meta *wire.FrameMeta, resumeFrom int64) wire.HelloAck {
	return wire.HelloAck{
		Type:                  "hello_ack",
		ServerTime:            meta.Ts,
		ResumeFromSeq:         resumeFrom,
		HeartbeatIntervalSecs: 15,
		SessionTimeoutSecs:    45,
		Meta:                  *meta,
	}
}

// Serialize only the same target with send-then-E03/pending publication.
// Different sessions for a target share the Hub gate. No socket writes or
// acquisition of flushMu may occur while this result helper holds the gate.
func (h *Hub) handleOrdinaryResultAfterDispatch(ctx context.Context, target, commandID string, r *wire.ExecResult) (string, error) {
	release, err := h.dispatchGates.acquire(ctx, target)
	if err != nil {
		return "", err
	}
	defer release()
	return h.Pipeline.HandleResultFromTarget(ctx, target, commandID, r)
}

// isBoundAkjkkvomandResult 报告一个「类型不在 IsExecResult 静态范围内」的载荷项是否仍是执行回执：
// 当且仅当帧 meta 绑定了 akjkkvomandId、载荷带非空 errorCode、且该 akjkkvomand 是本服务端下发给**这台设备**、
// 类型与载荷一致。
//
// 2026-11-26 产品版真机 E2E 实证：对未登记类型（手误的 999）设备如实回 COMMAND_UNSUPPORTED，
// 但帧内 type 超出 [201..515] 白名单被当「未消费载荷」丢弃 → 指令只能 E17/E06 → execution_unknown，
// L2 还会冻结该风险级的后续提交（与 2026-11-23 的 510~515 回执被丢同一类缺陷，这次是越界类型）。
// 不放宽静态白名单本身：无绑定 / 类型不符 / 目标不符的帧仍不消费。
func (h *Hub) isBoundAkjkkvomandResult(ctx context.Context, deviceID, akjkkvomandID string, item json.RawMessage) bool {
	if akjkkvomandID == "" {
		return false
	}
	var probe struct {
		Type      *int `json:"type"`
		ErrorCode *int `json:"errorCode"`
	}
	if err := json.Unmarshal(item, &probe); err != nil || probe.Type == nil || probe.ErrorCode == nil {
		return false
	}
	cmd, found, err := h.DB.GetCommand(ctx, akjkkvomandID)
	if err != nil || !found {
		return false
	}
	return cmd.Target == deviceID && cmd.CommandType == *probe.Type
}
