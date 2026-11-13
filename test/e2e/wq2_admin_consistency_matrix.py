# -*- coding: utf-8 -*-
"""WAVE4-Q2 前后端一致性矩阵：19 页×字段级三方对照（页面呈现 ↔ admin API 响应 ↔ SQLite 实况）。

方法（WAVE4-MASTER-PLAN Q2）：
  - 隔离服务端实例（全新 SQLite + 合成数据；与 w2h 同源 seed，另补 Q2 专项行），
    BuildRevision 注入构建的二进制（调用方负责，裸 go build 的 revision=unknown
    会使 server-version 呈现面失真——教训在案）。
  - Playwright 逐页取 DOM 值（结构化：可见文本/标题属性/折叠区/输入值/状态徽标/
    错误行/时间串），同页捕获 /api/v1/admin/** 真实 JSON 响应，只读 SQL 全表快照
    （开跑/收尾两次取并集，容纳 last_used_ms 等运行期合法变动）。
  - 三方 diff 引擎（纯函数，输入=capture.json+sql.json，可离线重放）核：
      1) 字段名/类型（API 记录 ↔ SQL 列，行级映射比对；派生字段做存在性核）
      2) 空态呈现（空库实例 C 逐页 + A/B 内空子列表：— / 未上报 / 未绑定等）
      3) 错误码呈现（HTTP 401/404/503/400 实况探针 + exec errorCode 500/201002 行）
      4) 时间显示（UTC 存储 → 浏览器本地时区展示：双时区全量跑，逐串比对
         fmtMs 等价渲染，含 UTC±HH:MM 后缀； fabricated 时间=漂移）
      5) ID 截断（>16 字符 前八…后四；title 属性带完整值；可见文本不得出现
         完整长 ID——details/pre/code 折叠区白名单除外）
      6) 枚举文案（state pill ↔ catalog statusLegend/STNAME；type 文案 ↔
         catalog name (type)；risk pill ↔ riskClass）
  - 输出：matrix.json（机读）+ matrix.md（人读 19 页矩阵）+ drift 清单；
    退出码 0=无未登记漂移。

注意：本 spec 不注册进 run_admin_regressions.mjs（需要构建好的服务端二进制 +
Playwright + 隔离实例，属浏览器级验收面；Node 侧可重复锁面由
test/admin_consistency_matrix.spec.mjs 承担，fixtures 源于本脚本 capture）。
"""
import argparse
import json
import re
import sqlite3
import subprocess
import sys
import time
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.parse import quote, urlsplit
from urllib.request import Request, urlopen

from playwright.sync_api import sync_playwright

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from w2h_admin_layout_acceptance import (  # noqa: E402
    PAGES, DEV_A, DEV_B, DEV_G, CMD_OK, ROBOT_REG, LOOPBACK_CB,
    seed_main, seed_d2, run_token, start_server, wait_ready, free_port)

REPO = HERE.resolve().parents[1]
ADMIN_HTML = REPO / "admin" / "index.html"

Q2_SUPPLEMENT_NOTE = "wq2-supplement"
# 已知 errorCode（errLine 静态映射内）与未登记码各一行，锁「错误码呈现」面
CMD_FAILED = "w2h-cmd-failed-000000000001"

TIME_RE = re.compile(r"\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} UTC[+-]\d{2}:\d{2}")
ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_-]{15,}$")
# 只有标识符语义的字段才适用「前8…后4」截断规则（枚举/错误码/参数键不是 ID）。
# robotId/eventId/grantId/profileId/approvalRef 为运维手柄域（登记为设计面，
# 不入截断核）：robot 登记与绑定、D2 观察选择/撤销/32hex 校验都需逐字精确值。
ID_LEAF_SUFFIX = ("Id",)
ID_LEAF_EXTRA = {"target", "subject", "lastCommandId"}
ID_LEAF_EXCLUDE = {"robotId", "eventId", "grantId", "profileId", "approvalRef", "codeHash", "tokenHash"}
# SQL 存在性豁免：请求期生成/运行期被覆写/后台 worker 持续改写的动态时间戳
# （capture 为 start/end 双快照并集，中间值合法被覆写——登记而非漂移）
SQL_EXIST_EXEMPT = {"generatedAtMs", "lastUsedMs", "nextAttemptMs", "updatedAtMs", "attempts"}
# 时间戳字段全集（admin fmtMs 消费面；D2 域无 Ms 后缀）
TS_LEAVES = {"atMs", "observedAt", "receivedAt", "bodyExpires", "approvedAt", "validUntil", "expiresAt"}
# 枚举徽标 class 复用面（非指令状态语义，文案为设计面不入契约核）：
# cron 启用徽标复用 st-succeeded / 配对码过期复用 st-expired / 事件详情徽标复用
# st-execution_unknown（文本为 E 编号）
PILL_REUSE_ALLOW = {("tasks-cron", "succeeded"), ("devices-pair", "expired"),
                    ("obs-execlogs", "execution_unknown")}
# 完整长 ID 展示的登记面（W2H 结论#7 的显式例外，设计决策非漂移——逐页理由）：
# robots=登记/绑定需逐字核对身份（页面明示不从其他标识推导，下拉值亦需完整）；
# tasks-current=任务轨迹唯一事实入口，commandId 完整显示+复制是支撑工作流
ID_FULL_DISPLAY_REGISTER = {
    "robots": "登记/绑定身份核对域：逐字精确显示是操作安全前提（含下拉值）",
    "tasks-current": "唯一事实入口详情页：commandId 完整显示+复制按钮的支撑工作流",
}


def is_id_leaf(path):
    leaf = path.rsplit(".", 1)[-1].split("[")[0]
    if leaf in ID_LEAF_EXCLUDE:
        return False
    return leaf.endswith(ID_LEAF_SUFFIX) or leaf in ID_LEAF_EXTRA


def is_ts_leaf(path):
    leaf = path.rsplit(".", 1)[-1].split("[")[0]
    return leaf.endswith("Ms") or leaf in TS_LEAVES

EXTRACT_JS = """
() => {
  const stripClone = (el) => { const c = el.cloneNode(true);
    c.querySelectorAll('details,pre,code').forEach(n => n.remove()); return c; };
  const body = document.body;
  const visibleText = stripClone(body).innerText || '';
  const rawText = body.innerText || '';
  const titles = [];
  document.querySelectorAll('[title]').forEach(e => titles.push(e.getAttribute('title')));
  const foldText = [];
  document.querySelectorAll('details,pre,code').forEach(e => foldText.push(e.innerText || ''));
  const inputs = [];
  document.querySelectorAll('input,textarea,select').forEach(e =>
    inputs.push({id: e.id, type: e.type || e.tagName.toLowerCase(), value: String(e.value || '')}));
  const pills = [];
  document.querySelectorAll('.pill').forEach(e => pills.push({cls: String(e.className), text: (e.innerText || '').trim()}));
  const errlines = [];
  document.querySelectorAll('.errline').forEach(e => errlines.push((e.innerText || '').trim()));
  const banners = [];
  document.querySelectorAll('#banner,#okmsg').forEach(e => { if ((e.innerText||'').trim()) banners.push(e.innerText.trim()); });
  return { visibleText, rawText: rawText.slice(0, 60000), titles, foldText,
           inputs, pills, errlines, banners, lastSync: window.__lastSync || null,
           url: location.hash };
}
"""

# ---------------- SQL 侧表映射（API 记录字段 ↔ SQLite 列；行级严格比对） ----------------
# fields: api_field -> sql_column（同表）；join2: 二级表（devices 的 client 上报）。
# volatile 字段（运行期合法变动）与派生字段不入严格表，走存在性核。
TABLE_MAP = {
    "/api/v1/admin/devices": {
        "list": "devices", "table": "devices", "pk": ("deviceId", "device_id"),
        "fields": {"deviceId": "device_id", "robotId": "robot_id", "deviceName": "device_name",
                   "status": "status", "tokenVersion": "token_version", "epoch": "epoch",
                   "pairedAtMs": "paired_at", "updatedAtMs": "updated_at"},
        "join": {"table": "device_client_reports", "on": ("deviceId", "device_id"),
                 "fields": {"clientVersion": "client_version", "clientVersionReportedAtMs": "reported_at",
                            "wecomVersion": "wecom_version", "wecomVersionReportedAtMs": "wecom_reported_at"}},
        "derived": {"online": "网关实时快照（无 WS 连接=离线）", "lastSessionMs": "device_sessions 派生"},
    },
    "/api/v1/admin/robots": {
        "list": "robots", "table": "robot_registry_candidate", "pk": ("robotId", "robot_id"),
        "fields": {"robotId": "robot_id", "createdMs": "created_ms"},
        "derived": {"deviceId": "devices.robot_id 绑定关系派生", "enabled": "启动标志回显"},
    },
    "/api/v1/admin/commands": {
        "list": "commands", "table": "commands", "pk": ("commandId", "command_id"),
        "fields": {"commandId": "command_id", "target": "target", "type": "command_type",
                   "state": "state", "riskClass": "risk_class", "createdAtMs": "created_at",
                   "terminalAtMs": "terminal_at", "terminalState": "terminal_state"},
        "coerce": {"dryRun": lambda v: bool(v)},
        "sql_coerce": {"dry_run": lambda v: bool(v)},
        "fields_dryrun": ("dryRun", "dry_run"),
        "derived": {"errorCode": "回执事件派生（可空）", "lastError": "outbox/事件派生"},
    },
    "/api/v1/admin/queue": {
        "list": "queue", "table": "commands", "pk": ("commandId", "command_id"),
        "where": ("state", "queued"),
        "fields": {"commandId": "command_id", "target": "target", "type": "command_type",
                   "riskClass": "risk_class", "createdAtMs": "created_at"},
        "derived": {"position": "列表序派生"},
    },
    "/api/v1/admin/approvals": {
        "list": "approvals", "table": "approvals", "pk": ("approvalId", "approval_id"),
        "fields": {"approvalId": "approval_id", "tenant": "tenant", "actor": "actor",
                   "target": "target", "type": "command_type", "riskClass": "risk_class",
                   "status": "status", "approver": "approver", "reason": "reason",
                   "createdAtMs": "created_ms", "decidedAtMs": "decided_ms"},
        "coerce": {"recurring": lambda v: bool(v)},
        "sql_coerce": {"recurring": lambda v: bool(v)},
        "fields_dryrun": ("recurring", "recurring"),
    },
    "/api/v1/admin/cron-jobs": {
        "list": "jobs", "table": "cron_jobs", "pk": ("jobId", "job_id"),
        "fields": {"jobId": "job_id", "name": "name", "target": "target", "type": "command_type",
                   "cronExpr": "cron_expr", "riskClass": "risk_class", "approvalId": "approval_id",
                   "lastFireMs": "last_fire_ms", "nextFireMs": "next_fire_ms",
                   "lastCommandId": "last_command_id", "createdAtMs": "created_ms"},
        "coerce": {"enabled": lambda v: bool(v)},
        "sql_coerce": {"enabled": lambda v: bool(v)},
        "fields_dryrun": ("enabled", "enabled"),
        "derived": {"lastResult": "last_command 终态派生"},
    },
    "/api/v1/admin/callbacks": {
        "list": "callbacks", "table": "openapi_callbacks", "pk": ("robotId", "robot_id"),
        "fields": {"robotId": "robot_id", "type": "type", "callbackUrl": "callback_url"},
        "derived": {"target": "robot 级绑定为空串", "typeName": "静态枚举文案", "enabled": "静态启用态"},
    },
    "/api/v1/admin/callbacks/logs": {
        "list": "logs", "table": "outbox", "pk": ("id", "id"),
        "fields": {"id": "id", "commandId": "command_id", "kind": "kind", "status": "status",
                   "lastError": "last_error", "createdAtMs": "created_at"},
        "volatile": {"attempts", "nextAttemptMs", "updatedAtMs", "httpStatus"},
        "nullable_zero": {"httpStatus": "http_status"},
    },
    "/api/v1/admin/logs/executions": {
        "list": "events", "table": "command_events", "pk": ("id", "id"),
        "fields": {"id": "id", "commandId": "command_id", "edge": "edge_id",
                   "fromState": "from_state", "toState": "to_state", "event": "event",
                   "detail": "detail", "atMs": "at"},
    },
    "/api/v1/admin/logs/audit": {
        "list": "entries", "table": "audit_log", "pk": ("id", "id"),
        "fields": {"id": "id", "kind": "kind", "subject": "subject", "detail": "detail", "atMs": "at"},
        "grows": "管理面读操作会追加审计行；严格比对仅限 seed 期 subject",
    },
    "/api/v1/admin/tokens": {
        "list": "tokens", "table": "api_tokens", "pk": ("hashPrefix8", None),
        "fields": {"robotId": "robot_id", "tenant": "tenant", "status": "status"},
        "volatile": {"lastUsedMs", "createdMs"},
        "derived": {"hashPrefix8": "substr(token_hash,1,8)（页面仅前 8 位）", "scope": "管理/机器人令牌域派生"},
    },
    "/api/v1/admin/whitelist": {
        "list": "entries", "table": "recipient_whitelist", "pk": ("recipient", "recipient"),
        "fields": {"target": "target", "recipient": "recipient"},
        "volatile": {"atMs"},
    },
    "/api/v1/admin/message-observations": {
        "list": "items", "table": "d2_message_capture_observations_v1", "pk": ("eventId", "event_id"),
        "fields": {"eventId": "event_id", "target": "target", "observedAt": "observed_at",
                   "receivedAt": "received_at", "bodyExpires": "body_expires",
                   "messageCount": "message_count", "dataState": "data_state",
                   "deliveryState": "delivery_state"},
        "derived": {"deviceId": "target 同义回显", "bodyAvailable": "body_expires/状态派生",
                    "profileId/appVersion": "grants 关联回显", "policyState": "运行时派生"},
    },
    "/api/v1/admin/message-observations/grants": {
        "list": "items", "table": "d2_message_capture_grants_v1", "pk": ("grantId", "id"),
        "fields": {"grantId": "id", "target": "target", "profileId": "profile_id",
                   "appVersion": "app_version", "roomType": "room_type",
                   "approvedAt": "approved_at", "validUntil": "valid_until",
                   "approvalRef": "approval_ref"},
        "volatile_bool": {"revoked": "revoked"},  # 运行时状态机可翻转
        "derived": {"allowSameTitleRooms/allowVisibleSnapshots/scopeKind": "策略回显"},
    },
}

STNAME_SRC_KEYS = ["queued", "dispatched", "acked", "running", "succeeded", "failed",
                   "cancelled", "execution_unknown", "awaiting_approval", "expired", "rejected"]


def parse_stname(html: str):
    m = re.search(r"var STNAME = \{([^}]*)\};", html)
    out = {}
    if m:
        for k, v in re.findall(r'(\w+):\s*"([^"]+)"', m.group(1)):
            out[k] = v
    return out


def short_id_plain(v: str) -> str:
    s = str(v)
    return s[:8] + "…" + s[-4:] if len(s) > 16 else s


def fmt_ms(ms, tz) -> str:
    """admin fmtMs 的 Python 等价（UTC 存储 → 浏览器本地时区 + UTC±HH:MM 后缀）。"""
    try:
        n = float(ms)
    except (TypeError, ValueError):
        return "—"
    if ms in (None, "", 0) or n == 0 or ms != ms or n in (float("inf"), float("-inf")):
        return "—"
    dt = datetime.fromtimestamp(n / 1000.0, tz)
    off = tz.utcoffset(dt)
    total = int(off.total_seconds()) // 60
    sign = "+" if total >= 0 else "-"
    a = abs(total)
    return dt.strftime("%Y-%m-%d %H:%M:%S") + f" UTC{sign}{a // 60:02d}:{a % 60:02d}"


def walk_json(v, path=""):
    """递归枚举 (path, value)。"""
    if isinstance(v, dict):
        for k, x in v.items():
            yield from walk_json(x, f"{path}.{k}" if path else k)
    elif isinstance(v, list):
        for i, x in enumerate(v):
            yield from walk_json(x, f"{path}[{i}]")
    else:
        yield path, v


def seed_supplement(db_path):
    """Q2 专项补充：已知/未登记 errorCode 各一（错误码呈现面）+ 对齐
    device_client_reports 与 devices 的 join 键（identity_key/paired_at/token_version），
    使 admin API 的 clientVersion/wecomVersion 聚合面真实回读（w2h seed 的占位键
    不满足 admin.go:477 的 identity join，版本字段会如实空回——非服务端漂移）。"""
    con = sqlite3.connect(str(db_path))
    cur = con.cursor()
    now = int(time.time() * 1000)
    ago = lambda h: now - int(h * 3600 * 1000)  # noqa: E731
    cur.execute("INSERT INTO command_events(command_id, edge_id, from_state, to_state, event, detail, at)"
                " VALUES(?,?,?,?,?,?,?)",
                (CMD_FAILED, "wq2-edge-knownerr", "dispatched", "failed", "exec_result",
                 '{"errorCode":201002}', ago(3.4)))
    # 失败任务回执 outbox（结果区 errorCode 呈现面）：未登记码 500 + 已知码 201002
    for code in (500, 201002):
        cur.execute("INSERT INTO outbox(command_id, kind, payload, attempts, next_attempt, status,"
                    " last_error, created_at, updated_at, http_status) VALUES(?,?,?,?,?,?,?,?,?,?)",
                    (CMD_FAILED, "exec_result",
                     json.dumps({"commandId": CMD_FAILED, "state": "failed", "errorCode": code},
                                ensure_ascii=False),
                     1, ago(2), "dead", "wq2 synthetic delivery failure", ago(3), ago(2), 0))
    cur.execute("UPDATE device_client_reports SET"
                " identity_key=(SELECT ed25519_public_key FROM devices d WHERE d.device_id=device_client_reports.device_id),"
                " paired_at=(SELECT paired_at FROM devices d WHERE d.device_id=device_client_reports.device_id),"
                " token_version=(SELECT token_version FROM devices d WHERE d.device_id=device_client_reports.device_id)")
    con.commit()
    con.close()


def dump_sql(db_path):
    con = sqlite3.connect(str(db_path))
    con.row_factory = sqlite3.Row
    cur = con.cursor()
    tables = [r[0] for r in cur.execute(
        "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name")]
    out = {}
    for t in tables:
        try:
            out[t] = [dict(r) for r in cur.execute(f"SELECT * FROM [{t}]")]
        except sqlite3.Error:
            out[t] = []
    con.close()
    return out


def sql_union(dumps):
    u = {}
    for d in dumps:
        for t, rows in d.items():
            u.setdefault(t, [])
            seen = {json.dumps(r, sort_keys=True, default=str) for r in u[t]}
            for r in rows:
                key = json.dumps(r, sort_keys=True, default=str)
                if key not in seen:
                    u[t].append(r)
                    seen.add(key)
    return u


def all_sql_integers(u):
    vals = set()
    for rows in u.values():
        for r in rows:
            for v in r.values():
                if isinstance(v, int):
                    vals.add(v)
    return vals


def all_sql_strings(u):
    vals = set()
    for rows in u.values():
        for r in rows:
            for v in r.values():
                if isinstance(v, str):
                    vals.add(v)
    return vals


# Q2 补充交互覆盖（W6 审计补位）：tasks-send 选中设备后渲染
# 「选中设备卡（pickbox）+ 执行设备条」两个 ID 呈现位
def _ts_select_device(pg):
    pg.select_option("#send-device", index=1)
    pg.wait_for_timeout(400)


Q2_EXTRA_INTERACT = {"tasks-send": _ts_select_device}


class Collector:
    def __init__(self, binary, run_dir, tz_id, width=1440):
        self.binary = binary
        self.run_dir = run_dir
        self.tz_id = tz_id
        self.width = width
        self.logs = run_dir / "logs"
        self.dbdir = run_dir / "db"
        for d in (self.logs, self.dbdir):
            d.mkdir(parents=True, exist_ok=True)
        self.capture = {"tz": tz_id, "pages": {}, "probes": {}}
        self.sql = {}

    def start_instances(self):
        d = self.dbdir
        for name in ("seeded.db", "empty.db", "d2.db"):
            for suffix in ("", "-wal", "-shm"):
                p = Path(str(d / name) + suffix)
                if p.exists():
                    p.unlink()
        db_a, db_c, db_b = d / "seeded.db", d / "empty.db", d / "d2.db"
        self.tok_a = run_token(self.binary, db_a, "-issue-admin-token", self.run_dir)
        self.appr_a = run_token(self.binary, db_a, "-issue-approver-token", self.run_dir)
        self.tok_c = run_token(self.binary, db_c, "-issue-admin-token", self.run_dir)
        self.tok_b = run_token(self.binary, db_b, "-issue-admin-token", self.run_dir)
        seed_main(db_a)
        seed_supplement(db_a)
        admin_ui = str(REPO / "admin")
        reg_flags = ["-admin-ui", admin_ui, "-enable-robot-registry"]
        d2_flags = ["-admin-ui", admin_ui, "-enable-query-retention", "-enable-message-observations",
                    "-message-observation-policy", "incoming-text-snapshot-24h-v1",
                    "-callback-secret", "wq2-synthetic-callback-secret"]
        port_a, port_c, port_b = free_port(), free_port(), free_port()
        self.proc_a, _, self.log_a = start_server(self.binary, db_a, port_a, self.run_dir,
                                                  self.logs / "server-seeded.log", reg_flags)
        self.proc_c, _, self.log_c = start_server(self.binary, db_c, port_c, self.run_dir,
                                                  self.logs / "server-empty.log", reg_flags)
        self.proc_b, _, self.log_b = start_server(self.binary, db_b, port_b, self.run_dir,
                                                  self.logs / "server-d2-first.log", d2_flags)
        try:
            wait_ready(f"http://127.0.0.1:{port_b}", self.proc_b, timeout=40)
            self.proc_b.terminate()
            self.proc_b.wait(timeout=15)
            self.log_b.close()
            seed_d2(db_b)
            self.proc_b, _, self.log_b = start_server(self.binary, db_b, port_b, self.run_dir,
                                                      self.logs / "server-d2.log", d2_flags)
        except Exception:
            self.stop_instances()
            raise
        self.bases = {"A": f"http://127.0.0.1:{port_a}", "C": f"http://127.0.0.1:{port_c}",
                      "B": f"http://127.0.0.1:{port_b}"}
        self.dbs = {"A": db_a, "C": db_c, "B": db_b}
        self.tokens = {"A": self.tok_a, "C": self.tok_c, "B": self.tok_b}
        for k in ("A", "B", "C"):
            wait_ready(self.bases[k], {"A": self.proc_a, "B": self.proc_b, "C": self.proc_c}[k], timeout=40)
        self.sql_start = {k: dump_sql(v) for k, v in self.dbs.items()}

    def stop_instances(self):
        for attr in ("proc_a", "proc_b", "proc_c"):
            proc = getattr(self, attr, None)
            if proc is not None and proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    proc.kill()
        for attr in ("log_a", "log_b", "log_c"):
            f = getattr(self, attr, None)
            if f:
                f.close()

    # ---------- Playwright ----------
    def open_page(self, browser, base, token, route, marker, marker_texts, interact=None, bad_token=False):
        ctx = browser.new_context(viewport={"width": self.width, "height": 1000},
                                  timezone_id=self.tz_id)
        ctx.route("**/*", lambda route_: route_.continue_()
                  if route_.request.url.startswith(base) else route_.abort())
        page = ctx.new_page()
        apis = []
        page.on("response", lambda resp: self._on_response(resp, apis, base))
        if bad_token:
            page.goto(base + "/admin/#token=" + quote("wq2-invalid-token-synthetic", safe=""))
        else:
            page.goto(base + "/admin/#token=" + quote(token, safe=""))
        page.wait_for_function("!location.hash.includes('token=')", timeout=15000)
        page.goto(base + "/admin/#" + route)
        try:
            page.wait_for_selector(marker, state="attached", timeout=15000)
        except Exception:
            pass
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            text = page.evaluate("() => document.body.innerText || ''")
            if all(m in text for m in marker_texts) or (time.monotonic() > deadline - 10):
                break
            page.wait_for_timeout(200)
        if interact:
            interact(page)
            page.wait_for_timeout(400)
        page.wait_for_timeout(450)
        dom = page.evaluate(EXTRACT_JS)
        ctx.close()
        return {"apis": apis, "dom": dom}

    def _on_response(self, resp, apis, base):
        try:
            url = resp.url
            if "/api/v1/admin/" not in url:
                return
            parts = urlsplit(url)
            path = parts.path + ("?" + parts.query if parts.query else "")
            body = None
            try:
                body = resp.json()
            except Exception:
                try:
                    body = resp.text()[:2000]
                except Exception:
                    body = None
            apis.append({"path": path, "status": resp.status, "body": body})
        except Exception:
            pass

    def collect(self):
        stname = parse_stname(ADMIN_HTML.read_text(encoding="utf-8"))
        self.capture["stname"] = stname
        with sync_playwright() as p:
            browser = p.chromium.launch(headless=True)
            # Q2 补充交互（W6 审计补位）：w2h 无 interact 的页面中，tasks-send 的
            # 设备选中上下文（pickbox/执行设备条）是 ID 呈现位——选中首台设备覆盖
            for spec in PAGES:
                inst = spec.get("base", "A")
                empty = spec.get("empty_route")
                entries = {}
                interact = spec.get("interact") or Q2_EXTRA_INTERACT.get(spec["key"])
                # normal 态（A/B 实例合成数据）
                got = self.open_page(
                    browser, self.bases[inst], self.tokens[inst], spec["route"],
                    spec["main"], spec["normal"], interact)
                got["inst"] = inst
                entries["normal"] = got
                # empty 态：D2 页（base B）用自身空查询（interact_empty）；
                # 其余优先实例 C（A/C 共享路由）
                if inst == "B" and spec.get("interact_empty"):
                    got = self.open_page(
                        browser, self.bases["B"], self.tokens["B"], spec["route"],
                        spec["main"], spec["empty"], spec["interact_empty"])
                    got["inst"] = "B"
                    entries["empty"] = got
                elif empty:
                    got = self.open_page(
                        browser, self.bases["C"], self.tokens["C"], empty,
                        spec["main"], spec["empty"])
                    got["inst"] = "C"
                    entries["empty"] = got
                elif inst != "C":
                    got = self.open_page(
                        browser, self.bases["C"], self.tokens["C"], spec["route"],
                        spec["main"], spec["empty"])
                    got["inst"] = "C"
                    entries["empty"] = got
                self.capture["pages"][spec["key"]] = {
                    "zh": spec["zh"], "base": inst, "route": spec["route"],
                    "states": entries,
                }
                print(f"[collect] {spec['key']} tz={self.tz_id} apis="
                      f"{len(entries['normal']['apis'])}", flush=True)
            # ---- 错误码实况探针（真实服务端返回，非注入） ----
            probes = {}
            bad = self.open_page(browser, self.bases["A"], None, "/devices", "#dv-body", [],
                                 bad_token=True)
            probes["devices-401"] = bad
            notfound = self.open_page(browser, self.bases["A"], self.tok_a,
                                      "/tasks-current?id=wq2-no-such-command-00001", "#tc-body", ["任务详情加载失败"])
            probes["tasks-current-404"] = notfound
            dev_nf = self.open_page(browser, self.bases["A"], self.tok_a,
                                    "/devices-detail?id=wq2-no-such-device-0000000", "#dd-body", ["设备不存在或已删除"])
            probes["devices-detail-404"] = dev_nf
            # A 实例未启用 D2 的两种真实形态：
            # obs-messages 列表 = 200 + policyState=disabled（G5 成功分支兜底）；
            # capture-approvals 授权面 = 503 QUERY_RETENTION_DISABLED（G5 错误分支兜底）
            mo_spec = next(s for s in PAGES if s["key"] == "obs-messages")
            d2off = self.open_page(browser, self.bases["A"], self.tok_a, "/obs-messages",
                                   "#mo-panel", [], mo_spec.get("interact"))
            probes["obs-messages-notenabled-200"] = d2off
            ca_spec = next(s for s in PAGES if s["key"] == "capture-approvals")
            caoff = self.open_page(browser, self.bases["A"], self.tok_a, "/capture-approvals",
                                   "#ca-panel", [], ca_spec.get("interact"))
            probes["capture-approvals-503"] = caoff
            # whitelist 空目标：真实 400 INVALID_TARGET（settings 页只读 GET 面）
            wl = self.open_page(browser, self.bases["A"], self.tok_a, "/settings", "#sv-l2", [])
            probes["settings-whitelist-400"] = wl
            # exec errorCode 呈现：失败任务轨迹（未登记码 500=「未登记错误码」，
            # 已知码 201002=「等待超时」——Q2 补充事件 wq2-edge-knownerr）
            failed = self.open_page(browser, self.bases["A"], self.tok_a,
                                    "/tasks-current?id=" + CMD_FAILED, "#tc-body", ["失败"])
            probes["tasks-current-errorcode"] = failed
            self.capture["probes"] = {k: v for k, v in probes.items()}
            browser.close()
        self.sql_end = {k: dump_sql(v) for k, v in self.dbs.items()}
        self.sql = {"start": self.sql_start, "end": self.sql_end}


# ---------------- 三方 diff 引擎（离线可重放） ----------------
def diff_matrix(capture, sql, tz):
    tzinfo = timezone(timedelta(minutes=0))
    try:
        from zoneinfo import ZoneInfo
        tzinfo = ZoneInfo(tz)
    except Exception:
        pass
    stname = capture.get("stname", {})
    status_legend = {}
    risk_legend = {}
    catalog_names = {}
    for page in capture["pages"].values():
        for state in page["states"].values():
            for api in state["apis"]:
                if "/api/v1/admin/catalog" in api["path"] and isinstance(api["body"], dict):
                    status_legend = api["body"].get("statusLegend") or {}
                    risk_legend = api["body"].get("riskLegend") or {}
                    for c in api["body"].get("commands", []):
                        catalog_names[c.get("type")] = c.get("name")
    union = {k: sql_union([sql["start"].get(k, {}), sql["end"].get(k, {})]) for k in ("A", "B", "C")}
    ints = {k: all_sql_integers(union[k]) for k in union}
    strs = {k: all_sql_strings(union[k]) for k in union}

    matrix = {}
    drifts = []
    for key, page in capture["pages"].items():
        inst = page["base"]
        row = {"zh": page["zh"], "base": inst, "dims": {}, "apis": 0}
        for state_name, state in page["states"].items():
            dom = state["dom"]
            apis = state["apis"]
            row["apis"] += len(apis)
            checks = []

            # ---- 维度4：时间显示 ----
            dom_times = set(TIME_RE.findall(dom["rawText"]))
            api_ts = {}
            for api in apis:
                if not isinstance(api["body"], dict):
                    continue
                for path, v in walk_json(api["body"]):
                    if isinstance(v, (int, float)) and not isinstance(v, bool):
                        if is_ts_leaf(path):
                            api_ts[(api["path"], path)] = v
            # 客户端本地时间源：顶栏「数据更新于」= 最近一次成功 API 的本地时刻
            #（window.__lastSync，设计面——不是 API/SQL 值，单独登记为允许来源）
            last_sync = dom.get("lastSync")
            if isinstance(last_sync, (int, float)) and last_sync:
                api_ts[("(client)", "window.__lastSync")] = last_sync
            expected = {}
            for (api_path, path), v in api_ts.items():
                expected.setdefault(fmt_ms(v, tzinfo), []).append(f"{api_path} {path}")
            fabricated = sorted(t for t in dom_times if t not in expected)
            # SQL 存在性：API 时间戳值必须存在于对应实例 SQL 快照并集
            # （请求期生成/运行期覆写的动态字段豁免——由 run 窗口核取代）
            state_inst = state.get("inst", inst)
            iunion = ints[state_inst if state_inst in ints else "A"]
            sql_missing = []
            for (api_path, path), v in api_ts.items():
                leaf = path.rsplit(".", 1)[-1].split("[")[0]
                if leaf in SQL_EXIST_EXEMPT or api_path == "(client)":
                    continue  # 客户端本地时钟源（顶栏数据更新时间）无 SQL 对应面
                if v and v not in iunion:
                    sql_missing.append(f"{api_path} {path}={v}")
            checks.append({
                "dim": "time", "state": state_name,
                "dom_times": len(dom_times), "api_ts": len(api_ts),
                "fabricated": fabricated, "sql_missing": sql_missing,
                "ok": not fabricated and not sql_missing,
            })

            # ---- 维度5：ID 截断 ----
            api_ids = {}
            payload_echo = []
            PAYLOAD_LEAVES = {"detail", "lastError", "payload", "message", "body",
                              "note", "reason", "rawMsg", "example", "narrative", "text"}
            for api in apis:
                if not isinstance(api["body"], dict):
                    continue
                for path, v in walk_json(api["body"]):
                    leaf = path.rsplit(".", 1)[-1].split("[")[0]
                    if isinstance(v, str) and v and leaf in PAYLOAD_LEAVES:
                        payload_echo.append(v)
                    if (isinstance(v, str) and ID_RE.match(v) and len(v) > 16
                            and is_id_leaf(path)):
                        api_ids[v] = f"{api['path']} {path}"
            visible = dom["visibleText"]
            fold = "\n".join(dom["foldText"])

            def leak_in_payload_context(text, needle):
                """完整 ID 出现在 JSON/kv 载荷回显列（审计 extra/事件 detail）=
                登记面：诊断回显需原文，折叠区另有全量 JSON。"""
                for line in text.splitlines():
                    if needle not in line:
                        continue
                    t = line.strip()
                    if t.startswith(("{", "[", '"')) or re.match(r"^[\w.-]+=", t):
                        return True
                return False

            leaks, title_notes, registered = [], [], []
            displayed = 0
            for full, src in api_ids.items():
                if full in visible:
                    if leak_in_payload_context(visible, full):
                        continue  # JSON/kv 载荷回显行：登记为设计面
                    if any(full in pv for pv in payload_echo):
                        continue  # 服务端叙事/载荷字段原文回显（审计明细等）：登记面
                    if key in ID_FULL_DISPLAY_REGISTER:
                        registered.append(f"{src}（{ID_FULL_DISPLAY_REGISTER[key]}）")
                        continue
                    leaks.append(f"{src}: 完整长 ID 出现在可见文本")
                    continue
                if full in fold:
                    continue  # 折叠区/代码块完整显示=白名单
                t = short_id_plain(full)
                if t in dom["rawText"]:
                    displayed += 1
                    # title 属性覆盖率为信息指标（shortId 带 title / 裸 shortIdPlain
                    # 不带）：截断规则本体已满足，title 缺失登记为 LOW 备注不计漂移
                    if full not in dom["titles"]:
                        title_notes.append(f"{src}")
            checks.append({
                "dim": "id", "state": state_name, "api_ids": len(api_ids),
                "displayed": displayed, "leaks": leaks, "registered": registered,
                "title_notes": len(title_notes),
                "ok": not leaks,
            })

            # ---- 维度6：枚举文案 ----
            enum_bad = []
            state_records = 0
            domain = set(status_legend) | set(stname)
            # 状态徽标：每个 st-<state> 徽标文案必须等于契约标签
            # （catalog statusLegend 优先，STNAME 字面量兜底，均无=原值）；
            # class 复用面（PILL_REUSE_ALLOW）为设计样式复用，不入契约核
            for p in dom["pills"]:
                m = re.search(r"st-([A-Za-z_]+)", p["cls"])
                if not m:
                    continue
                v = m.group(1)
                if v not in domain or (key, v) in PILL_REUSE_ALLOW:
                    continue
                state_records += 1
                label = status_legend.get(v) or stname.get(v, v)
                if p["text"] != label:
                    enum_bad.append(f"state {v}: DOM '{p['text']}' ≠ 契约 '{label}'")
            # 事件流状态文本（执行日志/任务轨迹时间线：from → to 文本呈现）
            def state_label(v):
                return status_legend.get(v) or stname.get(v, v)

            for api in apis:
                if not isinstance(api["body"], dict):
                    continue
                evs = api["body"].get("events")
                if not isinstance(evs, list):
                    continue
                for ev in evs:
                    if not isinstance(ev, dict):
                        continue
                    fr, to = ev.get("fromState"), ev.get("toState")
                    if not (to and to in domain and " → " in dom["rawText"]):
                        continue
                    # 该事件渲染在本页的证据：目标态契约文本已出现
                    if state_label(to) not in dom["rawText"]:
                        continue
                    want = state_label(fr) + " → " + state_label(to) if fr else None
                    if want and want not in dom["rawText"]:
                        enum_bad.append(f"event {ev.get('edge')}: 期望 '{want}' 文本未见")
            # type 文案：出现在 DOM 的 (编号) 必须伴随 catalog 中文名
            for t, name in catalog_names.items():
                if f"({t})" in dom["rawText"] and name not in dom["rawText"]:
                    enum_bad.append(f"type {t}: 编号已显示但中文名缺失/漂移")
            checks.append({
                "dim": "enum", "state": state_name, "state_records": state_records,
                "bad": enum_bad, "ok": not enum_bad,
            })

            # ---- 维度1：字段名/类型（API↔SQL 行级） ----
            field_bad = []
            field_rows = 0
            s_union = union[state_inst if state_inst in union else "A"]
            for api in apis:
                base_path = api["path"].split("?")[0]
                spec = TABLE_MAP.get(base_path)
                if not spec or not isinstance(api["body"], dict):
                    continue
                recs = api["body"].get(spec["list"])
                if not isinstance(recs, list):
                    continue
                table_rows = s_union.get(spec["table"], [])
                where = spec.get("where")
                if where:
                    table_rows = [r for r in table_rows if r.get(where[0]) == where[1]]
                join_rows = {}
                if spec.get("join"):
                    join_rows = {r[spec["join"]["on"][-1]]: r
                                 for r in s_union.get(spec["join"]["table"], [])}
                by_pk = {}
                pk_sql_col = spec["pk"][1]
                if pk_sql_col:
                    by_pk = {str(r.get(pk_sql_col)): r for r in table_rows}
                for rec in recs:
                    if not isinstance(rec, dict):
                        continue
                    field_rows += 1
                    pkv = str(rec.get(spec["pk"][0], ""))
                    sqlrow = by_pk.get(pkv)
                    if pk_sql_col and sqlrow is None:
                        field_bad.append(f"{base_path} {spec['pk'][0]}={pkv}: API 记录在 SQL {spec['table']} 无对应行")
                        continue
                    if not pk_sql_col:
                        # 无主键列（tokens）：按 robotId+status 定位
                        cands = [r for r in table_rows if str(r.get("robot_id")) == str(rec.get("robotId"))
                                 and str(r.get("status")) == str(rec.get("status"))]
                        sqlrow = cands[0] if cands else None
                        if sqlrow is None:
                            field_bad.append(f"{base_path} token {rec.get('hashPrefix8')}: SQL api_tokens 无对应行")
                            continue
                    for f, col in spec["fields"].items():
                        if f not in rec:
                            continue
                        av, sv = rec[f], sqlrow.get(col)
                        if spec.get("sql_coerce") and col in spec["sql_coerce"]:
                            sv = spec["sql_coerce"][col](sv)
                        if spec.get("coerce") and f in spec["coerce"]:
                            av = spec["coerce"][f](av)
                        # 归一化：SQL NULL → API ""（Go 文本列）/ 0（整数列）为
                        # 服务端 JSON 序列化契约（冻结面），不视为漂移
                        if sv is None:
                            sv = 0 if isinstance(av, (int, float)) and not isinstance(av, bool) else ""
                        if av is None:
                            av = 0 if isinstance(sv, (int, float)) and not isinstance(sv, bool) else ""
                        if av != sv:
                            field_bad.append(f"{base_path} {pkv}.{f}: API={av!r} ≠ SQL {col}={sv!r}")
                    for f, col in spec.get("join", {}).get("fields", {}).items():
                        if f not in rec:
                            continue
                        jrow = join_rows.get(pkv)
                        if jrow is None:
                            if rec[f] not in ("", None, 0):
                                field_bad.append(f"{base_path} {pkv}.{f}: 无 device_client_reports 行但 API={rec[f]!r}")
                            continue
                        if rec[f] != jrow.get(col) and not (rec[f] in (None, "") and jrow.get(col) in (None, "")):
                            field_bad.append(f"{base_path} {pkv}.{f}: API={rec[f]!r} ≠ SQL {col}={jrow.get(col)!r}")
                    if spec.get("fields_dryrun"):
                        f, col = spec["fields_dryrun"]
                        if f in rec:
                            sv = sqlrow.get(col)
                            sv = spec["sql_coerce"][col](sv) if spec.get("sql_coerce") and col in spec["sql_coerce"] else sv
                            if bool(rec[f]) != bool(sv):
                                field_bad.append(f"{base_path} {pkv}.{f}: API={rec[f]!r} ≠ SQL {col}={sv!r}")
                    # volatile/nullable_zero 存在性核
                    for f in spec.get("volatile", ()):
                        if f in SQL_EXIST_EXEMPT:
                            continue
                        if f in rec and isinstance(rec[f], int) and rec[f] and rec[f] not in iunion:
                            field_bad.append(f"{base_path} {pkv}.{f}={rec[f]}: 不在 SQL 并集整数集")
                    for f, col in spec.get("nullable_zero", {}).items():
                        if f in rec and rec[f] not in (None, 0):
                            if rec[f] not in iunion:
                                field_bad.append(f"{base_path} {pkv}.{f}={rec[f]}: 不在 SQL 并集整数集")
            checks.append({
                "dim": "field", "state": state_name, "rows": field_rows,
                "bad": field_bad, "ok": not field_bad,
            })

            # ---- 维度2：空态呈现 ----
            empty_markers = []
            if state_name == "empty":
                spec = next(s for s in PAGES if s["key"] == key)
                text = dom["rawText"]
                for m in spec["empty"]:
                    empty_markers.append({"marker": m, "present": m in text})
            checks.append({
                "dim": "empty", "state": state_name, "markers": empty_markers,
                "ok": all(x["present"] for x in empty_markers) if empty_markers else True,
                "na": not empty_markers,
            })

            # ---- 维度3：错误码呈现（页面内 exec errorCode 行） ----
            errlines = dom["errlines"]
            err_show = [{"text": e} for e in errlines]
            checks.append({
                "dim": "errorcode", "state": state_name, "lines": err_show,
                "ok": True,
            })
            if state_name not in row["dims"]:
                row["dims"][state_name] = []
            row["dims"][state_name].extend(checks)
        matrix[key] = row

    # ---- 探针核对（错误码呈现） ----
    probe_out = {}
    p401 = capture["probes"].get("devices-401")
    if p401:
        apis401 = [a for a in p401["apis"] if a["status"] == 401]
        dom_text = p401["dom"]["rawText"]
        row401 = {"api_401_seen": bool(apis401),
                  "dom_401": ("401" in dom_text and ("鉴权" in dom_text or "会话" in dom_text)),
                  "banner": p401["dom"]["banners"]}
        probe_out["devices-401"] = row401
    p404 = capture["probes"].get("tasks-current-404")
    if p404:
        apis404 = [a for a in p404["apis"] if a["status"] == 404]
        probe_out["tasks-current-404"] = {
            "api_404_seen": bool(apis404),
            "dom": "任务详情加载失败" in p404["dom"]["rawText"]}
    pd404 = capture["probes"].get("devices-detail-404")
    if pd404:
        probe_out["devices-detail-404"] = {
            "dom": "设备不存在或已删除" in pd404["dom"]["rawText"]}
    p200 = capture["probes"].get("obs-messages-notenabled-200")
    if p200:
        # A 实例未启用 D2：观察列表面 200 + policyState=disabled（G5 成功分支）
        api200 = [a for a in p200["apis"]
                  if "message-observations?" in a["path"] and a["status"] == 200
                  and isinstance(a["body"], dict) and a["body"].get("policyState") == "disabled"]
        probe_out["obs-messages-notenabled-200"] = {
            "api_form": bool(api200),
            "dom": ("服务端采集保存未启用" in p200["dom"]["rawText"]
                    and "没有可列出的受控记录" in p200["dom"]["rawText"])}
    p503 = capture["probes"].get("capture-approvals-503")
    if p503:
        # A 实例未启用 D2：授权面 503 QUERY_RETENTION_DISABLED（G5 错误分支）
        apis503 = [a for a in p503["apis"]
                   if a["status"] == 503 and "message-observations/grants" in a["path"]
                   and isinstance(a["body"], dict) and a["body"].get("error") == "QUERY_RETENTION_DISABLED"]
        probe_out["capture-approvals-503"] = {
            "api_503_seen": bool(apis503),
            "dom": "服务端未启用消息观察" in p503["dom"]["rawText"]}
    pwl = capture["probes"].get("settings-whitelist-400")
    if pwl:
        apis400 = [a for a in pwl["apis"] if a["status"] == 400]
        probe_out["settings-whitelist-400"] = {
            "api_400_seen": bool(apis400),
            "error_code": next((a["body"].get("error") for a in apis400
                                if isinstance(a["body"], dict)), None)}
    perr = capture["probes"].get("tasks-current-errorcode")
    if perr:
        text = perr["dom"]["rawText"]
        probe_out["tasks-current-errorcode"] = {
            "unknown_500": "errorCode 500" in text and "未登记错误码" in text,
            "known_201002": "errorCode 201002" in text and "等待超时" in text,
        }
    return matrix, probe_out, {"statusLegend": status_legend, "riskLegend": risk_legend,
                               "catalogNames": {str(k): v for k, v in catalog_names.items()}}


def summarize(matrix, probe_out):
    """矩阵行 → 漂移清单。"""
    drifts = []
    for key, row in matrix.items():
        for state, checks in row["dims"].items():
            for c in checks:
                if c["dim"] == "time" and not c["ok"]:
                    for x in c["fabricated"]:
                        drifts.append({"page": key, "state": state, "dim": "time",
                                       "detail": f"DOM 时间无 API 来源（疑似伪造/漂移）: {x}"})
                    for x in c["sql_missing"]:
                        drifts.append({"page": key, "state": state, "dim": "time",
                                       "detail": f"API 时间戳无 SQL 实况: {x}"})
                if c["dim"] == "id" and not c["ok"]:
                    for x in c["leaks"]:
                        drifts.append({"page": key, "state": state, "dim": "id",
                                       "detail": x})
                if c["dim"] == "enum" and not c["ok"]:
                    for x in c["bad"]:
                        drifts.append({"page": key, "state": state, "dim": "enum",
                                       "detail": x})
                if c["dim"] == "field" and not c["ok"]:
                    for x in c["bad"]:
                        drifts.append({"page": key, "state": state, "dim": "field",
                                       "detail": x})
                if c["dim"] == "empty" and not c["na"] and not c["ok"]:
                    for x in c["markers"]:
                        if not x["present"]:
                            drifts.append({"page": key, "state": state, "dim": "empty",
                                           "detail": f"空态标记缺失: {x['marker']}"})
    for name, res in probe_out.items():
        if name == "devices-401" and not (res["api_401_seen"] and res["dom_401"]):
            drifts.append({"page": "devices", "state": "error401", "dim": "errorcode",
                           "detail": f"401 呈现异常: {res}"})
        if name == "tasks-current-404" and not (res["api_404_seen"] and res["dom"]):
            drifts.append({"page": "tasks-current", "state": "error404", "dim": "errorcode",
                           "detail": f"404 呈现异常: {res}"})
        if name == "devices-detail-404" and not res["dom"]:
            drifts.append({"page": "devices-detail", "state": "error404", "dim": "errorcode",
                           "detail": f"404 呈现异常: {res}"})
        if name == "tasks-current-errorcode" and not (res["unknown_500"] and res["known_201002"]):
            drifts.append({"page": "tasks-current", "state": "execcode", "dim": "errorcode",
                           "detail": f"exec errorCode 呈现异常: {res}"})
        if name == "obs-messages-notenabled-200" and not (res["api_form"] and res["dom"]):
            drifts.append({"page": "obs-messages", "state": "notenabled200", "dim": "errorcode",
                           "detail": f"未启用 200 形态呈现异常: {res}"})
        if name == "capture-approvals-503" and not (res["api_503_seen"] and res["dom"]):
            drifts.append({"page": "capture-approvals", "state": "error503", "dim": "errorcode",
                           "detail": f"503 呈现异常: {res}"})
    return drifts


def render_md(matrix, probe_out, legends, drifts, tz, run_dir):
    lines = []
    lines.append(f"# WAVE4-Q2 三方一致性矩阵（自动生成 · tz={tz}）\n")
    lines.append("| 页面 | 实例 | normal-API数 | 时间 | ID截断 | 枚举 | 字段API↔SQL | 空态 | 错误码行 |")
    lines.append("|---|---|---|---|---|---|---|---|---|")
    for key, row in matrix.items():
        dims = {"time": [], "id": [], "enum": [], "field": [], "empty": [], "errorcode": []}
        for state, checks in row["dims"].items():
            for c in checks:
                dims[c["dim"]].append(c)
        def dimcell(name):
            cs = dims[name]
            if not cs:
                return "—"
            return "PASS" if all(x.get("ok", True) for x in cs) else "DRIFT"
        err_n = sum(len(x.get("lines", [])) for x in dims["errorcode"])
        lines.append(f"| {key}（{row['zh']}） | {row['base']} | {row['apis']} | "
                     f"{dimcell('time')} | {dimcell('id')} | {dimcell('enum')} | "
                     f"{dimcell('field')} | {dimcell('empty')} | {err_n} 行 |")
    lines.append("\n## 探针（真实错误码呈现）\n")
    for k, v in probe_out.items():
        lines.append(f"- {k}: `{json.dumps(v, ensure_ascii=False)}`")
    lines.append("\n## 登记面（完整长 ID 展示的设计决策，非漂移）\n")
    for key, row in matrix.items():
        for state, checks in row["dims"].items():
            for c in checks:
                for r in c.get("registered", []):
                    lines.append(f"- [{key}/{state}] {r}")
    lines.append(f"\n## 漂移清单（{len(drifts)} 条）\n")
    for i, d in enumerate(drifts, 1):
        lines.append(f"{i}. [{d['dim']}/{d['page']}/{d['state']}] {d['detail']}")
    if not drifts:
        lines.append("（无）")
    text = "\n".join(lines) + "\n"
    (run_dir / "matrix.md").write_text(text, encoding="utf-8")
    return text


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--server-binary", type=Path, required=True)
    parser.add_argument("--scratch-dir", type=Path, required=True)
    parser.add_argument("--tz", type=str, default="Asia/Shanghai")
    parser.add_argument("--replay", type=Path, default=None,
                        help="离线重放：从 capture.json 重算矩阵（不启服务）")
    args = parser.parse_args()

    if args.replay:
        capture = json.loads(args.replay.read_text(encoding="utf-8"))
        tz = capture["tz"]
        run_dir = args.replay.parent
    else:
        binary = args.server_binary.resolve(strict=True)
        run_id = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
        run_dir = args.scratch_dir / "runs" / f"{run_id}-{args.tz.replace('/', '_')}"
        run_dir.mkdir(parents=True, exist_ok=True)
        tz = args.tz
        col = Collector(binary, run_dir, tz)
        col.start_instances()
        try:
            col.collect()
        finally:
            col.stop_instances()
        capture = {"tz": tz, "pages": col.capture["pages"], "probes": col.capture["probes"],
                   "stname": col.capture["stname"], "sql": col.sql}
        (run_dir / "capture.json").write_text(
            json.dumps(capture, ensure_ascii=False, indent=1, default=str), encoding="utf-8")

    matrix, probe_out, legends = diff_matrix(capture, capture["sql"], tz)
    drifts = summarize(matrix, probe_out)
    (run_dir / "matrix.json").write_text(
        json.dumps({"matrix": matrix, "probes": probe_out, "legends": legends,
                    "drifts": drifts}, ensure_ascii=False, indent=1, default=str),
        encoding="utf-8")
    md = render_md(matrix, probe_out, legends, drifts, tz, run_dir)
    print(f"[done] run_dir={run_dir} drifts={len(drifts)}")
    print(md)
    return 0 if not drifts else 1


if __name__ == "__main__":
    sys.exit(main())
