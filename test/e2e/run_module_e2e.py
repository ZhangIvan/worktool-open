#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""模块级 E2E 固化（WAVE3 R1；用户点名自测验收缺口①）。

六场景组（WAVE3-MASTER-PLAN.md R1 全卡）：
  A 分页 partial 展示链 —— seed exec_result 含 queryPagination（partial:true+
    stopReason+observedPages）的正例注记 / 508 多正文 missingIndexes 查看器 /
    原型键 stopReason（"constructor"/"__proto__"）行不渲染注记（W2-F1 锚）。
  B 队列对账 + 未知锁全生命周期 —— >500 排队（快照上限 500）→ 首清「部分完成
    （truncated）」→ 二清响应丢失（路由中止=请求未达）→ 未知锁跨刷新保持 →
    R2-1 负例（对账响应到达前令牌切换：迟到响应不写 DOM、不解锁）→ 对账读回
    （服务端 admin_queue_cleared 记录）→ 显式解锁 → 恢复重清全部确认。
  C 企微版本三态 —— SQL 种入 device_client_reports.wecom_version（上报态）/
    未上报态 / 同 device 重配对（身份列变更）复位 + XSS 转义样本（API 投影 +
    浏览器呈现两层断言）。
  D W2E 终态收敛服务端可见面 —— 合成 WS 设备（python 规范客户端，参考
    run_cross_e2e.py 的 harness）：真实 203 下发链 → 终态回执送达 → 连接断
    （尾部丢失）→ 重连同 eventId 补发终态 → 服务端 inbound 去重 → 只读 SQL
    断言 exec_result 单条 + 终态事件一次 + command_transition 审计不重复。
  E V2 新面 —— batch 生命周期（建/行编辑/逐行提交/取消 + 四类审计行）；
    claim 对账纪律（submission_unknown 行无编辑/提交入口；处置动作后 commands
    计数零新增）；config reconcile 三态（未配置基线/pending 收敛/unreportable
    影子行缺失重建）；token 签发→真实调用可用→吊销后 401 + 双审计行。
  F X11 组合模式运行时探针 —— 第二实例按组合模式启动
    （-enable-query-retention -enable-robot-registry -enable-combined-d2-registry）：
    启动审计行（audited degradation 清单）+ retained 506 提交放行与 WS 结果
    推送接纳 + 不兼容面运行时拒绝（普通 511 推送 registry-rejected；管理台
    提交 ownership 拒绝）+ 反向重启守卫（缺旗标拒绝启动）。

防复发四硬条款（F2）：
  ① 新断言对父基线可失败 —— --mode clause1-red：对 admin/index.html 的副本
    注入 W2-F1 修复前形态（hasOwnProperty 判定退化为 `in`），运行场景 A 断言
    必须变红（constructor 原型键行渲染出注记）而 A1 正例仍绿 —— 证明断言可判别，
    留档红绿对日志（本脚本输出 + 调用方重定向落盘）。
  ② 工件非空自检 —— 每场景组输出目录非空 + 证据 JSON 可解析，结束前统一复检。
  ③ 失败-修复轨迹独立命名 —— 调用方以 scratch/2026-11-13-production-delivery-v2/
    r1/runs-{n}-{desc}/ 提供互不覆盖的运行目录；本脚本拒绝复用已有数据库的目录。
  ④ 两跑稳定 —— run1/run2 用不同 scratch 子目录各跑一次全绿。

纪律（与既有四套 E2E 一致）：真实编译 server 二进制（BuildRevision 注入构建，
裸 go build 会 revision mismatch）+ Playwright/Chromium + 全新 SQLite + 全部
合成数据 + 仅 loopback（浏览器网络逃逸一律中止；回调默认禁用、零外发断言）；
自管子进程生命周期（只 terminate 本脚本启动的进程）；令牌不出现在任何输出或
工件。门禁令牌文件：MODULE_E2E_EXIT=0/1 写入 --gate-log（默认
scratch/2026-11-13-production-delivery-v2/r1-gate/module-e2e.log；clause1-red
模式不写门禁文件）。

退出码：0=全部断言通过；1=存在失败断言（或 clause1-red 模式下红证明未成立）；
2=环境错误（go/python 依赖/构建/启动失败）。

用法：
  python test/e2e/run_module_e2e.py --scratch-dir <runs-{n}-{desc} 目录>
  python test/e2e/run_module_e2e.py --mode clause1-red --scratch-dir <red 目录>
  （可选：--skip-build 复用 <scratch>/../build 缓存二进制；--keep 不适用——本
   脚本从不删除任何文件。）
"""

import argparse
import hashlib
import hmac as hmac_lib
import http.client
import json
import os
import re
import secrets
import socket
import sqlite3
import subprocess
import sys
import time
import uuid as uuid_lib
from datetime import datetime, timezone
from pathlib import Path

try:
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
    from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    from cryptography.hazmat.primitives.kdf.hkdf import HKDF
except ImportError as e:  # pragma: no cover
    print(f"[env] cryptography 库不可用: {e}", file=sys.stderr)
    sys.exit(2)

try:
    import websocket  # websocket-client：仅 RFC 6455 传输层
except ImportError as e:  # pragma: no cover
    print(f"[env] websocket-client 不可用: {e}", file=sys.stderr)
    sys.exit(2)

try:
    from playwright.sync_api import sync_playwright, expect
except ImportError as e:  # pragma: no cover
    print(f"[env] playwright 不可用: {e}", file=sys.stderr)
    sys.exit(2)

# ---- 冻结常量（protocol/spec.md / state-policy.json）----
EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
HKDF_INFO = b"worktool-open/v2/session"  # spec §5.3
HEARTBEAT_SECS = 15
GATE_LOG_DEFAULT = Path(
    "C:/Users/ivans/AI-Workspace/Zcode/scratch/2026-11-13-production-delivery-v2/r1-gate/module-e2e.log")

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")


class EnvError(Exception):
    """环境/引导错误（退出码 2）。"""


# =====================================================================
# 断言账本（每场景组一份分组账本；汇总决定退出码与门禁令牌）
# =====================================================================
class Checks:
    def __init__(self, group=""):
        self.group = group
        self.items = []  # (name, status, detail)

    def check(self, name, cond, detail=""):
        status = "PASS" if cond else "FAIL"
        self.items.append((name, status, detail))
        print(f"  [{status}] {name}" + (f" — {detail}" if detail and not cond else ""))
        return cond

    def failed(self):
        return [i for i in self.items if i[1] == "FAIL"]

    def to_json(self):
        return {"group": self.group,
                "summary": {"total": len(self.items),
                            "fail": len(self.failed())},
                "items": [{"name": n, "status": s, "detail": d} for n, s, d in self.items]}


def now_ms() -> int:
    return int(time.time() * 1000)


def sha256_hex(s: str) -> str:
    return hashlib.sha256(s.encode("utf-8")).hexdigest()


def new_uuid() -> str:
    return str(uuid_lib.uuid4())


def build_message_id(ts_ms=None) -> str:
    """spec §4.1：yyyy-MM-dd#HH:mm:ss#<UUID>（裸 UUID 会被 4400 拒帧）。"""
    ts_ms = now_ms() if ts_ms is None else ts_ms
    t = datetime.fromtimestamp(ts_ms / 1000, tz=timezone.utc)
    return t.strftime("%Y-%m-%d#%H:%M:%S") + "#" + new_uuid()


# =====================================================================
# RFC 8785（JCS）规范化 —— 独立实现（与 run_cross_e2e.py 同源同尺；载荷仅
# 安全整数/字符串/数组/对象）。用于 payloadDigest（spec §5.2.2）。
# =====================================================================
def _canon_string(s: str) -> str:
    out = ['"']
    for ch in s:
        if ch == '"':
            out.append('\\"')
        elif ch == "\\":
            out.append("\\\\")
        elif ch == "\b":
            out.append("\\b")
        elif ch == "\f":
            out.append("\\f")
        elif ch == "\n":
            out.append("\\n")
        elif ch == "\r":
            out.append("\\r")
        elif ch == "\t":
            out.append("\\t")
        elif ord(ch) < 0x20:
            out.append("\\u%04x" % ord(ch))
        else:
            out.append(ch)
    out.append('"')
    return "".join(out)


def _canon_value(v) -> str:
    if v is None:
        return "null"
    if v is True:
        return "true"
    if v is False:
        return "false"
    if isinstance(v, str):
        return _canon_string(v)
    if isinstance(v, int):
        if abs(v) >= 2 ** 53:
            raise ValueError("JCS: 整数超出 IEEE-754 安全整数域")
        return str(v)
    if isinstance(v, float):
        raise ValueError("JCS: 载荷不支持浮点")
    if isinstance(v, list):
        return "[" + ",".join(_canon_value(e) for e in v) + "]"
    if isinstance(v, dict):
        keys = sorted(v.keys(), key=lambda k: k.encode("utf-16-be"))
        return "{" + ",".join(f"{_canon_string(k)}:{_canon_value(v[k])}" for k in keys) + "}"
    raise TypeError(f"JCS: 不支持的类型 {type(v)}")


def canonical_json(v) -> str:
    return _canon_value(v)


def payload_digest(list_obj) -> str:
    if not list_obj:
        return EMPTY_SHA256
    return hashlib.sha256(canonical_json(list_obj).encode("utf-8")).hexdigest()


def frame_hmac(token_hex, command_id, event_id, seq, ts, nonce, digest) -> str:
    key = bytes.fromhex(token_hex)
    msg = f"{command_id}|{event_id}|{seq}|{ts}|{nonce}|{digest}".encode("utf-8")
    return hmac_lib.new(key, msg, hashlib.sha256).hexdigest()


def build_meta(token_hex, command_id, seq, digest, ts=None, nonce=None, event_id=None):
    ts = now_ms() if ts is None else ts
    nonce = secrets.token_hex(16) if nonce is None else nonce
    event_id = event_id or new_uuid()
    return {"ver": 2, "ts": ts, "nonce": nonce,
            "hmac": frame_hmac(token_hex, command_id, event_id, seq, ts, nonce, digest),
            "seq": seq, "eventId": event_id, "commandId": command_id, "tokenVersion": 1}


# =====================================================================
# HTTP 最小客户端 / 端口 / SQLite
# =====================================================================
def http_json(host, port, method, path, body=None, headers=None, timeout=30):
    conn = http.client.HTTPConnection(host, port, timeout=timeout)
    try:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
        hdrs = {"Accept": "application/json"}
        if data is not None:
            hdrs["Content-Type"] = "application/json"
        if headers:
            hdrs.update(headers)
        conn.request(method, path, body=data, headers=hdrs)
        resp = conn.getresponse()
        raw = resp.read()
        try:
            parsed = json.loads(raw.decode("utf-8")) if raw else None
        except (ValueError, UnicodeDecodeError):
            parsed = raw.decode("utf-8", "replace")
        return resp.status, parsed
    finally:
        conn.close()


def wait_healthz(host, port, timeout_s=30):
    deadline = time.time() + timeout_s
    last = ""
    while time.time() < deadline:
        try:
            st, body = http_json(host, port, "GET", "/healthz", timeout=3)
            if st == 200 and isinstance(body, dict) and body.get("status") == "ok":
                return True
            last = f"status={st} body={body}"
        except OSError as e:
            last = str(e)
        time.sleep(0.4)
    print(f"[env] /healthz 未就绪: {last}")
    return False


def free_port() -> int:
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


def db_rw(db_path):
    con = sqlite3.connect(str(db_path), timeout=20)
    con.execute("PRAGMA busy_timeout = 15000")
    return con


def db_ro(db_path):
    con = sqlite3.connect(f"file:{Path(db_path).as_posix()}?mode=ro", uri=True, timeout=20)
    con.execute("PRAGMA busy_timeout = 15000")
    return con


def db_one(db_path, sql, args=()):
    con = db_ro(db_path)
    try:
        return con.execute(sql, args).fetchone()
    finally:
        con.close()


def db_all(db_path, sql, args=()):
    con = db_ro(db_path)
    try:
        return con.execute(sql, args).fetchall()
    finally:
        con.close()


def db_exec(db_path, sql, args=()):
    con = db_rw(db_path)
    try:
        con.execute(sql, args)
        con.commit()
    finally:
        con.close()


# =====================================================================
# python 规范客户端（合成 WS 设备 harness；v2 安全会话，spec §5）
# =====================================================================
class DeviceClient:
    def __init__(self, host, port):
        self.host, self.port = host, port
        self.ed_priv = Ed25519PrivateKey.generate()
        self.x_priv = X25519PrivateKey.generate()
        self.device_id = "mod-e2e-dev-" + secrets.token_hex(4)
        self.token_hex = None
        self.ws = None
        self.in_seq = 0
        self.last_server_seq = 0
        self._exec_items = {}

    def ed_pub_hex(self):
        return self.ed_priv.public_key().public_bytes(
            serialization.Encoding.Raw, serialization.PublicFormat.Raw).hex()

    def x_pub_hex(self):
        return self.x_priv.public_key().public_bytes(
            serialization.Encoding.Raw, serialization.PublicFormat.Raw).hex()

    def session_key(self, server_x25519_pub_hex, session_id):
        shared = self.x_priv.exchange(X25519PublicKey.from_public_bytes(
            bytes.fromhex(server_x25519_pub_hex)))
        return HKDF(algorithm=hashes.SHA256(), length=32,
                    salt=session_id.encode("utf-8"), info=HKDF_INFO).derive(shared)

    def post_pair(self, code):
        return http_json(self.host, self.port, "POST", "/api/v2/pair", {
            "pairingCode": code, "deviceId": self.device_id, "deviceName": "module-e2e-synthetic",
            "ed25519PublicKey": self.ed_pub_hex(), "x25519EphemeralPublicKey": self.x_pub_hex()})

    def post_session(self):
        return http_json(self.host, self.port, "POST", "/api/v2/device-sessions",
                         {"deviceId": self.device_id})

    def dial(self, ws_path):
        self.ws = websocket.create_connection(f"ws://{self.host}:{self.port}{ws_path}", timeout=15)

    def close(self):
        try:
            if self.ws:
                self.ws.close()
        except Exception:
            pass
        self.ws = None

    def send_json(self, obj):
        self.ws.send(json.dumps(obj, ensure_ascii=False))

    def recv_json(self, timeout=10):
        self.ws.settimeout(timeout)
        data = self.ws.recv()
        if not isinstance(data, str):
            data = data.decode("utf-8", "replace")
        return json.loads(data)

    def drain(self, seconds=1.0):
        """读掉 seconds 内到达的帧（receipt 等）；超时静默返回 True。"""
        deadline = time.time() + seconds
        while time.time() < deadline:
            self.ws.settimeout(max(0.2, deadline - time.time()))
            try:
                self.ws.recv()
            except websocket.WebSocketTimeoutException:
                return True
            except Exception:
                return False
        return True

    def alive(self):
        try:
            self.ws.settimeout(0.5)
            self.ws.recv()
            return False  # 不该有帧
        except websocket.WebSocketTimeoutException:
            return True
        except Exception:
            return False

    def send_hello(self, last_epoch=0, last_received_seq=0, commands=(203,)):
        meta = build_meta(self.token_hex, "", 1, EMPTY_SHA256)
        self.send_json({"type": "hello", "deviceId": self.device_id, "tokenVersion": 1,
                        "lastEpoch": last_epoch, "lastReceivedSeq": last_received_seq,
                        "capabilities": {"clientVersion": "module-e2e/1.0",
                                         "encryptTypeMax": 2, "commands": list(commands)},
                        "meta": meta})
        self.in_seq = 1

    def recv_hello_ack(self, timeout=10):
        deadline = time.time() + timeout
        while time.time() < deadline:
            frame = self.recv_json(timeout=max(1, deadline - time.time()))
            if isinstance(frame, dict) and frame.get("type") == "hello_ack":
                return frame
        raise TimeoutError("hello_ack 未到达")

    def decrypt_list(self, frame, session_key):
        meta = frame["meta"]
        nonce = hashlib.sha256(meta["eventId"].encode()).digest()[:12]
        aad = f"ver=2|seq={meta['seq']}|eventId={meta['eventId']}|ts={meta['ts']}".encode()
        return json.loads(AESGCM(session_key).decrypt(
            nonce, bytes.fromhex(frame["encryptedList"]), aad).decode("utf-8"))

    def recv_command(self, session_key, command_id, timeout=15):
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                frame = self.recv_json(timeout=max(1, deadline - time.time()))
            except websocket.WebSocketTimeoutException:
                return None
            if not isinstance(frame, dict) or "meta" not in frame:
                continue
            if frame.get("meta", {}).get("commandId") != command_id:
                continue
            self.last_server_seq = max(self.last_server_seq, frame["meta"]["seq"])
            return frame
        return None

    def next_meta(self, command_id, digest, event_id=None):
        self.in_seq += 1
        return build_meta(self.token_hex, command_id, self.in_seq, digest, event_id=event_id)

    def exec_item(self, command_id, cmd_type, error_code, target_room):
        item = {"type": cmd_type, "errorCode": error_code,
                "errorReason": "" if error_code == 0 else "module-e2e-injected",
                "runTime": datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S"),
                "timeCost": 512,
                "successList": [target_room] if error_code == 0 else [],
                "failList": [] if error_code == 0 else [target_room],
                "metaJson": json.dumps({"dispatchId": command_id})}
        return item

    def send_exec_result(self, command_id, event_id, item, seq=None):
        """socketType=3 结果回执。同 eventId 重放必须逐字节同载荷（§5.4.3）。"""
        cached = self._exec_items.get(event_id)
        item = cached if cached is not None else item
        if cached is None:
            self._exec_items[event_id] = item
        digest = payload_digest([item])
        if seq is None:
            self.in_seq += 1
            seq = self.in_seq
        else:
            self.in_seq = seq
        meta = build_meta(self.token_hex, command_id, seq, digest, event_id=event_id)
        self.send_json({"socketType": 3, "messageId": build_message_id(), "meta": meta,
                        "apiSend": 1, "encryptType": 0, "list": [item]})
        return item

    def send_event_frame(self, command_id, items):
        """socketType=2 事件/查询推送帧（encryptType=0）。"""
        digest = payload_digest(items)
        meta = self.next_meta(command_id, digest)
        self.send_json({"socketType": 2, "messageId": build_message_id(), "meta": meta,
                        "apiSend": 1, "encryptType": 0, "list": items})


# =====================================================================
# 服务实例（自管生命周期；只 terminate 自己启动的进程）
# =====================================================================
class ServerInstance:
    def __init__(self, name, binary, db_path, admin_dir, extra_flags, scratch, expected_revision):
        self.name = name
        self.binary = str(binary)
        self.db_path = Path(db_path)
        if self.db_path.exists():
            raise EnvError(f"{name}: 拒绝复用已有数据库 {self.db_path}（防复发条款③：每跑用全新目录）")
        self.admin_dir = str(admin_dir)
        self.extra_flags = list(extra_flags)
        self.dir = Path(scratch)
        self.dir.mkdir(parents=True, exist_ok=True)
        self.expected_revision = expected_revision
        self.port = free_port()
        self.base = f"http://127.0.0.1:{self.port}"
        self.proc = None
        self.log_path = self.dir / f"{name}-server.log"
        self.token = ""
        self.env = {k: v for k, v in os.environ.items()
                    if not k.upper().startswith(("WT_", "WORKTOOL"))}
        self.hidden = getattr(subprocess, "CREATE_NO_WINDOW", 0)

    def _argv(self, more=()):
        return [self.binary, "-db", str(self.db_path), "-listen", f"127.0.0.1:{self.port}",
                "-admin-ui", self.admin_dir] + self.extra_flags + list(more)

    def issue_admin_token(self):
        r = subprocess.run(self._argv(["-issue-admin-token"]), cwd=str(self.dir), env=self.env,
                           capture_output=True, text=True, encoding="utf-8", creationflags=self.hidden)
        if r.returncode:
            raise EnvError(f"{self.name}: 管理令牌签发失败（凭据不外显）")
        self.token = next(line.split("=", 1)[1] for line in r.stdout.splitlines()
                          if line.startswith("ADMIN_TOKEN="))
        return self.token

    def auth(self):
        return {"Authorization": "Bearer " + self.token}

    def start(self):
        self.log = self.log_path.open("w", encoding="utf-8")
        self.proc = subprocess.Popen(self._argv(), cwd=str(self.dir), env=self.env,
                                     stdout=self.log, stderr=subprocess.STDOUT,
                                     creationflags=self.hidden)
        if not wait_healthz("127.0.0.1", self.port, 40):
            raise EnvError(f"{self.name}: 服务未就绪，日志 {self.log_path}")
        st, ver = http_json("127.0.0.1", self.port, "GET", "/api/v1/admin/server-version",
                            headers=self.auth(), timeout=5)
        if st != 200 or (ver or {}).get("revision") != self.expected_revision:
            raise EnvError(f"{self.name}: 运行中服务 revision 不符（{st}/{(ver or {}).get('revision')}）")
        return self

    def stop(self):
        if self.proc is not None and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=15)
            except subprocess.TimeoutExpired:
                self.proc.kill()
                self.proc.wait(timeout=10)
        if getattr(self, "log", None) and not self.log.closed:
            self.log.close()
        return self.proc is not None and self.proc.poll() is not None

    def log_text(self):
        return self.log_path.read_text(encoding="utf-8", errors="replace")


# =====================================================================
# 引导（真实 API 优先；SQL 种入仅限合同声明的控制台占位面）
# =====================================================================
def admin_pairing_code(srv):
    st, body = http_json("127.0.0.1", srv.port, "POST", "/api/v1/admin/pairing-codes",
                         {}, srv.auth())
    if st not in (200, 201):
        raise EnvError(f"配对码签发失败: {st} {body}")
    code = body.get("code") or body.get("pairingCode")
    if not code:
        raise EnvError(f"配对码响应形状未知: {body}")
    return code


def pair_device(srv):
    """真实 /api/v2/pair 配对（创建 pairing_owner 身份链）。"""
    code = admin_pairing_code(srv)
    dev = DeviceClient("127.0.0.1", srv.port)
    st, pr = dev.post_pair(code)
    if st != 201:
        raise EnvError(f"合成设备配对失败: {st} {pr}")
    dev.token_hex = pr["deviceToken"]
    return dev


def openapi_submit(srv, robot, token, body, idem=None, dry_run=False):
    headers = {"Authorization": f"Bearer {token}"}
    if idem:
        headers["Idempotency-Key"] = idem
    if dry_run:
        headers["X-WT-Dry-Run"] = "true"
    return http_json("127.0.0.1", srv.port, "POST",
                     f"/openapi/v1/robots/{robot}/commands", body, headers, timeout=60)


def seed_api_token(db_path, raw_token, robot_id):
    db_exec(db_path, "INSERT INTO api_tokens(token_hash, robot_id, tenant, status, created_ms) "
                     "VALUES (?,?,'default','active',?)", (sha256_hex(raw_token), robot_id, now_ms()))


def bind_robot(db_path, device_id, robot_id):
    db_exec(db_path, "UPDATE devices SET robot_id=? WHERE device_id=?", (robot_id, device_id))


# =====================================================================
# 浏览器公共装配（网络逃逸中止 + 请求台账 method/path + 截图）
# =====================================================================
def open_admin(page, srv):
    from urllib.parse import quote
    page.goto(srv.base + "/admin/#token=" + quote(srv.token, safe=""))
    page.wait_for_function("() => !location.hash.includes('token=')")


def guard_network(context, port):
    from urllib.parse import urlsplit
    context.route("**/*", lambda route: route.continue_()
                  if urlsplit(route.request.url).netloc == f"127.0.0.1:{port}"
                  else route.abort())


def snap(page, path):
    page.screenshot(path=str(path))
    return path


def write_evidence(evidence_dir, name, payload):
    evidence_dir.mkdir(parents=True, exist_ok=True)
    p = evidence_dir / name
    p.write_text(json.dumps(payload, indent=2, ensure_ascii=False), encoding="utf-8")
    return p


# =====================================================================
# 场景组 D：W2E 终态收敛服务端可见面（合成 WS 设备，只读 SQL 断言）
# =====================================================================
def scenario_d(srv, dev, robot, robot_token, evidence, ck):
    print("\n== D: W2E 终态收敛（终态→断→重连同 eventId 补发→inbound 去重）==")
    room = "mod-d-room"
    payload = {"type": 203, "roomType": 1, "targetRoom": room,
               "receivedContent": "module-e2e w2e", "at": [], "atList": []}
    st, resp = openapi_submit(srv, robot, robot_token, payload, idem=new_uuid())
    cmd = ((resp or {}).get("data") or {}).get("commandId", "")
    ck.check("d.submit_200", st == 200 and cmd != "", f"status={st} resp={resp}")

    # 会话 + hello + 真实下发帧（GCM 解密互操作）
    st, sr = dev.post_session()
    ck.check("d.session_201", st == 201, f"status={st} body={sr}")
    if st != 201:
        return
    skey = dev.session_key(sr["serverX25519PublicKey"], sr["sessionId"])
    dev.dial(sr["wsPath"])
    dev.send_hello(commands=(203,))
    ack = dev.recv_hello_ack()
    ck.check("d.hello_ack", isinstance(ack, dict) and ack.get("type") == "hello_ack")
    dev.last_server_seq = ack["meta"]["seq"]
    frame = dev.recv_command(skey, cmd, timeout=15)
    ok_frame = frame is not None and frame.get("encryptType") == 2
    ck.check("d.dispatch_received", ok_frame, "15s 内未收到加密下发帧")
    if frame:
        plain = dev.decrypt_list(frame, skey)
        ck.check("d.gcm_decrypt", isinstance(plain, list) and plain[0].get("type") == 203)

    # 终态回执送达（E05→E09→E10 succeeded + 墓碑）
    event_id = new_uuid()
    item = dev.exec_item(cmd, 203, 0, room)
    dev.send_exec_result(cmd, event_id, item)
    terminal = None
    for _ in range(30):
        st, q = http_json("127.0.0.1", srv.port, "GET",
                          f"/openapi/v1/robots/{robot}/commands/{cmd}",
                          headers={"Authorization": f"Bearer {robot_token}"})
        terminal = ((q or {}).get("data") or {})
        if terminal.get("terminal"):
            break
        time.sleep(0.4)
    ck.check("d.terminal_succeeded", terminal.get("finalState") == "succeeded",
             f"q={terminal}")

    def snapshot():
        return {
            "outbox": db_one(srv.db_path, "SELECT COUNT(*) FROM outbox WHERE command_id=? AND kind='exec_result'", (cmd,))[0],
            "e10": db_one(srv.db_path, "SELECT COUNT(*) FROM command_events WHERE command_id=? AND edge_id='E10'", (cmd,))[0],
            "transitions": db_one(srv.db_path, "SELECT COUNT(*) FROM audit_log WHERE kind='command_transition' AND subject=?", (cmd,))[0],
            "tomb": db_one(srv.db_path, "SELECT COUNT(*) FROM tombstones WHERE command_id=?", (cmd,))[0],
        }

    before = snapshot()
    ck.check("d.single_receipt_baseline",
             before["outbox"] == 1 and before["e10"] == 1 and before["tomb"] == 1,
             f"baseline={before}")

    # 连接断（尾部丢失）→ 重连 → 同 eventId 补发终态（W2E 端侧行为的服务端可见面）
    dev.drain(1.0)
    dev.close()
    st, sr2 = dev.post_session()
    ck.check("d.reconnect_session_201", st == 201, f"status={st}")
    if st != 201:
        return
    skey2 = dev.session_key(sr2["serverX25519PublicKey"], sr2["sessionId"])
    dev.dial(sr2["wsPath"])
    dev.send_hello(last_received_seq=dev.last_server_seq, commands=(203,))
    ack2 = dev.recv_hello_ack()
    ck.check("d.reconnect_hello_ack", ack2.get("resumeFromSeq") == dev.last_server_seq + 1,
             f"ack={ack2.get('resumeFromSeq')} last={dev.last_server_seq}")
    dev.send_exec_result(cmd, event_id, None)  # 缓存逐字节复用（同 digest）
    time.sleep(1.5)
    after = snapshot()
    ck.check("d.inbound_dedup_no_duplicate",
             after == before, f"{before} -> {after}")
    dev.drain(2.0)  # 消费补发回执（若服务端回送）后再验会话存活
    ck.check("d.replay_connection_alive", dev.alive(),
             "同 eventId 同内容补发不应触发 4405 冲突关闭（§5.4.3）")
    dev.close()

    write_evidence(evidence, "D-w2e.json",
                   {"commandId": cmd, "eventId": event_id, "before": before, "after": after})


# =====================================================================
# 场景组 A：分页 partial 展示链（seed exec_result / 508 查看器 / 原型键锚）
# =====================================================================
def seed_terminal_command(db_path, cmd_id, ctype, target):
    now = now_ms()
    con = db_rw(db_path)
    try:
        con.execute(
            "INSERT INTO commands(command_id,target,command_type,payload,state,created_at,"
            "terminal_at,terminal_state) VALUES (?,?,?,?,?,?,?,?)",
            (cmd_id, target, ctype, json.dumps({"type": ctype}), "succeeded", now, now, "succeeded"))
        con.commit()
    finally:
        con.close()


def seed_exec_result_outbox(db_path, cmd_id, extra):
    payload = {"type": "exec_result", "commandId": cmd_id, "commandType": 507,
               "errorCode": 0, "errorReason": "", "timeCost": 700,
               "successList": ["mod-a-room"], "failList": []}
    payload.update(extra)
    con = db_rw(db_path)
    try:
        con.execute(
            "INSERT INTO outbox(command_id,kind,payload,attempts,next_attempt,status,last_error,"
            "created_at,updated_at) VALUES (?, 'exec_result', ?, 1, 0, 'delivered', '', ?, ?)",
            (cmd_id, json.dumps(payload, ensure_ascii=False), now_ms(), now_ms()))
        con.commit()
    finally:
        con.close()


def browser_scenario_a(srv, dev, robot, robot_token, evidence, ck):
    print("\n== A: 分页 partial 展示链（正例注记 / 508 missingIndexes / 原型键锚）==")
    target = dev.device_id

    # A1/A3 seed：exec_result 载荷按服务端投影形状（pipeline.go outboxEffect）
    a1 = "mod-a1-507-partial"
    a3a = "mod-a3-507-constructor"
    a3b = "mod-a3-507-proto"
    for cid in (a1, a3a, a3b):
        seed_terminal_command(srv.db_path, cid, 507, target)
    seed_exec_result_outbox(srv.db_path, a1, {"queryPagination": {
        "version": 1, "partial": True, "stopReason": "PAGE_BUDGET_EXHAUSTED", "observedPages": 7}})
    seed_exec_result_outbox(srv.db_path, a3a, {"queryPagination": {
        "version": 1, "partial": True, "stopReason": "constructor", "observedPages": 3}})
    seed_exec_result_outbox(srv.db_path, a3b, {"queryPagination": {
        "version": 1, "partial": True, "stopReason": "__proto__", "observedPages": 2}})

    # A2：真实 openapi 提交 508（enrollment/route 由服务端冻结）+ SQL 种 manifest/items 缺口
    db_exec(srv.db_path,
            "INSERT INTO openapi_callbacks(robot_id,type,callback_url,created_ms,updated_ms) "
            "VALUES (?, 11, 'http://127.0.0.1:9/module-e2e-discard', ?, ?) "
            "ON CONFLICT(robot_id,type) DO UPDATE SET callback_url=excluded.callback_url",
            (robot, now_ms(), now_ms()))
    st, resp = openapi_submit(srv, robot, robot_token, {"type": 508}, idem=new_uuid())
    a2 = ((resp or {}).get("data") or {}).get("commandId", "")
    ck.check("a2.submit508_queued", st == 200 and a2 != "", f"status={st} resp={resp}")
    enrolled = db_one(srv.db_path,
                      "SELECT COUNT(*) FROM query_retention_enrollment_v1 WHERE command_id=?", (a2,))[0]
    ck.check("a2.enrollment_frozen", enrolled == 1, f"enrollment rows={enrolled}")
    # expected=5，见索引 0,1,3,5 → 缺口 [2,4]（丢弃页诊断，P2 分页车道）
    now = now_ms()
    con = db_rw(srv.db_path)
    try:
        con.execute("INSERT INTO d2_extended_results_manifest_v1(command_id,expected_items) VALUES (?,5)", (a2,))
        for idx in (0, 1, 3, 5):
            body = {"type": 501, "queryResultVersion": 1, "resultItemIndex": idx,
                    "groupName": f"mod-a2-group-{idx}", "groupOwner": "owner",
                    "groupAnnouncement": "ann", "nameList": ["u1", "u2"], "groupNumber": 2}
            con.execute(
                "INSERT INTO d2_extended_results_items_v1(command_id,item_index,body,digest,outcome,"
                "first_admit,body_expires,data_state,delivery_state) VALUES (?,?,?,?,?,?,?,?,?)",
                (a2, idx, json.dumps(body, ensure_ascii=False), sha256_hex(f"{a2}:{idx}"),
                 "observed", now, now + 86400000, "confirmed", "delivered"))
        con.commit()
    finally:
        con.close()

    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        try:
            context = browser.new_context(viewport={"width": 1440, "height": 1000})
            guard_network(context, srv.port)
            page = context.new_page()
            open_admin(page, srv)

            # A1 正例：partial 注记四要素齐备
            page.goto(srv.base + "/admin/#/tasks-current?id=" + a1)
            expect(page.locator("#tc-body")).to_contain_text("结果与查询记录", timeout=15000)
            note = page.locator(".note", has_text="分页名单读取")
            expect(note.first).to_contain_text("partial（部分观察）")
            expect(note.first).to_contain_text("PAGE_BUDGET_EXHAUSTED")
            expect(note.first).to_contain_text("页数预算耗尽")
            expect(note.first).to_contain_text("观察页数 7")
            ck.check("a1.partial_note_rendered", True)
            snap(page, evidence / "A1-partial-note.png")

            # A3 负例：原型键行不渲染注记（W2-F1 锚；页面不因毒载荷异常）
            for cid in (a3a, a3b):
                page.goto(srv.base + "/admin/#/tasks-current?id=" + cid)
                expect(page.locator("#tc-body")).to_contain_text("结果与查询记录", timeout=15000)
                count = page.locator(".note", has_text="分页名单读取").count()
                ck.check(f"a3.no_note_for_{cid.split('-')[-1]}", count == 0,
                         f"毒 stopReason 行渲染出了 {count} 条分页注记")
            snap(page, evidence / "A3-prototype-key-rejected.png")

            # A2：508 查看器（丢页诊断 + 正文主动读取）
            page.goto(srv.base + "/admin/#/tasks-current?id=" + a2)
            expect(page.locator("#tc-query-items")).to_be_visible(timeout=15000)
            status = page.locator("#tc-qi-status")
            expect(status).to_contain_text("收到 4 项")
            expect(status).to_contain_text("执行回执声明 5 项")
            expect(status).to_contain_text("丢页诊断：缺口索引 2, 4")
            ck.check("a2.missing_indexes_displayed", True)
            rows = page.locator("#tc-qi-rows tbody tr")
            ck.check("a2.item_rows", rows.count() == 4, f"rows={rows.count()}")
            snap(page, evidence / "A2-508-missing-indexes.png")
            page.locator("#tc-qi-choice").select_option("0")
            page.locator("#tc-qi-read").click()
            expect(page.locator("#tc-qi-content")).to_contain_text("mod-a2-group-0", timeout=15000)
            ck.check("a2.item_body_read", True)
            snap(page, evidence / "A2-508-body-read.png")
            context.close()
        finally:
            browser.close()
    write_evidence(evidence, "A-pagination.json",
                   {"a1": a1, "a2": a2, "a3": [a3a, a3b], "missing": [2, 4], "expected": 5})


# =====================================================================
# 场景组 B：队列对账 + 未知锁全生命周期（含 R2-1 负例）
# =====================================================================
def enqueue_via_batches(srv, target, batches, rows_per_batch):
    """经 admin 批次 API 排队（每批 ≤100 行；全部 type 303 合成行）。"""
    for b in range(batches):
        rows = [{"childKey": f"b{b}-r{i}", "target": target, "type": 303, "params": {}}
                for i in range(rows_per_batch)]
        st, body = http_json("127.0.0.1", srv.port, "POST", "/api/v1/admin/batches",
                             {"note": f"mod-b-queue-{b}", "rows": rows}, srv.auth(), timeout=120)
        if st != 201:
            raise EnvError(f"建批失败 batch={b}: {st} {body}")
        bid = body["batchId"]
        st, body = http_json("127.0.0.1", srv.port, "POST",
                             f"/api/v1/admin/batches/{bid}/submit", None, srv.auth(), timeout=180)
        if st != 200:
            raise EnvError(f"批次提交失败 batch={b}: {st} {body}")
        accepted = (body or {}).get("accepted")
        if accepted != rows_per_batch:
            raise EnvError(f"批次受理不全 batch={b}: {body}")


def scenario_b(srv, evidence, ck):
    print("\n== B: 队列对账 + 未知锁全生命周期（部分成功/未知锁/R2-1 负例/对账/解锁/重清）==")
    target = "mod-b-target"
    enqueue_via_batches(srv, target, 6, 100)  # 600 > 快照上限 500
    queued = db_one(srv.db_path, "SELECT COUNT(*) FROM commands WHERE target=? AND state='queued'",
                    (target,))[0]
    ck.check("b.enqueued_600", queued == 600, f"queued={queued}")

    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        try:
            context = browser.new_context(viewport={"width": 1440, "height": 1000})
            guard_network(context, srv.port)
            page = context.new_page()
            open_admin(page, srv)
            page.goto(srv.base + "/admin/#/tasks-queue")
            page.locator("#q-target").fill(target)
            page.locator("#q-target").press("Tab")  # 触发 onchange → 按目标过滤加载
            expect(page.locator("#q-summary")).to_contain_text("待执行 600 条", timeout=20000)
            ck.check("b.queue_visible_600", True)
            snap(page, evidence / "B1-queue-600.png")

            # B1 首清：500 取消 + 快照截断 → 「清空部分完成」横幅（部分成功）
            def is_queue_delete(r):
                from urllib.parse import urlsplit
                return (r.request.method == "DELETE"
                        and urlsplit(r.request.url).path == "/api/v1/admin/queue")
            page.get_by_text("更多操作（清空指定目标的待执行指令）", exact=True).click()
            page.locator("#q-clear-target").fill(target)
            page.locator("#q-clear").click()
            with page.expect_response(is_queue_delete, timeout=60000) as pending:
                page.locator("#modal-ok").click()
            body = pending.value.json()
            ck.check("b.first_clear_truncated",
                     body.get("cleared") == 500 and body.get("truncated") is True
                     and body.get("attempted") == 500, f"body={ {k: body.get(k) for k in ('cleared', 'truncated', 'attempted')} }")
            # 部分完成横幅是瞬态（api() 成功即清）；持久证据 = q-locks 专属面板
            expect(page.locator("#q-locks")).to_contain_text("上次清空部分完成", timeout=15000)
            expect(page.locator("#q-locks")).to_contain_text("成功取消 500 条")
            expect(page.locator("#q-locks")).to_contain_text("快照上限 500 条")
            ck.check("b.partial_panel_persistent", True)
            snap(page, evidence / "B2-partial-clear.png")

            # B2 二清响应丢失（请求中止=未达服务端）→ 未知锁
            def abort_delete(route):
                if route.request.method == "DELETE":
                    route.abort()
                else:
                    route.continue_()
            context.route("**/api/v1/admin/queue?*", abort_delete)
            page.locator("#q-clear").click()
            page.locator("#modal-ok").click()
            expect(page.locator("#q-locks")).to_contain_text("清空请求结果未知", timeout=15000)
            expect(page.locator("#banner")).to_contain_text("清理结果待确认；未知锁已保持（跨刷新）")
            ck.check("b.unknown_lock_shown", True)
            snap(page, evidence / "B3-unknown-lock.png")
            context.unroute("**/api/v1/admin/queue?*")  # 后续重清必须走真实服务端
            page.reload()
            page.goto(srv.base + "/admin/#/tasks-queue")
            page.locator("#q-target").fill(target)
            page.locator("#q-target").press("Tab")
            expect(page.locator("#q-locks")).to_contain_text("清空请求结果未知", timeout=20000)
            ck.check("b.lock_survives_reload", True, "未知锁应经 sessionStorage 跨刷新保持")
            snap(page, evidence / "B4-lock-after-reload.png")

            # B3 R2-1 负例：对账响应到达前令牌切换 → 迟到响应不写 DOM、不解锁
            stash = {"route": None}

            def stash_clears(route):
                stash["route"] = route  # 挂起不响应；由主线程在令牌切换后补发
            context.route("**/api/v1/admin/queue/clears*", stash_clears)
            page.locator(f"[data-qrec='{target}']").click()
            for _ in range(20):
                page.wait_for_timeout(200)
                if stash["route"] is not None:
                    break
            ck.check("b.r2_1_route_stashed", stash["route"] is not None,
                     "对账读回请求未进入拦截（无法构造迟到响应）")
            # 令牌重存（同值也 ++AUTH_REVISION → route() 重渲染；R6 current() 同纪律）
            page.locator("#open-session").click()
            page.locator("#save-token").click()
            expect(page.locator("#q-locks")).to_contain_text("清空请求结果未知", timeout=15000)
            # 迟到响应送达（本应写入「取消 N 条」并解锁 data-qunlock）
            if stash["route"] is not None:
                stash["route"].fulfill(status=200, content_type="application/json",
                                       body=json.dumps({"target": target, "clears": [{
                                           "target": target, "atMs": now_ms(), "attempted": 1,
                                           "clearedCount": 1, "skippedCount": 0, "failedCount": 0,
                                           "truncated": False, "cancelledIds": ["LATE-RESPONSE-MARKER"]}]}))
            page.wait_for_timeout(1200)
            leaked_rows = page.locator("[data-qrecout]").filter(has_text="取消")
            unlocked = [b for b in page.locator("[data-qunlock]").all()
                        if not b.is_disabled()]
            ck.check("b.r2_1_late_response_not_written",
                     leaked_rows.count() == 0 and not unlocked,
                     f"迟到对账写入了 {leaked_rows.count()} 处行/解锁了 {len(unlocked)} 个按钮")
            snap(page, evidence / "B5-r2-1-late-response-guarded.png")
            context.unroute("**/api/v1/admin/queue/clears*")

            # B4 对账读回（真实服务端记录：首清 500 + 截断）→ 解锁可用 → 显式解锁
            page.locator(f"[data-qrec='{target}']").click()
            out = page.locator(f"[data-qrecout='{target}']")
            expect(out).to_contain_text("取消 500 条", timeout=15000)
            expect(out).to_contain_text("快照截断")
            ck.check("b.reconciliation_rows_real", True)
            unlock = page.locator(f"[data-qunlock='{target}']")
            ck.check("b.unlock_enabled_after_reconcile", not unlock.is_disabled())
            snap(page, evidence / "B6-reconciled.png")
            unlock.click()
            expect(page.locator("#modal-box")).to_contain_text("解除该目标的清空未知锁")
            page.locator("#modal-ok").click()
            page.wait_for_timeout(600)
            ck.check("b.lock_released",
                     page.locator("#q-locks").filter(has_text="清空请求结果未知").count() == 0,
                     "解锁后未知锁面板应移除该目标")
            snap(page, evidence / "B7-unlocked.png")

            # B5 恢复重清：剩余 100 条全部确认取消（reload 后折叠区重新展开/重填目标）
            page.evaluate("() => { document.getElementById('q-clear').closest('details').open = true; }")
            page.locator("#q-clear-target").fill(target)
            page.locator("#q-clear").click()
            with page.expect_response(is_queue_delete, timeout=60000) as pending2:
                page.locator("#modal-ok").click()
            body2 = pending2.value.json()
            ck.check("b.reclear_confirmed",
                     body2.get("cleared") == 100 and body2.get("truncated") is False,
                     f"body={ {k: body2.get(k) for k in ('cleared', 'truncated')} }")
            expect(page.locator("#okmsg")).to_contain_text("服务端已确认取消 100 条", timeout=15000)
            snap(page, evidence / "B8-reclear-confirmed.png")
            context.close()
        finally:
            browser.close()

    remaining = db_one(srv.db_path, "SELECT COUNT(*) FROM commands WHERE target=? AND state='queued'",
                       (target,))[0]
    clears = db_one(srv.db_path,
                    "SELECT COUNT(*) FROM audit_log WHERE kind='admin_queue_cleared' AND subject=?",
                    (target,))[0]
    ck.check("b.server_visible_face", remaining == 0 and clears == 2,
             f"queued={remaining} admin_queue_cleared={clears}（中止请求未达服务端，只应有 2 条服务端记录）")
    write_evidence(evidence, "B-queue-reconcile.json",
                   {"target": target, "firstClear": {"cleared": 500, "truncated": True},
                    "reClear": {"cleared": 100}, "auditClears": clears})


# =====================================================================
# 场景组 C：企微版本三态 + XSS 转义（SQL 种入 + API 投影 + 浏览器呈现）
# =====================================================================
def wecom_of(srv, device_id):
    st, body = http_json("127.0.0.1", srv.port, "GET", "/api/v1/admin/devices",
                         headers=srv.auth())
    if st != 200:
        return None
    for d in (body or {}).get("devices", []):
        if d.get("deviceId") == device_id:
            return d
    return None


def scenario_c(srv, dev, evidence, ck):
    print("\n== C: 企微版本三态（未上报/上报/重配对复位）+ XSS 转义 ==")
    target = dev.device_id

    def seed_report(wecom, reported_at=None):
        row = db_one(srv.db_path,
                     "SELECT token_version, paired_at, ed25519_public_key FROM devices WHERE device_id=?",
                     (target,))
        db_exec(srv.db_path,
                "INSERT INTO device_client_reports(device_id,token_version,paired_at,identity_key,"
                "client_version,reported_at,wecom_version,wecom_reported_at) VALUES (?,?,?,?,?,?,?,?) "
                "ON CONFLICT(device_id) DO UPDATE SET token_version=excluded.token_version,"
                "paired_at=excluded.paired_at,identity_key=excluded.identity_key,"
                "client_version=excluded.client_version,reported_at=excluded.reported_at,"
                "wecom_version=excluded.wecom_version,wecom_reported_at=excluded.wecom_reported_at",
                (target, row[0], row[1], row[2], "module-e2e/1.0", now_ms(),
                 wecom, reported_at or now_ms()))

    # C1 未上报态
    d = wecom_of(srv, target)
    ck.check("c.api_not_reported", d is not None and d.get("wecomVersion") == ""
             and d.get("wecomVersionReportedAtMs", 0) == 0, f"d={d}")

    # C2 上报态（SQL 种入 = 301 环境快照落库等价面）
    seed_report("4.1.27", now_ms())
    d = wecom_of(srv, target)
    ck.check("c.api_reported", d is not None and d.get("wecomVersion") == "4.1.27"
             and d.get("wecomVersionReportedAtMs", 0) > 0, f"d={d}")

    # C3 同 device 重配对复位（身份列变更 → join 失配 → 未上报）
    orig_key = db_one(srv.db_path, "SELECT ed25519_public_key FROM devices WHERE device_id=?",
                      (target,))[0]
    db_exec(srv.db_path, "UPDATE devices SET ed25519_public_key=? WHERE device_id=?",
            ("mod-c-repaired-key", target))
    d = wecom_of(srv, target)
    ck.check("c.api_repair_reset", d is not None and d.get("wecomVersion") == "",
             f"重配对后旧快照仍被投影: {d}")
    db_exec(srv.db_path, "UPDATE devices SET ed25519_public_key=? WHERE device_id=?",
            (orig_key, target))  # 复位回原身份（后续场景依赖该设备身份链）

    # C4 XSS 转义样本（API 原值返回；浏览器按文本呈现，不执行）
    xss = '<img src=x onerror="window.__wecomXss=1"><script>window.__wecomXss=1</script>'
    seed_report(xss)
    d = wecom_of(srv, target)
    ck.check("c.api_xss_raw_roundtrip", d is not None and d.get("wecomVersion") == xss,
             "API 投影应原值返回（转义是呈现层职责）")

    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        try:
            context = browser.new_context(viewport={"width": 1440, "height": 1000})
            guard_network(context, srv.port)
            page = context.new_page()
            open_admin(page, srv)
            page.goto(srv.base + "/admin/#/devices-detail?id=" + target)
            kv = page.locator(".kvrow", has_text="企微版本").first
            expect(kv).to_contain_text(xss, timeout=15000)
            executed = page.evaluate("() => window.__wecomXss")
            injected = page.locator("#view img[src='x']").count()
            ck.check("c.ui_xss_escaped_text_only",
                     executed is None and injected == 0,
                     f"executed={executed} injected={injected}")
            snap(page, evidence / "C-wecom-xss-escaped.png")
            context.close()
        finally:
            browser.close()
    write_evidence(evidence, "C-wecom-three-states.json",
                   {"device": target, "states": ["未上报", "上报 4.1.27", "重配对复位", "XSS 转义"]})


# =====================================================================
# 场景组 E：V2 新面（batch 生命周期 / claim 纪律 / config 三态 / token 签发吊销）
# =====================================================================
def scenario_e(srv, evidence, ck):
    print("\n== E: batch 生命周期 + claim 对账纪律 + config reconcile 三态 + token 签发吊销 ==")
    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        try:
            context = browser.new_context(viewport={"width": 1480, "height": 1100})
            guard_network(context, srv.port)
            page = context.new_page()
            open_admin(page, srv)

            # E1 batch 生命周期：建 → 行编辑 → 逐行提交 → 全量提交 → 取消 → closed
            page.goto(srv.base + "/admin/#/tasks-batches")
            page.locator("#bt-note").fill("mod-e-lifecycle")
            first = page.locator("#bt-draft-body tr").first
            first.locator("[data-btck]").fill("e-r1")
            first.locator("[data-bttg]").fill("mod-e-target-a")
            first.locator("[data-bttype]").select_option("303")
            first.locator("[data-btpa]").fill('{"text":"e2e"}')
            page.locator("#bt-draft-add").click()
            second = page.locator("#bt-draft-body tr").nth(1)
            second.locator("[data-btck]").fill("e-r2")
            second.locator("[data-bttg]").fill("mod-e-target-b")
            second.locator("[data-bttype]").select_option("303")
            page.locator("#bt-create-go").click()
            page.wait_for_function("() => location.hash.includes('#/tasks-batches?id=')", timeout=15000)
            life_id = page.evaluate("() => location.hash.split('id=')[1]")
            expect(page.locator("#bt-det-body")).to_contain_text("未提交（草稿）", timeout=15000)
            page.locator("[data-btedit='e-r1']").click()
            page.locator("#bt-ed-target").fill("mod-e-target-c")
            page.locator("#bt-ed-save").click()
            expect(page.locator("#bt-det-body")).to_contain_text("mod-e-target-c", timeout=15000)
            page.locator("[data-btsel='e-r1']").check()
            page.locator("#bt-det-submit-sel").click()
            expect(page.locator("#bt-results-body")).to_contain_text("受理 1", timeout=20000)
            page.locator("#bt-det-submit-all").click()
            expect(page.locator("#bt-results-body")).to_contain_text("受理 1", timeout=20000)
            page.locator("#bt-det-cancel").click()
            expect(page.locator("#modal-box")).to_contain_text("仅排队行可取消")
            page.locator("#modal-ok").click()
            expect(page.locator("#bt-results-body")).to_contain_text("已取消 2 行", timeout=20000)
            page.locator("#bt-det-refresh").click()
            expect(page.locator("#bt-det-status")).to_contain_text("已关闭（全部行终态）", timeout=15000)
            snap(page, evidence / "E1-batch-lifecycle.png")
            audits = dict(db_all(srv.db_path,
                                 "SELECT kind, COUNT(*) FROM audit_log WHERE kind LIKE 'admin_batch_%' "
                                 "GROUP BY kind"))
            ck.check("e1.batch_audit_rows",
                     audits.get("admin_batch_created", 0) >= 1
                     and audits.get("admin_batch_row_edited", 0) >= 1
                     and audits.get("admin_batch_submitted", 0) >= 2
                     and audits.get("admin_batch_cancelled", 0) >= 1, f"audits={audits}")
            cmds = db_all(srv.db_path,
                          "SELECT state, terminal_state FROM commands WHERE batch_id=? ORDER BY child_key",
                          (life_id,))
            ck.check("e1.rows_terminal_cancelled",
                     len(cmds) == 2 and all(c[0] == "cancelled" and c[1] == "cancelled" for c in cmds),
                     f"cmds={cmds}")

            # E2 claim 对账纪律：submission_unknown 无编辑/提交入口；处置后 commands 零新增
            page.goto(srv.base + "/admin/#/tasks-batches")
            page.locator("#bt-note").fill("mod-e-claim")
            row = page.locator("#bt-draft-body tr").first
            row.locator("[data-btck]").fill("e-unk")
            row.locator("[data-bttg]").fill("mod-e-target-a")
            row.locator("[data-bttype]").select_option("303")
            page.locator("#bt-create-go").click()
            page.wait_for_function("() => location.hash.includes('#/tasks-batches?id=')", timeout=15000)
            claim_id = page.evaluate("() => location.hash.split('id=')[1]")
            # 提交门崩溃窗口（提交回执已登记 submission_unknown、无 commands 行）
            con = db_rw(srv.db_path)
            try:
                raw = con.execute("SELECT rows_json FROM batches WHERE batch_id=?",
                                  (claim_id,)).fetchone()[0]
                draft = json.loads(raw)
                draft[0]["receipt"] = {"state": "submission_unknown",
                                       "submittedMs": now_ms()}
                con.execute("UPDATE batches SET rows_json=? WHERE batch_id=?",
                            (json.dumps(draft), claim_id))
                con.commit()
            finally:
                con.close()
            page.locator("#bt-det-refresh").click()
            expect(page.locator("#bt-recon-badge")).to_contain_text("需人工对账 1 行", timeout=15000)
            ck.check("e2.no_edit_entry",
                     page.locator("[data-btedit='e-unk']").count() == 0,
                     "submission_unknown 行不得有编辑入口")
            ck.check("e2.no_submit_entry",
                     page.locator("[data-btsubmit1='e-unk']").count() == 0,
                     "submission_unknown 行不得有提交入口")
            snap(page, evidence / "E2-claim-unknown-readonly.png")
            before_count = db_one(srv.db_path, "SELECT COUNT(*) FROM commands")[0]
            page.locator("#bt-det-refresh").click()   # 处置动作 1：只读对账
            expect(page.locator("#bt-recon-badge")).to_contain_text("需人工对账 1 行", timeout=15000)
            page.locator("#bt-det-submit-all").click()  # 处置动作 2：显式提交（服务端应报未知不重发）
            expect(page.locator("#bt-results-body")).to_contain_text("未知 1", timeout=20000)
            after_count = db_one(srv.db_path, "SELECT COUNT(*) FROM commands")[0]
            ck.check("e2.disposition_zero_new_commands", after_count == before_count,
                     f"commands {before_count} -> {after_count}（处置动作不得新增指令）")
            batch_cmds = db_one(srv.db_path, "SELECT COUNT(*) FROM commands WHERE batch_id=?",
                                (claim_id,))[0]
            ck.check("e2.unknown_row_not_admitted", batch_cmds == 0, f"cmds={batch_cmds}")
            snap(page, evidence / "E3-claim-disposition.png")

            # E3 config reconcile 三态：基线 → pending → 收敛 → unreportable 重建
            page.goto(srv.base + "/admin/#/settings")
            expect(page.locator("#cfg-states")).to_contain_text("guard", timeout=15000)
            ck.check("e3.config_block_present", True)
            page.locator("#g-window").fill("90")
            page.locator("#g-max").fill("20")
            page.locator("#g-save").click()
            expect(page.locator("#sv-applied")).to_contain_text("已确认保存", timeout=15000)
            aligned = db_one(srv.db_path,
                             "SELECT desired_version, persisted_version, runtime_version "
                             "FROM config_state WHERE domain='guard'")
            ck.check("e3.applied_baseline", aligned == (1, 1, 1) or aligned == (2, 2, 2),
                     f"guard={aligned}")
            db_exec(srv.db_path, "UPDATE config_state SET desired_version=desired_version+1 "
                                 "WHERE domain='guard'")
            page.locator("#sv-reload").click()
            expect(page.locator("#cfg-states")).to_contain_text("pending", timeout=15000)
            snap(page, evidence / "E4-config-pending.png")
            page.locator("[data-cfgr='guard']").click()
            expect(page.locator("#modal-box")).to_contain_text("按当前 desired 版本重放")
            page.locator("#modal-ok").click()
            expect(page.locator("#okmsg")).to_contain_text("已收敛", timeout=15000)
            page.locator("#sv-reload").click()
            versions = db_one(srv.db_path,
                              "SELECT desired_version, persisted_version, runtime_version "
                              "FROM config_state WHERE domain='guard'")
            ck.check("e3.reconcile_aligned", versions[0] == versions[1] == versions[2],
                     f"guard={versions}")
            # 二次收敛 = 幂等重放（不推进新版本）
            page.locator("[data-cfgr='guard']").click()
            page.locator("#modal-ok").click()
            expect(page.locator("#okmsg")).to_contain_text("幂等重放", timeout=15000)
            ck.check("e3.reconcile_idempotent_replay", True)
            # unreportable：影子行缺失如实呈现，收敛重建
            db_exec(srv.db_path, "DELETE FROM config_state WHERE domain='encryption'")
            page.locator("#sv-reload").click()
            expect(page.locator("#cfg-states")).to_contain_text("unreportable", timeout=15000)
            ck.check("e3.unreportable_shown", True)
            snap(page, evidence / "E5-config-unreportable.png")
            page.locator("[data-cfgr='encryption']").click()
            page.locator("#modal-ok").click()
            expect(page.locator("#okmsg")).to_contain_text("已收敛", timeout=15000)
            rebuilt = db_one(srv.db_path, "SELECT COUNT(*) FROM config_state WHERE domain='encryption'")[0]
            ck.check("e3.reconcile_rebuilds_shadow", rebuilt == 1, f"rows={rebuilt}")

            # E4 token 签发 → 真实调用可用 → UI 吊销 → 401 + 双审计行
            page.goto(srv.base + "/admin/#/int-api")
            page.locator("#tk-robot").fill("mod-e-robot")
            page.locator("#tk-issue").click()
            expect(page.locator("#tk-issued")).to_contain_text("仅此一次显示", timeout=15000)
            issued_text = page.locator("#tk-issued").inner_text()
            m = re.search(r"\b[0-9a-f]{64}\b", issued_text)
            ck.check("e4.token_displayed_once", m is not None, "签发面板未见 64 hex 原始令牌")
            raw_token = m.group(0) if m else ""
            page.locator("#tk-refresh").click()
            expect(page.locator("#tk-body")).to_contain_text("mod-e-robot", timeout=15000)
            st, _ = http_json("127.0.0.1", srv.port, "GET",
                              "/openapi/v1/robots/mod-e-robot/info",
                              headers={"Authorization": f"Bearer {raw_token}"})
            ck.check("e4.token_usable_before_revoke", st == 200, f"status={st}")
            snap(page, evidence / "E6-token-issued.png")
            page.locator("[data-tkrev='mod-e-robot']").first.click()
            expect(page.locator("#modal-box")).to_contain_text("全部 active")
            page.locator("#modal-ok").click()
            expect(page.locator("#okmsg")).to_contain_text("已吊销 1 枚", timeout=15000)
            st, body = http_json("127.0.0.1", srv.port, "GET",
                                 "/openapi/v1/robots/mod-e-robot/info",
                                 headers={"Authorization": f"Bearer {raw_token}"})
            ck.check("e4.token_rejected_after_revoke", st == 401, f"status={st} body={body}")
            tok_audits = dict(db_all(srv.db_path,
                                     "SELECT kind, COUNT(*) FROM audit_log WHERE kind IN "
                                     "('admin_openapi_token_issued','admin_openapi_token_revoked') "
                                     "AND subject='mod-e-robot' GROUP BY kind"))
            ck.check("e4.token_audit_rows",
                     tok_audits.get("admin_openapi_token_issued", 0) >= 1
                     and tok_audits.get("admin_openapi_token_revoked", 0) >= 1,
                     f"audits={tok_audits}")
            snap(page, evidence / "E7-token-revoked.png")
            context.close()
        finally:
            browser.close()
    write_evidence(evidence, "E-v2-surfaces.json",
                   {"batch": {"lifecycle": "closed", "claim": "submission_unknown readonly"},
                    "config": ["applied", "pending→reconciled", "idempotent replay", "unreportable→rebuilt"],
                    "token": ["issued", "usable", "revoked→401", "audits"]})


# =====================================================================
# 场景组 F：X11 组合模式运行时探针（第二实例 + 合成 WS 设备）
# =====================================================================
X11_FLAGS = ["-enable-query-retention", "-enable-query-239", "-enable-query-508",
             "-enable-query-514", "-enable-robot-registry", "-enable-combined-d2-registry"]


def scenario_f(repo, binary, scratch, expected_revision, evidence, ck):
    print("\n== F: X11 组合模式运行时探针（retained 放行 / 普通 511 拒绝 / 审计行 / 重启守卫）==")
    fdir = scratch / "f-instance"
    fdir.mkdir(parents=True, exist_ok=True)
    srv = ServerInstance("f", binary, fdir / "f.db", repo / "admin", X11_FLAGS,
                         fdir, expected_revision)
    srv.issue_admin_token()
    srv.start()
    dev = None
    try:
        boot = srv.log_text()
        ck.check("f.boot_audit_line",
                 "boot: X11 combined mode active" in boot and "audited degradation" in boot,
                 "启动审计行（main.go 组合模式降级清单）缺失")
        ck.check("f.boot_degradation_lists_511",
                 "ordinary 511/512/513/515" in boot, "降级清单未枚举普通 511 家族")

        # 真实身份链（registry 装配）：登记 robot → 配对码 → 真实 pair → 显式绑定 → 签发令牌
        st, body = http_json("127.0.0.1", srv.port, "POST", "/api/v1/admin/robots",
                             {"robotId": "mod-f-robot"}, srv.auth())
        ck.check("f.robot_registered", st == 201, f"status={st} body={body}")
        dev = pair_device(srv)
        st, body = http_json("127.0.0.1", srv.port, "POST",
                             "/api/v1/admin/robots/mod-f-robot/binding",
                             {"deviceId": dev.device_id}, srv.auth())
        ck.check("f.robot_bound", st in (200, 201), f"status={st} body={body}")
        st, body = http_json("127.0.0.1", srv.port, "POST",
                             "/api/v1/admin/robots/mod-f-robot/openapi-tokens", None, srv.auth())
        ck.check("f.token_issued", st == 201 and isinstance((body or {}).get("token"), str),
                 f"status={st}")
        ftoken = (body or {}).get("token", "")
        # scope 定制在组合装配下被显式拒绝（降级面：token scope/expiresInMs 定制）
        st, body = http_json("127.0.0.1", srv.port, "POST",
                             "/api/v1/admin/robots/mod-f-robot/openapi-tokens",
                             {"scope": "readonly"}, srv.auth())
        ck.check("f.token_customization_rejected",
                 st == 400 and (body or {}).get("error") == "ISSUE_PARAMS_UNSUPPORTED",
                 f"status={st} body={body}")

        # 目录运行时可见性（239/508/514 retained 面在组合模式可用）
        st, cat = http_json("127.0.0.1", srv.port, "GET", "/api/v1/admin/catalog",
                            headers=srv.auth())
        avail = {c.get("type"): c.get("runtimeAvailable")
                 for c in ((cat or {}).get("commands") or [])}
        ck.check("f.catalog_retained_available",
                 st == 200 and avail.get(239) is True and avail.get(508) is True
                 and avail.get(514) is True, f"avail={avail}")

        # 会话 + retained 506 提交 → 真实下发 → WS 结果推送接纳（D2 owner 链不放宽）
        st, sr = dev.post_session()
        ck.check("f.session_201", st == 201, f"status={st}")
        skey = dev.session_key(sr["serverX25519PublicKey"], sr["sessionId"])
        dev.dial(sr["wsPath"])
        dev.send_hello(commands=(506,))
        dev.recv_hello_ack()
        st, resp = openapi_submit(srv, "mod-f-robot", ftoken, {"type": 506}, idem=new_uuid())
        cmd506 = ((resp or {}).get("data") or {}).get("commandId", "")
        ck.check("f.retained_506_submit_admitted",
                 st == 200 and cmd506 != "" and ((resp or {}).get("data") or {}).get("status") == "queued",
                 f"status={st} resp={resp}")
        frame = dev.recv_command(skey, cmd506, timeout=15)
        ck.check("f.retained_506_dispatched", frame is not None, "未收到 506 下发帧")
        dev.send_event_frame(cmd506, [{"type": 506, "corpList": ["mod-f-corp"]}])
        admitted = False
        for _ in range(25):
            time.sleep(0.4)
            if db_one(srv.db_path, "SELECT COUNT(*) FROM query_retention_v1 WHERE command_id=?",
                      (cmd506,))[0] == 1:
                admitted = True
                break
        ck.check("f.retained_506_push_admitted", admitted,
                 "retained 506 结果推送未被 D2 接纳链放行")

        # 不兼容面 1：普通 511 推送 → registry-rejected（运行时降级项）
        dev.send_event_frame("", [{"type": 511, "messageId": "mod-f-511",
                                   "date": "2026-11-13", "meetingInfoList": [{"m": 1}]}])
        time.sleep(1.2)
        q511 = db_one(srv.db_path, "SELECT COUNT(*) FROM outbox WHERE kind='query_result'")[0]
        ck.check("f.ordinary_511_push_rejected", q511 == 0,
                 f"普通 511 推送产生了 {q511} 条 query_result 回调行（应 registry-rejected）")
        log = srv.log_text()
        ck.check("f.retained_506_admission_logged",
                 "事件旁路已接纳" in log, "retained 506 接纳日志缺失")
        ck.check("f.ordinary_511_rejection_logged",
                 ("查询推送分发失败" in log and "provenance" in log.lower()),
                 "日志未见 511 拒绝留痕（查询推送分发失败 + provenance）")
        ck.check("f.connection_alive_after_rejection", dev.alive(),
                 "511 拒绝不应关闭设备会话（逐项降级不撕裂连接）")

        # 不兼容面 2：管理台指令提交（X11-P3 后语义）→ registry 模式下经 OpenAPI 通道转发受理
        # （W2 终段集成者同步：L2 a4f2773 已将该行为从 400 SUBMIT_REJECTED 审计改为 201
        #  openapi-forward——断言随冻结语义更新，非弱化；转发通道=registry 身份+短期凭据+即吊销）
        st, body = http_json("127.0.0.1", srv.port, "POST", "/api/v1/admin/commands",
                             {"target": dev.device_id, "type": 506, "params": {}}, srv.auth())
        ck.check("f.admin_submit_forwarded",
                 st == 201 and (body or {}).get("channel") == "openapi-forward"
                 and bool((body or {}).get("commandId")) and bool((body or {}).get("forwardRobotId")),
                 f"status={st} body={body}")
        dev.drain(0.8)
        dev.close()
        dev = None
        write_evidence(evidence, "F-x11-combined.json",
                       {"flags": X11_FLAGS, "cmd506": cmd506,
                        "probes": ["boot audit line", "catalog", "retained submit+push",
                                   "511 rejected", "admin submit rejected", "restart guard"]})
    finally:
        if dev is not None:
            dev.close()
        srv.stop()  # 重启守卫需独占打开库：先停 F 实例再探针

    # 反向重启守卫：缺组合旗标对已激活库必须拒绝启动（单向标记不可静默降旗标）
    r = subprocess.run([binary, "-db", str(srv.db_path), "-issue-admin-token"],
                       cwd=str(fdir), env=srv.env, capture_output=True, text=True,
                       encoding="utf-8", creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                       timeout=60)
    ck.check("f.restart_guard_refuses",
             r.returncode != 0 and "enable-robot-registry" in (r.stderr or ""),
             f"exit={r.returncode} stderr={ (r.stderr or '')[:160] }")


# =====================================================================
# 防复发条款①：红证明（对 W2-F1 修复前形态注入破坏，A3 断言必须变红）
# =====================================================================
def clause1_red(repo, binary, scratch, expected_revision, evidence, ck):
    print("\n== 条款① 红证明：注入 W2-F1 修复前形态（hasOwnProperty → in），A3 应红/A1 应绿 ==")
    broken = scratch / "broken-admin"
    broken.mkdir(parents=True, exist_ok=True)
    src = (repo / "admin" / "index.html").read_text(encoding="utf-8")
    needle = ("if (typeof qp.stopReason !== \"string\" || "
              "!Object.prototype.hasOwnProperty.call(QUERY_PAGINATION_REASONS, qp.stopReason)) return null;")
    if needle not in src:
        ck.check("clause1.needle_found", False, "admin/index.html 未找到 W2-F1 修复行（锚漂移，需人工核）")
        return
    poisoned = src.replace(
        needle,
        "if (typeof qp.stopReason !== \"string\" || !(qp.stopReason in QUERY_PAGINATION_REASONS)) return null;")
    (broken / "index.html").write_text(poisoned, encoding="utf-8")
    (broken / "README.md").write_text(
        "clause1 红证明用 W2-F1 修复前形态副本（hasOwnProperty 退化为 in）；仅本脚本临时使用。\n",
        encoding="utf-8")
    ck.check("clause1.break_injected", True)

    srv = ServerInstance("clause1", binary, scratch / "clause1.db", broken,
                         ["-enable-query-retention", "-enable-query-508"],
                         scratch, expected_revision)
    srv.issue_admin_token()
    srv.start()
    dev = None
    try:
        dev = pair_device(srv)
        robot_token = secrets.token_hex(32)
        seed_api_token(srv.db_path, robot_token, "clause1-robot")
        bind_robot(srv.db_path, dev.device_id, "clause1-robot")
        browser_ck = Checks("clause1-browser")
        browser_scenario_a(srv, dev, "clause1-robot", robot_token, evidence, browser_ck)
        a1_green = all(s == "PASS" for n, s, d in browser_ck.items if n.startswith("a1."))
        a2_green = all(s == "PASS" for n, s, d in browser_ck.items if n.startswith("a2."))
        a3_red = [n for n, s, d in browser_ck.items if n.startswith("a3.") and s == "FAIL"]
        ck.check("clause1.a1_positive_still_green", a1_green,
                 "正例注记在破坏形态下应仍渲染（破坏只影响原型键判定）")
        ck.check("clause1.a3_negative_now_red", len(a3_red) > 0,
                 f"A3 负例未变红——断言不可判别（恒真风险）：{browser_ck.items}")
        for n, s, d in browser_ck.items:
            ck.items.append((f"clause1.inner.{n}", s, d))
        write_evidence(evidence, "clause1-red-proof.json",
                       {"injection": "hasOwnProperty -> in（W2-F1 修复前形态）",
                        "a1_green": a1_green, "a2_green": a2_green,
                        "a3_red": a3_red})
    finally:
        if dev is not None:
            dev.close()
        srv.stop()


# =====================================================================
# 主装配：构建（BuildRevision 注入）→ 实例 → 场景组 → 汇总 → 工件自检 → 门禁令牌
# =====================================================================
def build_server(repo, out, revision, build_dir):
    out = Path(out)
    if out.exists():
        out.unlink()  # 同 scratch 复用构建目录时替换旧二进制（不删他处文件）
    build_dir.mkdir(parents=True, exist_ok=True)
    build_time = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    ldflags = (f"-X cn.worktool.open/server/internal/admin.BuildVersion=module-e2e "
               f"-X cn.worktool.open/server/internal/admin.BuildRevision={revision} "
               f"-X cn.worktool.open/server/internal/admin.BuildTime={build_time}")
    cmd = ["go", "build", "-C", str(repo / "server"), "-o", str(out),
           "-ldflags", ldflags, "./cmd/server"]
    print(f"[build] {' '.join(cmd[:2])} … -ldflags '…Revision={revision[:12]}…' ./cmd/server")
    r = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8",
                       timeout=600)
    if r.returncode != 0 or not out.exists():
        raise EnvError(f"go build 失败:\n{r.stdout}\n{r.stderr}")
    return {"path": str(out),
            "sha256": hashlib.sha256(out.read_bytes()).hexdigest(),
            "revision": revision, "buildTime": build_time}


def artifact_self_check(scratch, evidence_root, groups, ck):
    """防复发条款②：每场景组工件目录非空 + JSON 合法。"""
    for g in groups:
        d = evidence_root / g
        files = list(d.glob("*")) if d.exists() else []
        ck.check(f"artifacts.{g}.nonempty", bool(files), f"{d} 为空")
        jsons = [f for f in files if f.suffix == ".json"]
        ck.check(f"artifacts.{g}.json_valid",
                 bool(jsons) and all(_parses(f) for f in jsons),
                 f"json 文件: {[f.name for f in jsons]}")
        pngs = [f for f in files if f.suffix == ".png"]
        ck.check(f"artifacts.{g}.screenshots_nonempty", bool(pngs) or g in ("D", "F"),
                 f"png: {[f.name for f in pngs]}（D/F 为无浏览器面的 SQL/协议组）")


def _parses(p):
    try:
        json.loads(p.read_text(encoding="utf-8"))
        return True
    except Exception:
        return False


def append_gate(path, record):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a", encoding="utf-8") as f:
        f.write(json.dumps(record, ensure_ascii=False) + "\n")
        f.write(f"MODULE_E2E_EXIT={record['exit']}\n")


def main():
    parser = argparse.ArgumentParser(description="WAVE3 R1 模块级 E2E（六场景组 A-F）")
    parser.add_argument("--scratch-dir", type=Path, required=True,
                        help="本次运行目录（runs-{n}-{desc}；必须为空或不存在数据库）")
    parser.add_argument("--mode", choices=["full", "clause1-red"], default="full")
    parser.add_argument("--gate-log", type=Path, default=GATE_LOG_DEFAULT)
    parser.add_argument("--skip-build", action="store_true",
                        help="复用 scratch 父目录 build/ 下已注入构建的二进制")
    args = parser.parse_args()

    repo = Path(__file__).resolve().parents[2]
    scratch = args.scratch_dir.resolve()
    scratch.mkdir(parents=True, exist_ok=True)
    evidence = scratch / "evidence"
    evidence.mkdir(exist_ok=True)
    started = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    rev_out = subprocess.run(["git", "rev-parse", "HEAD"], cwd=str(repo),
                             capture_output=True, text=True, encoding="utf-8")
    dirty = subprocess.run(["git", "status", "--porcelain"], cwd=str(repo),
                           capture_output=True, text=True, encoding="utf-8")
    if rev_out.returncode:
        raise EnvError("git rev-parse 失败")
    revision = rev_out.stdout.strip()
    print(f"[run] mode={args.mode} scratch={scratch}")
    print(f"[run] repo={repo} revision={revision} "
          f"dirty={len((dirty.stdout or '').splitlines())} entries（含本新脚本）")

    build_root = scratch / "build"
    binary = build_root / ("wt-server.exe" if os.name == "nt" else "wt-server")
    if args.skip_build and binary.exists():
        print(f"[build] 复用 {binary}")
        build_info = {"path": str(binary), "revision": revision, "reused": True}
    else:
        build_info = build_server(repo, binary, revision, build_root)

    groups = ["A", "B", "C", "D", "E", "F"] if args.mode == "full" else ["A", "clause1"]
    ledger = {g: Checks(g) for g in groups}

    if args.mode == "clause1-red":
        # 防复发条款①：不写门禁令牌；红证明本身作为独立工件留档。
        # 退出判定只看「证明检查」：a3 变红（断言可判别）且 a1 仍绿（破坏只
        # 针对原型键判定）——内层 a3.* FAIL 是红证据本身，不计入失败。
        clause1_red(repo, binary, scratch / "clause1", revision,
                    evidence / "clause1", ledger["clause1"])
        proof_fail = [n for n, s, d in ledger["clause1"].items
                      if s == "FAIL" and not n.startswith("clause1.inner.")]
        red_items = [n for n, s, d in ledger["clause1"].items
                     if s == "FAIL" and n.startswith("clause1.inner.a3.")]
        exit_code = 0 if not proof_fail and red_items else 1
        summary = {"mode": args.mode, "revision": revision, "started": started,
                   "finished": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
                   "build": build_info, "exit": exit_code,
                   "proofFail": proof_fail, "redEvidence": red_items,
                   "checks": {g: c.to_json() for g, c in ledger.items()}}
        (scratch / "RESULT.json").write_text(json.dumps(summary, indent=2, ensure_ascii=False),
                                             encoding="utf-8")
        print(f"\nSUMMARY(clause1-red): redEvidence={red_items} proofFail={proof_fail} "
              f"exit={exit_code}（红证明成立=0：a3 红 + a1 绿 + 破坏注入成功）")
        return exit_code

    # ---------------- full 模式：主实例（D2 508 开启）----------------
    main_dir = scratch / "main-instance"
    main_dir.mkdir(parents=True, exist_ok=True)
    srv = ServerInstance("main", binary, main_dir / "main.db", repo / "admin",
                         ["-enable-query-retention", "-enable-query-508"],
                         main_dir, revision)
    srv.issue_admin_token()
    srv.start()
    dev = None
    try:
        robot = "mod-main-robot"
        robot_token = secrets.token_hex(32)
        dev = pair_device(srv)
        seed_api_token(srv.db_path, robot_token, robot)
        bind_robot(srv.db_path, dev.device_id, robot)
        print(f"[bootstrap] device={dev.device_id} robot={robot}（合成身份，全部 loopback）")

        scenario_d(srv, dev, robot, robot_token, evidence / "D", ledger["D"])
        browser_scenario_a(srv, dev, robot, robot_token, evidence / "A", ledger["A"])
        scenario_c(srv, dev, evidence / "C", ledger["C"])
        scenario_b(srv, evidence / "B", ledger["B"])
        scenario_e(srv, evidence / "E", ledger["E"])
        # 零外发纪律：主实例必须以回调禁用面启动（无 -callback-url；outbox 投递不产生出站连接）
        ledger["D"].check("d.server_started_with_callbacks_disabled",
                          "callback=disabled" in srv.log_text(),
                          "主实例必须以回调禁用面启动")
    except EnvError as e:
        print(f"[fatal] {e}")
        raise
    finally:
        if dev is not None:
            dev.close()
        srv.stop()

    scenario_f(repo, binary, scratch, revision, evidence / "F", ledger["F"])

    # 工件非空自检（条款②）
    artifact_ck = Checks("__artifacts__")
    artifact_self_check(scratch, evidence, groups, artifact_ck)
    ledger["__artifacts__"] = artifact_ck

    failed = sum(len(c.failed()) for c in ledger.values())
    total = sum(len(c.items) for c in ledger.values())
    exit_code = 0 if failed == 0 else 1
    finished = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    # W6-R1 F-1/F-4 对齐（WAVE3-R2 顺手）：RESULT.json 内嵌 exit，与 clause1-red
    # 及 wq2 一致性矩阵引擎的 RESULT 形状统一（revision/timestamps 原已内嵌）。
    summary = {"mode": "full", "revision": revision, "started": started,
               "finished": finished, "build": build_info, "exit": exit_code,
               "counts": {"total": total, "fail": failed},
               "groups": {g: {"total": len(c.items), "fail": len(c.failed())}
                          for g, c in ledger.items()},
               "checks": {g: c.to_json() for g, c in ledger.items()}}
    (scratch / "RESULT.json").write_text(json.dumps(summary, indent=2, ensure_ascii=False),
                                         encoding="utf-8")
    append_gate(args.gate_log, {"mode": "full", "revision": revision,
                                "scratch": str(scratch), "finished": finished,
                                "counts": summary["counts"], "exit": exit_code})
    print("\n==== MODULE-E2E 汇总 ====")
    for g in groups:
        c = ledger[g]
        print(f"[{g}] total={len(c.items)} fail={len(c.failed())}"
              + ("".join(f"\n  FAIL {n} — {d}" for n, s, d in c.failed())))
    print(f"SUMMARY: total={total} fail={failed} exit={exit_code}")
    print(f"MODULE_E2E_EXIT={exit_code}")
    return exit_code


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except EnvError as e:
        print(f"MODULE-E2E-ENV-ERROR: {e}", file=sys.stderr)
        sys.exit(2)
