# -*- coding: utf-8 -*-
"""前后端一致性矩阵：20 路由（19+tasks-batches）×六维三方对照
（页面呈现 ↔ admin API 响应 ↔ SQLite 实况）。

WAVE3-R2 增量（扩引擎+加实例，非纯重跑；W6-AUDIT-WAVE3-PLAN F8）：
  - 新路由 tasks-batches（列表+详情双态）与 V2 新面种子：
      batch 行状态投影（closed 读侧推导、根行不回写）/claim 人工对账卡
      （submitting/submission_unknown 保留箱+处置纪律文案）/config 三态
      （desired/persisted/runtime + 显式 reconcile 写回）/token scope·expiry 列
      （tokenScope/expiresMs/已到期徽标）/U02 stale 呈现（hm-stale/el-stale
      保留箱：成功载入→API 中断→保留数据+stalebox）/X11 组合模式实例 X 的
      降级提示文案（int-api scope 定制 400 ISSUE_PARAMS_UNSUPPORTED 横幅）。
  - X11 四模式 API 一致性实例：同一 x11-seed 合成身份链分别以
      M0 legacy / M1 D2 / M2 registry / M3 组合（-enable-combined-d2-registry）
      启动隔离实例，断言各模式 API 行为与 V2-X11-COMPAT-DELIVERY 矩阵一致
      （目录 runtimeAvailable、239/508/514/506 提交、admin 提交、scope 定制、
      registry 面、M3 boot 审计行、guard 拒启、去旗标重启拒绝）。
  - 防复发硬条款（F2 同款）：①--red-proof 对 capture.json 施加登记篡改反向
      重放，逐断言证明可失败（恒真/引号空洞/负例不判别三教训）；②RESULT.json
      统一内嵌 revision/started/finished/exit/binary sha256（W6-R1 F-1 对齐）；
      ③失败轨迹独立命名留档；④两跑稳定=不同 scratch 子目录。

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
  - 输出：matrix.json（机读）+ matrix.md（人读 20 路由矩阵）+ drift 清单；
    退出码 0=无未登记漂移。

注意：本 spec 不注册进 run_admin_regressions.mjs（需要构建好的服务端二进制 +
Playwright + 隔离实例，属浏览器级验收面；Node 侧可重复锁面由
test/admin_consistency_matrix.spec.mjs 承担，fixtures 源于本脚本 capture）。
"""
import argparse
import copy
import hashlib
import json
import os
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
# （capture 为 start/end 双快照并集，中间值合法被覆写——登记而非漂移）；
# submittedMs=batch 行回执证据时间戳（存于 rows_json JSON 文本内非独立整数列，
# 整数并集存在性核不适用；DOM↔API 时间等价核仍生效）
SQL_EXIST_EXEMPT = {"generatedAtMs", "lastUsedMs", "nextAttemptMs", "updatedAtMs", "attempts",
                    "submittedMs"}
# 时间戳字段全集（admin fmtMs 消费面；D2 域无 Ms 后缀）
TS_LEAVES = {"atMs", "observedAt", "receivedAt", "bodyExpires", "approvedAt", "validUntil", "expiresAt"}
# 枚举徽标 class 复用面（非指令状态语义，文案为设计面不入契约核）：
# cron 启用徽标复用 st-succeeded / 配对码过期复用 st-expired / 事件详情徽标复用
# st-execution_unknown（文本为 E 编号）；
# R2 增补：settings 三态 runtimeStatus 徽标复用 st-succeeded（文本=raw status
# applied/pending——W3A B 面锁面）；tasks-batches 批次根状态徽标复用
# st-succeeded/st-queued（文本=根状态域文案：已关闭（全部行终态）/无受理未知行/
# 已提交（含行受理）——batchRootStatusPill/对账卡设计面）
PILL_REUSE_ALLOW = {("tasks-cron", "succeeded"), ("devices-pair", "expired"),
                    ("obs-execlogs", "execution_unknown"),
                    ("settings", "succeeded"), ("tasks-batches", "succeeded"),
                    ("tasks-batches", "queued")}
# 完整长 ID 展示的登记面（W2H 结论#7 的显式例外，设计决策非漂移——逐页理由）：
# robots=登记/绑定需逐字核对身份（页面明示不从其他标识推导，下拉值亦需完整）；
# tasks-current=任务轨迹唯一事实入口，commandId 完整显示+复制是支撑工作流
ID_FULL_DISPLAY_REGISTER = {
    "robots": "登记/绑定身份核对域：逐字精确显示是操作安全前提（含下拉值）",
    "tasks-current": "唯一事实入口详情页：commandId 完整显示+复制按钮的支撑工作流",
    # R2 增补：批次详情=批次唯一事实入口（崩溃对账工作流：审计日志/回执复制
    # batchId → 直达框/工单逐字核对；列表页仍按前8…后4 截断+title）
    "tasks-batches": "批次对账唯一事实入口详情页：batchId 完整显示支撑崩溃对账直达框工作流",
}

# ---------------- WAVE3-R2 增量：V2 新面种子与 X11 四模式实例 ----------------
# batch 行状态投影：BATCH_CLOSED 全行终态 → 列表/详情读侧投影 closed（根行
# 持久 status 仍 submitted，不回写）；BATCH_RECON 含 submitting（claim 先持久
# 未准入）+unsubmitted 两行 → 详情 claim 对账卡「需人工对账 1 行」。
BATCH_CLOSED_ID = "wq2-batch-closed-0000000001"
BATCH_RECON_ID = "wq2-batch-recon-0000000002"
BATCH_CLOSED_CMDS = {"k-ok": "wq2-batch-cmd-ok-0001", "k-fail": "wq2-batch-cmd-fail-01"}
# token scope·expiry 列（T3.9 additive 面）：readonly+未来到期 / robot+已到期
SCOPE_ROBOT_FUTURE = "wq2-scope-robot-future"
SCOPE_ROBOT_PAST = "wq2-scope-robot-past"
SCOPE_RAW_FUTURE = "wq2-synthetic-scoped-raw-token-future"
SCOPE_RAW_PAST = "wq2-synthetic-scoped-raw-token-past"
# X11 四模式（V2-X11-COMPAT-DELIVERY §四矩阵；同 seed=cmd/x11-seed 合成身份链）
X11_DEVICE = "x11-device"
X11_ROBOT = "x11-robot"
X11_OPENAPI_RAW = "x11-openapi-raw-token"
X11_D2_FLAGS = ["-enable-query-retention", "-enable-query-239", "-enable-query-508", "-enable-query-514"]
X11_MODE_FLAGS = {
    "m0": [],
    "m1": list(X11_D2_FLAGS),
    "m2": ["-enable-robot-registry"],
    "m3": X11_D2_FLAGS + ["-enable-robot-registry", "-enable-combined-d2-registry"],
}
# X11 四模式期望矩阵（probe -> 各模式期望；与 V2-X11-COMPAT-DELIVERY [E0]-[E3]/[G] 同源）
X11_EXPECTED = {
    "catalog_239": {"m0": False, "m1": True, "m2": False, "m3": True},
    "catalog_508": {"m0": False, "m1": True, "m2": False, "m3": True},
    "catalog_514": {"m0": False, "m1": True, "m2": False, "m3": True},
    "openapi_506": {"m0": 200, "m1": 200, "m2": 200, "m3": 200},
    "openapi_239": {"m0": (400, "QUERY239_UNAVAILABLE"), "m1": 202, "m2": (400, "QUERY239_UNAVAILABLE"), "m3": 202},
    "openapi_508": {"m0": (400, "QUERY_RESULTS_UNAVAILABLE"), "m1": 200, "m2": (400, "QUERY_RESULTS_UNAVAILABLE"), "m3": 200},
    "openapi_514": {"m0": (400, "QUERY_RESULTS_UNAVAILABLE"), "m1": 200, "m2": (400, "QUERY_RESULTS_UNAVAILABLE"), "m3": 200},
    # DEC-3 / X11-P3（a4f2773）：registry/组合装配下管理台 506 提交转发 OpenAPI
    # 通道——201（channel/归属/凭据面由下方专 probe 断言；_body_skel 不留值）；
    # 转发凭据（scope=robot、短期）提交后即吊销。旧 m2/m3 期望 (400,
    # SUBMIT_REJECTED) 属矩阵陈旧（x11_p3_openapi_forward_test 锁定现行契约），
    # 非生产准入缺陷。
    "admin_submit_506": {"m0": 201, "m1": 201, "m2": 201, "m3": 201},
    "admin_submit_506_channel": {"m0": {"value": None}, "m1": {"value": None},
                                 "m2": {"value": "openapi-forward"}, "m3": {"value": "openapi-forward"}},
    "admin_submit_506_robot": {"m0": {"value": None}, "m1": {"value": None},
                               "m2": {"value": X11_ROBOT}, "m3": {"value": X11_ROBOT}},
    "admin_submit_506_owner": {"m0": {"value": "n/a"}, "m1": {"value": "n/a"},
                               "m2": {"value": f"robot={X11_ROBOT},device={X11_DEVICE}"},
                               "m3": {"value": f"robot={X11_ROBOT},device={X11_DEVICE}"}},
    "admin_submit_506_credential": {"m0": {"value": "n/a"}, "m1": {"value": "n/a"},
                                    "m2": {"value": "revoked=1,active=0,issued=1"},
                                    "m3": {"value": "revoked=1,active=0,issued=1"}},
    "admin_submit_506_v1prefix": {"m0": {"value": "skipped"}, "m1": {"value": "skipped"},
                                  "m2": (409, "OPENAPI_FORWARD_UNSUPPORTED"),
                                  "m3": (409, "OPENAPI_FORWARD_UNSUPPORTED")},
    "admin_scope_issue": {"m0": 201, "m1": 201, "m2": (400, "ISSUE_PARAMS_UNSUPPORTED"), "m3": (400, "ISSUE_PARAMS_UNSUPPORTED")},
    "admin_robots": {"m0": 409, "m1": 409, "m2": 200, "m3": 200},
    "boot_combined_line": {"m0": False, "m1": False, "m2": False, "m3": True},
}
X11_RESTART_EXPECT = {  # 去旗标重启（模式单向性）：(重启 flags, 期望拒绝消息子串)
    "m0": None,
    "m1": ([], "database requires -enable-query-retention"),
    "m2": ([], "database requires -enable-robot-registry"),
    "m3": (["-enable-robot-registry"], "database requires -enable-query-retention"),
}
# token 到期徽标文案「已到期」为 token 语义呈现面（W3A spec C1 已锁
# 「已到期令牌如实标注」）；statusLegend.expired=「超期」是指令状态域文案，
# 徽标 class 复用 st-expired 属设计面登记（同 devices-pair 先例），非漂移。
PILL_REUSE_ALLOW = PILL_REUSE_ALLOW | {("int-api", "expired")}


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


def parse_batch_stname(html: str):
    """batch 行状态契约文案（admin BATCH_STNAME 字面量）：unsubmitted/submitting/
    submission_unknown/created 的行级徽标文案源。"""
    m = re.search(r"var BATCH_STNAME = \{([^}]*)\};", html)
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


def seed_supplement_v2(db_path):
    """WAVE3-R2 V2 新面种子（实例 A 与 X 共用；直接 SQL 与 w2h 同纪律，
    服务端原语读侧消费）。五类面：
      1) batches：全终态批（closed 读侧投影）+受理对账批（submitting 保留 +
         unsubmitted），commands 行带 batch_id/child_key/revision/sort_key；
      2) config_state：guard=pending（3/2/2）、encryption=applied（1/1/1 +
         restart_restored）、event_callbacks 留迁移回填默认（0/0/0 applied）；
      3) api_tokens：readonly+未来到期 / robot+已到期（tokenScope·expiry 列）；
    幂等：INSERT OR IGNORE / UPDATE，可重复调用。"""
    con = sqlite3.connect(str(db_path))
    cur = con.cursor()
    now = int(time.time() * 1000)
    ago = lambda h: now - int(h * 3600 * 1000)  # noqa: E731
    ahead = lambda h: now + int(h * 3600 * 1000)  # noqa: E731

    closed_rows = [
        {"childKey": "k-ok", "target": DEV_A, "type": 203,
         "params": {"titleList": ["合成会话"], "receivedContent": "WQ2 批次行·成功"},
         "receipt": {"commandId": BATCH_CLOSED_CMDS["k-ok"], "state": "created",
                     "submittedMs": ago(1.6)}},
        {"childKey": "k-fail", "target": DEV_A, "type": 203,
         "params": {"titleList": ["合成会话"], "receivedContent": "WQ2 批次行·失败"},
         "receipt": {"commandId": BATCH_CLOSED_CMDS["k-fail"], "state": "created",
                     "submittedMs": ago(1.6)}},
    ]
    recon_rows = [
        {"childKey": "k-claim-1", "target": DEV_A, "type": 203,
         "params": {"titleList": ["合成会话"], "receivedContent": "WQ2 批次行·受理未知"},
         "receipt": {"state": "submitting", "submittedMs": ago(0.5)}},
        {"childKey": "k-unsub-1", "target": DEV_B, "type": 503, "params": {}},
    ]
    for bid, note, rows, status in (
            (BATCH_CLOSED_ID, "WQ2 批次·全终态投影", closed_rows, "submitted"),
            (BATCH_RECON_ID, "WQ2 批次·受理对账", recon_rows, "submitted")):
        cur.execute("INSERT OR IGNORE INTO batches(batch_id, tenant, actor, note, rows_json,"
                    " row_count, status, created_ms) VALUES(?,?,?,?,?,?,?,?)",
                    (bid, "", "wq2-synthetic-actor", note,
                     json.dumps(rows, ensure_ascii=False), len(rows), status, ago(2)))
    # 全终态批的受理行（k-fail 带 outbox errorCode=500 失败证据）
    for child, cid, state in (("k-ok", BATCH_CLOSED_CMDS["k-ok"], "succeeded"),
                              ("k-fail", BATCH_CLOSED_CMDS["k-fail"], "failed")):
        cur.execute("INSERT OR IGNORE INTO commands(command_id, target, command_type, payload,"
                    " state, epoch, seq, event_id, risk_class, dry_run, created_at,"
                    " dispatched_at, ack_deadline, terminal_at, terminal_state, batch_id,"
                    " child_key, revision, sort_key) VALUES(?,?,?,?,?,0,0,'','L0',0,?,?,NULL,?,?,"
                    "?,?,1,1)",
                    (cid, DEV_A, 203,
                     '{"type":203,"titleList":["合成会话"],"receivedContent":"WQ2 批次行"}',
                     state, ago(1.7), ago(1.6), ago(1.5), state,
                     BATCH_CLOSED_ID, child))
        cur.execute("INSERT OR IGNORE INTO command_robot_owner_candidate(command_id, robot_id,"
                    " tenant, device_id) VALUES(?,?,?,?)",
                    (cid, DEV_A.replace("device", "robot"), "default", DEV_A))
    cur.execute("INSERT OR IGNORE INTO outbox(command_id, kind, payload, attempts, next_attempt,"
                " status, last_error, created_at, updated_at, http_status) VALUES(?,?,?,?,?,?,?,?,?,?)",
                (BATCH_CLOSED_CMDS["k-fail"], "exec_result",
                 json.dumps({"commandId": BATCH_CLOSED_CMDS["k-fail"], "state": "failed",
                             "errorCode": 500}, ensure_ascii=False),
                 1, ago(1), "dead", "wq2 synthetic batch delivery failure", ago(1.5), ago(1), 0))

    # config 三态：guard pending / encryption applied / event_callbacks 默认
    cur.execute("UPDATE config_state SET desired_version=3, persisted_version=2,"
                " persisted_ms=?, runtime_version=2, runtime_status='pending',"
                " last_applied_ms=?, restart_restored=1, updated_ms=? WHERE domain='guard'",
                (ago(3), ago(3), ago(3)))
    cur.execute("UPDATE config_state SET desired_version=1, persisted_version=1,"
                " persisted_ms=?, runtime_version=1, runtime_status='applied',"
                " last_applied_ms=?, restart_restored=1, updated_ms=? WHERE domain='encryption'",
                (ago(26), ago(26), ago(26)))

    # token scope·expiry 列（robot_id 唯一 → tokens 行定位无歧义）
    cur.execute("INSERT OR IGNORE INTO api_tokens(token_hash, robot_id, tenant, status,"
                " created_ms, last_used_ms, scope, expires_ms) VALUES(?,?,?,?,?,?,?,?)",
                (hashlib.sha256(SCOPE_RAW_FUTURE.encode()).hexdigest(), SCOPE_ROBOT_FUTURE,
                 "default", "active", ago(48), ago(1), "readonly", ahead(24 * 30)))
    cur.execute("INSERT OR IGNORE INTO api_tokens(token_hash, robot_id, tenant, status,"
                " created_ms, last_used_ms, scope, expires_ms) VALUES(?,?,?,?,?,?,?,?)",
                (hashlib.sha256(SCOPE_RAW_PAST.encode()).hexdigest(), SCOPE_ROBOT_PAST,
                 "default", "active", ago(24 * 40), 0, "robot", ago(24 * 5)))
    con.commit()
    con.close()


# R2 新增路由（19+tasks-batches=20）：normal/empty 标记 + 详情双态
# （detail-recon=claim 对账卡面；detail-closed=closed 投影面）。
WQ2_PAGES = [
    dict(key="tasks-batches", route="/tasks-batches", zh="批量执行",
         main="#bt-list-body",
         normal=["已关闭（全部行终态）", "WQ2 批次·全终态投影"],
         empty=["尚无批次"],
         extra_states={
             "detail-recon": dict(main="#bt-det-body",
                                  route="/tasks-batches?id=" + BATCH_RECON_ID,
                                  markers=["需人工对账 1 行", "提交中（门内）", "未提交（草稿）"]),
             "detail-closed": dict(main="#bt-det-body",
                                   route="/tasks-batches?id=" + BATCH_CLOSED_ID,
                                   markers=["已关闭（全部行终态）"]),
         }),
]
ALL_PAGES = PAGES + WQ2_PAGES  # noqa: F841（diff 引擎空态 spec 查找用）


def _no_env():
    return {k: v for k, v in os.environ.items() if not k.upper().startswith(("WT_", "WORKTOOL"))}


def issue_admin_token_with_flags(binary, db, run_dir, flags):
    """带部署模式旗标的一次性 -issue-admin-token（模式激活+铸管理令牌同一 boot
    路径；X11 单向标记要求签发与监听同旗标——v2 证据脚本同款）。"""
    r = subprocess.run([str(binary), "-db", str(db)] + list(flags) + ["-issue-admin-token"],
                       cwd=str(run_dir), env=_no_env(), capture_output=True, text=True,
                       encoding="utf-8", creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    if r.returncode:
        raise RuntimeError("token issuance failed (flags=" + " ".join(flags) + "): "
                           + (r.stderr or r.stdout)[-400:])
    return next(line.split("=", 1)[1] for line in r.stdout.splitlines()
                if line.startswith("ADMIN_TOKEN="))


def http_json(method, url, token=None, body=None, headers=None):
    """X11 探针用 HTTP（4xx/5xx 是被测预期响应，不抛异常）。"""
    from urllib.error import HTTPError
    req = Request(url, method=method, data=json.dumps(body).encode() if body is not None else None)
    if token:
        req.add_header("Authorization", "Bearer " + token)
    if body is not None:
        req.add_header("Content-Type", "application/json")
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    try:
        with urlopen(req, timeout=20) as resp:
            raw = resp.read()
    except HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode("utf-8"))
        except Exception:
            return e.code, None
    except OSError as e:
        return 0, str(e)
    try:
        return resp.status, json.loads(raw.decode("utf-8"))
    except Exception:
        return resp.status, raw.decode("utf-8", "replace")[:400]


def _body_skel(body):
    """探针响应骨架（capture.json 体积纪律：错误码+消息前 200 字符）。"""
    if isinstance(body, dict):
        return {"error": body.get("error") or body.get("code"),
                "message": str(body.get("message", ""))[:200],
                "keys": sorted(body.keys())[:12]}
    return {"text": str(body)[:200]}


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


# R2 新面交互覆盖：
def _cfg_reconcile_interact(pg):
    """settings 页 guard 域显式收敛（desired 3 > persisted 2 → pending 徽标 +
    收敛按钮）：点击域按钮 → 确认弹层（#modal-ok，防误触设计）→ POST reconcile，
    捕获响应与收敛后三态重绘。"""
    pg.click("[data-cfgr='guard']")
    pg.wait_for_selector("#modal-ok", timeout=8000)
    pg.click("#modal-ok")
    pg.wait_for_timeout(900)


def _x11_scope_issue_interact(pg):
    """实例 X（组合模式）int-api：显式 scope=readonly 签发 → 服务端 400
    ISSUE_PARAMS_UNSUPPORTED（组合面降级）→ api() 横幅呈现错误码+服务端原文。"""
    pg.fill("#tk-robot", ROBOT_REG)
    pg.select_option("#tk-scope", "readonly")
    pg.click("#tk-issue")
    pg.wait_for_timeout(900)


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
        for name in ("seeded.db", "empty.db", "d2.db", "x-combined.db"):
            for suffix in ("", "-wal", "-shm"):
                p = Path(str(d / name) + suffix)
                if p.exists():
                    p.unlink()
        db_a, db_c, db_b = d / "seeded.db", d / "empty.db", d / "d2.db"
        db_x = d / "x-combined.db"
        self.tok_a = run_token(self.binary, db_a, "-issue-admin-token", self.run_dir)
        self.appr_a = run_token(self.binary, db_a, "-issue-approver-token", self.run_dir)
        self.tok_c = run_token(self.binary, db_c, "-issue-admin-token", self.run_dir)
        self.tok_b = run_token(self.binary, db_b, "-issue-admin-token", self.run_dir)
        seed_main(db_a)
        seed_supplement(db_a)
        seed_supplement_v2(db_a)
        admin_ui = str(REPO / "admin")
        reg_flags = ["-admin-ui", admin_ui, "-enable-robot-registry"]
        d2_flags = ["-admin-ui", admin_ui, "-enable-query-retention", "-enable-message-observations",
                    "-message-observation-policy", "incoming-text-snapshot-24h-v1",
                    "-callback-secret", "wq2-synthetic-callback-secret"]
        # 实例 X：X11 组合模式（M3；D2×registry×combined 三旗标）——X11 降级
        # 提示文案的浏览器呈现面（管理台 scope 定制 400 ISSUE_PARAMS_UNSUPPORTED）。
        x_flags = X11_MODE_FLAGS["m3"]
        self.tok_x = issue_admin_token_with_flags(self.binary, db_x, self.run_dir, x_flags)
        seed_main(db_x)
        seed_supplement(db_x)
        seed_supplement_v2(db_x)
        x_server_flags = ["-admin-ui", admin_ui] + x_flags
        port_a, port_c, port_b, port_x = free_port(), free_port(), free_port(), free_port()
        self.proc_a, _, self.log_a = start_server(self.binary, db_a, port_a, self.run_dir,
                                                  self.logs / "server-seeded.log", reg_flags)
        self.proc_c, _, self.log_c = start_server(self.binary, db_c, port_c, self.run_dir,
                                                  self.logs / "server-empty.log", reg_flags)
        self.proc_b, _, self.log_b = start_server(self.binary, db_b, port_b, self.run_dir,
                                                  self.logs / "server-d2-first.log", d2_flags)
        self.proc_x, _, self.log_x = start_server(self.binary, db_x, port_x, self.run_dir,
                                                  self.logs / "server-x-combined.log", x_server_flags)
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
                      "B": f"http://127.0.0.1:{port_b}", "X": f"http://127.0.0.1:{port_x}"}
        self.dbs = {"A": db_a, "C": db_c, "B": db_b, "X": db_x}
        self.tokens = {"A": self.tok_a, "C": self.tok_c, "B": self.tok_b, "X": self.tok_x}
        for k in ("A", "B", "C", "X"):
            wait_ready(self.bases[k], {"A": self.proc_a, "B": self.proc_b,
                                       "C": self.proc_c, "X": self.proc_x}[k], timeout=40)
        self.x_log_text = (self.logs / "server-x-combined.log").read_text(encoding="utf-8",
                                                                          errors="replace")
        self.sql_start = {k: dump_sql(v) for k, v in self.dbs.items()}

    def stop_instances(self):
        for attr in ("proc_a", "proc_b", "proc_c", "proc_x"):
            proc = getattr(self, attr, None)
            if proc is not None and proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    proc.kill()
        for attr in ("log_a", "log_b", "log_c", "log_x"):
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
        self.capture["batchStname"] = parse_batch_stname(
            ADMIN_HTML.read_text(encoding="utf-8"))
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
            # ---- R2 新增路由（tasks-batches：列表 normal/empty + 详情双态） ----
            for spec in WQ2_PAGES:
                entries = {}
                got = self.open_page(browser, self.bases["A"], self.tokens["A"],
                                     spec["route"], spec["main"], spec["normal"])
                got["inst"] = "A"
                entries["normal"] = got
                got = self.open_page(browser, self.bases["C"], self.tokens["C"],
                                     spec["route"], spec["main"], spec["empty"])
                got["inst"] = "C"
                entries["empty"] = got
                for sname, extra in spec.get("extra_states", {}).items():
                    got = self.open_page(browser, self.bases["A"], self.tokens["A"],
                                         extra["route"], extra.get("main", spec["main"]),
                                         extra["markers"])
                    got["inst"] = "A"
                    entries[sname] = got
                self.capture["pages"][spec["key"]] = {
                    "zh": spec["zh"], "base": "A", "route": spec["route"],
                    "states": entries,
                }
                print(f"[collect] {spec['key']} states={sorted(entries)} apis="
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
            # ---- R2 新面探针 ----
            # config reconcile：guard 域（desired 3 > persisted 2）显式收敛——
            # 响应 200+版本对齐 + SQL 写回（config_state 持久化推进）由 diff 核
            probes["cfg-reconcile"] = self.open_page(
                browser, self.bases["A"], self.tok_a, "/settings", "#sv-l2",
                ["pending"], interact=_cfg_reconcile_interact)
            # U02 stale 保留箱（hm-stale/el-stale）：成功载入→中断 admin API→
            # 重渲染/刷新→保留最近成功数据+stalebox（不清成错误行/—）
            probes["u02-stale-home"] = self.stale_probe(
                browser, self.bases["A"], self.tok_a, "/home", "#hm-recent",
                revisit_via="/audit",
                ready_js="() => /^\\d+$/.test((document.getElementById('hm-devtotal')||{}).innerText || '')",
                retained=[("hm-devtotal", "2"), ("hm-dev", "0")],
                stale_markers=["数据可能已过期", "已保留最近一次成功数据"])
            probes["u02-stale-execlogs"] = self.stale_probe(
                browser, self.bases["A"], self.tok_a, "/obs-execlogs", "#el-body",
                refresh_selector="#el-refresh",
                ready_js="() => /共 \\d+ 条记录/.test((document.getElementById('el-count')||{}).innerText || '')",
                retained=[("el-count", "条记录")],
                stale_markers=["数据可能已过期", "已保留最近一次成功列表"])
            # X11 组合模式降级提示文案（实例 X=int-api scope 定制 400 明示拒绝；
            # 管理台指令提交降级同走 api() 横幅机制，API 行为由四模式矩阵锁定）
            probes["x11-degrade-scope"] = self.open_page(
                browser, self.bases["X"], self.tok_x, "/int-api", "#tk-body",
                ["w2h-synthetic-robot"], interact=_x11_scope_issue_interact)
            self.capture["probes"] = {k: v for k, v in probes.items()}
            browser.close()
        self.sql_end = {k: dump_sql(v) for k, v in self.dbs.items()}
        self.sql = {"start": self.sql_start, "end": self.sql_end}
        # X11 四模式 API 一致性实例（隔离 HTTP 探针，无浏览器）
        self.capture["x11"] = self.run_x11_fourmode()

    def stale_probe(self, browser, base, token, route, main_selector,
                    revisit_via=None, refresh_selector=None, retained=(), stale_markers=(),
                    ready_js=None):
        """U02 过期响应呈现探针：先成功载入（缓存/数据行在位），再中断
        /api/v1/admin/**（Playwright abort=真实网络失败），触发重渲染或刷新，
        断言保留箱（stalebox）+ 保留数据（不清成错误行）。"""
        ctx = browser.new_context(viewport={"width": self.width, "height": 1000},
                                  timezone_id=self.tz_id)
        ctx.route("**/*", lambda route_: route_.continue_()
                  if route_.request.url.startswith(base) else route_.abort())
        page = ctx.new_page()
        page.goto(base + "/admin/#token=" + quote(token, safe=""))
        page.wait_for_function("!location.hash.includes('token=')", timeout=15000)
        page.goto(base + "/admin/#" + route)
        page.wait_for_selector(main_selector, state="attached", timeout=15000)
        if ready_js:
            try:
                page.wait_for_function(ready_js, timeout=15000)
            except Exception:
                pass  # 未就绪也继续（如实采集，断言面在 diff 引擎）
        page.wait_for_timeout(600)
        # 中断 admin API（其余请求照常）
        ctx.route("**/api/v1/admin/**", lambda route_: route_.abort())
        if revisit_via is not None:
            # 工作台：经他页往返触发重渲染（HOME_LAST 模块级缓存回放）
            page.goto(base + "/admin/#" + revisit_via.lstrip("/"))
            page.wait_for_timeout(400)
            page.goto(base + "/admin/#" + route.lstrip("/"))
        elif refresh_selector:
            page.click(refresh_selector)
        page.wait_for_selector(".stalebox", timeout=10000)
        page.wait_for_timeout(400)
        dom = page.evaluate(EXTRACT_JS)
        retained_got = page.evaluate(
            """(pairs) => pairs.map(([id, needle]) => [id, needle,
                 String((document.getElementById(id) || {}).innerText || '')])
            """, [list(p) for p in retained])
        ctx.close()
        return {"dom": dom, "retained": retained_got, "stale_markers": stale_markers,
                "route": route}

    # ---- X11 四模式 API 一致性实例（M0/M1/M2/M3 同 seed；HTTP 探针） ----
    def run_x11_fourmode(self):
        build_dir = self.run_dir / "build"
        build_dir.mkdir(exist_ok=True)
        seed_bin = build_dir / ("x11-seed.exe" if os.name == "nt" else "x11-seed")
        if not seed_bin.exists():
            r = subprocess.run(["go", "build", "-C", str(REPO / "server"), "-o",
                                str(seed_bin), "./cmd/x11-seed"],
                               capture_output=True, text=True, encoding="utf-8", timeout=600)
            if r.returncode != 0 or not seed_bin.exists():
                raise RuntimeError("x11-seed build failed: " + (r.stderr or "")[-400:])
        out = {"modes": {}, "guard": None, "seedTool": str(seed_bin)}
        for mode in ("m0", "m1", "m2", "m3"):
            db = self.dbdir / f"x11-{mode}.db"
            for suffix in ("", "-wal", "-shm"):
                p = Path(str(db) + suffix)
                if p.exists():
                    p.unlink()
            r = subprocess.run([str(seed_bin), "-db", str(db), "-mode", mode],
                               capture_output=True, text=True, encoding="utf-8",
                               creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            if r.returncode:
                raise RuntimeError(f"x11-seed {mode} failed: {r.stderr}")
            flags = X11_MODE_FLAGS[mode]
            admin = issue_admin_token_with_flags(self.binary, db, self.run_dir, flags)
            port = free_port()
            log_path = self.logs / f"server-x11-{mode}.log"
            proc, _, log = start_server(self.binary, db, port, self.run_dir, log_path,
                                        ["-admin-ui", str(REPO / "admin")] + flags)
            try:
                base = f"http://127.0.0.1:{port}"
                wait_ready(base, proc, timeout=40)
                log_text = log_path.read_text(encoding="utf-8", errors="replace")
                probes = {}
                st, body = http_json("GET", base + "/api/v1/admin/catalog", admin)
                runtime = {}
                if isinstance(body, dict):
                    for c in body.get("commands", []):
                        if isinstance(c, dict) and c.get("type") in (239, 508, 514):
                            runtime[int(c["type"])] = c.get("runtimeAvailable")
                for t in (239, 508, 514):
                    probes[f"catalog_{t}"] = runtime.get(t)
                for t in (506, 239, 508, 514):
                    st, body = http_json(
                        "POST", base + f"/openapi/v1/robots/{X11_ROBOT}/commands",
                        X11_OPENAPI_RAW, {"type": t},
                        {"Idempotency-Key": f"wq2r2-{mode}-{t}"})
                    probes[f"openapi_{t}"] = {"status": st, "body": _body_skel(body)}
                st, body = http_json("POST", base + "/api/v1/admin/commands", admin,
                                     {"target": X11_DEVICE, "type": 506, "params": {}})
                probes["admin_submit_506"] = {"status": st, "body": _body_skel(body)}
                fwd = body if isinstance(body, dict) else {}
                probes["admin_submit_506_channel"] = {"value": fwd.get("channel")}
                probes["admin_submit_506_robot"] = {"value": fwd.get("forwardRobotId")}
                submit_command_id = fwd.get("commandId") or ""
                # v1: 前缀目标失败路径（registry/组合装配结构性 409）：验证真实
                # 错误状态而非篡改注入——409 后凭据铸造计数不变（见 DB 读回）。
                if mode in ("m2", "m3"):
                    st, body = http_json("POST", base + "/api/v1/admin/commands", admin,
                                         {"target": f"v1:{X11_ROBOT}", "type": 506, "params": {}})
                    probes["admin_submit_506_v1prefix"] = {"status": st, "body": _body_skel(body)}
                else:
                    probes["admin_submit_506_v1prefix"] = {"value": "skipped"}
                st, body = http_json("POST", base + f"/api/v1/admin/robots/{X11_ROBOT}/openapi-tokens",
                                     admin, {"scope": "readonly"})
                probes["admin_scope_issue"] = {"status": st, "body": _body_skel(body)}
                st, body = http_json("GET", base + "/api/v1/admin/robots", admin)
                probes["admin_robots"] = {"status": st}
                probes["boot_combined_line"] = "X11 combined mode active" in log_text
            finally:
                if proc.poll() is None:
                    proc.terminate()
                    try:
                        proc.wait(timeout=15)
                    except subprocess.TimeoutExpired:
                        proc.kill()
                log.close()
            # X11-P3 转发契约的持久面（server 停止后同库只读读回）：owner 归属
            # 快照与转发凭据生命周期；v1: 失败路径零铸造由 issued=1（仅成功
            # 那次）一并锁定——不只验证响应状态码。参数化查询，只读连接。
            if mode in ("m2", "m3"):
                ro = sqlite3.connect(f"file:{db}?mode=ro", uri=True)
                try:
                    row = ro.execute(
                        "SELECT robot_id, device_id FROM command_robot_owner_candidate"
                        " WHERE command_id=?", (submit_command_id,)).fetchone()
                    probes["admin_submit_506_owner"] = {
                        "value": f"robot={row[0]},device={row[1]}" if row else "missing"}
                    issued = ro.execute(
                        "SELECT COUNT(*) FROM audit_log WHERE"
                        " kind='admin_openapi_forward_token_issued' AND subject=?",
                        (X11_ROBOT,)).fetchone()[0]
                    revoked = ro.execute(
                        "SELECT COUNT(*) FROM api_tokens WHERE robot_id=? AND"
                        " status='revoked' AND scope='robot' AND expires_ms>0",
                        (X11_ROBOT,)).fetchone()[0]
                    active = ro.execute(
                        "SELECT COUNT(*) FROM api_tokens WHERE robot_id=? AND"
                        " status='active' AND scope='robot' AND expires_ms>0",
                        (X11_ROBOT,)).fetchone()[0]
                    probes["admin_submit_506_credential"] = {
                        "value": f"revoked={revoked},active={active},issued={issued}"}
                finally:
                    ro.close()
            else:
                probes["admin_submit_506_owner"] = {"value": "n/a"}
                probes["admin_submit_506_credential"] = {"value": "n/a"}
            restart = None
            exp = X11_RESTART_EXPECT[mode]
            if exp is not None:
                rflags, expect_msg = exp
                r = subprocess.run([str(self.binary), "-db", str(db)] + rflags
                                   + ["-issue-admin-token"], cwd=str(self.run_dir),
                                   env=_no_env(), capture_output=True, text=True,
                                   encoding="utf-8",
                                   creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
                combined = (r.stdout or "") + (r.stderr or "")
                restart = {"flags": rflags, "returncode": r.returncode,
                           "refused": r.returncode != 0 and expect_msg in combined,
                           "expect_msg": expect_msg,
                           "message": next((ln for ln in combined.splitlines()
                                            if expect_msg.split(";")[0] in ln), "")[:200]}
            out["modes"][mode] = {"flags": flags, "probes": probes, "restart": restart}
            print(f"[x11] {mode} probes={len(probes)} restart_refused="
                  f"{None if restart is None else restart['refused']}", flush=True)
        # guard：D2×registry 未声明组合 → 启动即拒（guard 原文）
        gdb = self.dbdir / "x11-guard.db"
        for suffix in ("", "-wal", "-shm"):
            p = Path(str(gdb) + suffix)
            if p.exists():
                p.unlink()
        r = subprocess.run([str(seed_bin), "-db", str(gdb), "-mode", "m1"],
                           capture_output=True, text=True, encoding="utf-8",
                           creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        if r.returncode:
            raise RuntimeError("x11-seed guard failed: " + r.stderr)
        r = subprocess.run([str(self.binary), "-enable-query-retention",
                            "-enable-robot-registry", "-db", str(gdb),
                            "-issue-admin-token"], cwd=str(self.run_dir), env=_no_env(),
                           capture_output=True, text=True, encoding="utf-8",
                           creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        combined = (r.stdout or "") + (r.stderr or "")
        guard_msg = ("ordinary D2 retention cannot yet be combined with "
                     "immutable robot registry")
        out["guard"] = {"returncode": r.returncode,
                        "refused": r.returncode != 0 and guard_msg in combined,
                        "message": next((ln for ln in combined.splitlines()
                                         if "combined" in ln), "")[:200]}
        print(f"[x11] guard refused={out['guard']['refused']}", flush=True)
        return out


# ---------------- 三方 diff 引擎（离线可重放） ----------------
def _find_api(apis, path_sub):
    """按路径子串取最后一次匹配的 API 响应（最新）。"""
    out = None
    for a in apis:
        if path_sub in a["path"]:
            out = a
    return out


def _find_api_exact(apis, path):
    """按去 query 的精确路径取最后一次匹配（settings 有 /settings/breaker 等
    子路径，子串匹配会错抓 query-retention 响应）。"""
    out = None
    for a in apis:
        if a["path"].split("?")[0] == path:
            out = a
    return out


def _sql_rows(u, table):
    return u.get(table, [])


def newface_checks(key, state_name, state, u, batch_stname):
    """WAVE3-R2 V2 新面三方核（batch 投影/claim 卡/config 三态/token 列）。
    返回 [check]（dim=newface；face 细分漂移归因）。u=该状态实例的 SQL 并集。"""
    checks = []
    if key == "tasks-batches":
        bad_root, bad_proj, bad_dom = [], [], []
        batches_sql = {str(r.get("batch_id")): r for r in _sql_rows(u, "batches")}
        cmds_sql = [r for r in _sql_rows(u, "commands") if r.get("batch_id")]
        if state_name == "normal":
            api = _find_api(state["apis"], "/api/v1/admin/batches")
            items = (api or {}).get("body", {}).get("batches") if isinstance((api or {}).get("body"), dict) else None
            if not isinstance(items, list):
                bad_root.append("未捕获 GET /api/v1/admin/batches 列表响应")
                items = []
            for it in items:
                if not isinstance(it, dict):
                    continue
                row = batches_sql.get(str(it.get("batchId")))
                if row is None:
                    bad_root.append(f"列表批 {it.get('batchId')} 在 SQL batches 无对应行")
                    continue
                for f, col in (("batchId", "batch_id"), ("note", "note"),
                               ("rowCount", "row_count"), ("createdAtMs", "created_ms")):
                    if f in it and it[f] != row.get(col):
                        bad_root.append(f"批 {it.get('batchId')}.{f}: API={it[f]!r} ≠ SQL {col}={row.get(col)!r}")
            closed = next((it for it in items if isinstance(it, dict)
                           and it.get("batchId") == BATCH_CLOSED_ID), None)
            if closed is None:
                bad_proj.append(f"列表未见种子批 {BATCH_CLOSED_ID}")
            else:
                if closed.get("status") != "closed":
                    bad_proj.append(f"全终态批列表投影 status={closed.get('status')!r} ≠ closed")
                root = batches_sql.get(BATCH_CLOSED_ID, {})
                if root.get("status") == "closed":
                    bad_proj.append("closed 被写回根行（读侧投影纪律：根行持久值仅 open|submitted）")
                elif root.get("status") != "submitted":
                    bad_proj.append(f"根行持久 status={root.get('status')!r} ≠ submitted（种子漂移）")
            if "已关闭（全部行终态）" not in state["dom"]["rawText"]:
                bad_dom.append("列表未见「已关闭（全部行终态）」根状态徽标文案")
        elif state_name in ("detail-recon", "detail-closed"):
            api = _find_api(state["apis"], "/api/v1/admin/batches/")
            body = api.get("body") if isinstance(api, dict) and isinstance(api.get("body"), dict) else {}
            bid = body.get("batchId")
            rows = body.get("rows") if isinstance(body.get("rows"), list) else []
            by_child = {r.get("childKey"): r for r in rows if isinstance(r, dict)}
            root = batches_sql.get(str(bid), {})
            if state_name == "detail-closed":
                # closed 读侧投影：详情 status=closed，根行持久值不回写
                if body.get("status") != "closed":
                    bad_proj.append(f"详情投影 status={body.get('status')!r} ≠ closed（批 {bid}）")
                if root.get("status") == "closed":
                    bad_proj.append("closed 被写回根行（详情同源推导也不得写回）")
                want = {"k-ok": "succeeded", "k-fail": "failed"}
                for child, st in want.items():
                    if by_child.get(child, {}).get("state") != st:
                        bad_proj.append(f"行 {child} 现行态 {by_child.get(child, {}).get('state')!r} ≠ {st}")
                if by_child.get("k-fail", {}).get("errorCode") != 500:
                    bad_proj.append(f"k-fail 失败证据 errorCode={by_child.get('k-fail', {}).get('errorCode')!r} ≠ 500（outbox 投影）")
                if "errorCode 500" not in state["dom"]["rawText"]:
                    bad_dom.append("详情未见「errorCode 500」失败证据呈现")
                if not any(r.get("child_key") == "k-ok" and r.get("state") == "succeeded" for r in cmds_sql):
                    bad_proj.append("SQL commands 缺 k-ok 终态行（种子/投影断链）")
            else:  # detail-recon：非全终态批 → 根状态保持 submitted（不虚报 closed）
                if body.get("status") != "submitted":
                    bad_proj.append(f"受理对账批投影 status={body.get('status')!r} ≠ submitted（未知行未终态不得 closed）")
                if root.get("status") != "submitted":
                    bad_proj.append(f"受理对账批根行 status={root.get('status')!r} ≠ submitted")
                if by_child.get("k-claim-1", {}).get("state") != "submitting":
                    bad_proj.append(f"k-claim-1 现行态 {by_child.get('k-claim-1', {}).get('state')!r} ≠ submitting（回执投影）")
                if by_child.get("k-unsub-1", {}).get("state") != "unsubmitted":
                    bad_proj.append(f"k-unsub-1 现行态 {by_child.get('k-unsub-1', {}).get('state')!r} ≠ unsubmitted")
                s = body.get("summary") or {}
                if s.get("unknown") != 1 or s.get("unsubmitted") != 1:
                    bad_proj.append(f"摘要计数 unknown={s.get('unknown')!r} unsubmitted={s.get('unsubmitted')!r} ≠ 1/1")
                if any(str(r.get("batch_id")) == BATCH_RECON_ID for r in cmds_sql):
                    bad_proj.append("受理未知批出现 commands 行（claim 未准入不得有受理行）")
                dom = state["dom"]["rawText"]
                if "需人工对账 1 行" not in dom:
                    bad_dom.append("claim 对账卡未见「需人工对账 1 行」徽标")
                for copy_ in ("本页不会自动重新 Submit", "新 childKey"):
                    if copy_ not in dom:
                        bad_dom.append(f"claim 处置纪律文案缺失：「{copy_}」")
                for st, label in (("submitting", batch_stname.get("submitting")),
                                  ("unsubmitted", batch_stname.get("unsubmitted"))):
                    if label and label not in dom:
                        bad_dom.append(f"行状态徽标文案缺失/漂移：{st} 应为「{label}」（BATCH_STNAME 契约）")
        checks.append({"dim": "newface", "face": "batch", "state": state_name,
                        "bad": bad_root + bad_proj + bad_dom,
                        "ok": not (bad_root or bad_proj or bad_dom)})
    if key == "settings" and state_name == "normal":
        bad = []
        api = _find_api_exact(state["apis"], "/api/v1/admin/settings")
        body = api.get("body") if isinstance(api, dict) and isinstance(api.get("body"), dict) else {}
        cfg_rows = _sql_rows(u, "config_state")
        for dom_key, domain in (("guard", "guard"), ("encryption", "encryption"),
                                ("eventCallbacks", "event_callbacks")):
            blk = ((body.get(dom_key) or {}).get("configState") or {})
            vers = blk.get("versions") or {}
            rows = [r for r in cfg_rows if r.get("domain") == domain]
            if not rows:
                bad.append(f"SQL config_state 无 {domain} 行")
                continue
            def row_matches(r):
                return (r.get("desired_version") == vers.get("desired")
                        and r.get("persisted_version") == vers.get("persisted")
                        and r.get("runtime_version") == vers.get("runtime")
                        and r.get("runtime_status") == blk.get("runtimeStatus")
                        and (blk.get("lastAppliedMs") in (None, r.get("last_applied_ms")))
                        and bool(r.get("restart_restored")) == bool(blk.get("restartRestored")))
            if not any(row_matches(r) for r in rows):
                r0 = rows[0]
                bad.append(f"{domain} 三态 API(desired={vers.get('desired')},persisted={vers.get('persisted')},"
                           f"runtime={vers.get('runtime')},status={blk.get('runtimeStatus')!r}) "
                           f"≠ SQL({r0.get('desired_version')},{r0.get('persisted_version')},"
                           f"{r0.get('runtime_version')},{r0.get('runtime_status')!r})")
        dom = state["dom"]["rawText"]
        if "pending" not in dom:
            bad.append("三态卡未见 pending 徽标（guard desired>persisted 应显 pending）")
        if "是（启动已重放）" not in dom:
            bad.append("三态卡未见「是（启动已重放）」重启恢复列呈现")
        checks.append({"dim": "newface", "face": "cfg", "state": state_name,
                        "bad": bad, "ok": not bad})
    if key == "int-api" and state_name == "normal":
        bad = []
        api = _find_api_exact(state["apis"], "/api/v1/admin/tokens")
        body = api.get("body") if isinstance(api, dict) and isinstance(api.get("body"), dict) else {}
        toks = body.get("tokens") if isinstance(body.get("tokens"), list) else []
        sql_toks = {str(r.get("robot_id")): r for r in _sql_rows(u, "api_tokens")}
        for robot, want_scope, has_exp in ((SCOPE_ROBOT_FUTURE, "readonly", True),
                                           (SCOPE_ROBOT_PAST, "robot", True)):
            it = next((t for t in toks if isinstance(t, dict) and t.get("robotId") == robot), None)
            row = sql_toks.get(robot)
            if it is None or row is None:
                bad.append(f"tokens 面未见种子令牌 {robot}（API={'有' if it else '无'} SQL={'有' if row else '无'}）")
                continue
            if it.get("tokenScope") != (row.get("scope") or "robot"):
                bad.append(f"{robot}.tokenScope: API={it.get('tokenScope')!r} ≠ SQL scope={row.get('scope')!r}")
            exp_sql = row.get("expires_ms") or 0
            exp_api = it.get("expiresMs") or 0
            if bool(exp_sql) != bool(exp_api) or (exp_sql and exp_api != exp_sql):
                bad.append(f"{robot}.expiresMs: API={it.get('expiresMs')!r} ≠ SQL expires_ms={row.get('expires_ms')!r}")
            if not has_exp and ("expiresMs" in it):
                bad.append(f"{robot} 不应有 expiresMs 投影")
        dom = state["dom"]["rawText"]
        for marker, why in (("readonly", "tokenScope 列 readonly 呈现"),
                            ("已到期", "已到期徽标呈现（登记设计面文案）"),
                            ("有效期至", "有效期列头呈现")):
            if marker not in dom:
                bad.append(f"DOM 缺 {why}")
        checks.append({"dim": "newface", "face": "token", "state": state_name,
                        "bad": bad, "ok": not bad})
    return checks


def x11_fourmode_probe_out(x11):
    """X11 四模式 API 一致性：实测 probes vs V2-X11 期望矩阵 + guard/重启拒绝。"""
    out = {"matrix": {}, "mismatches": []}
    modes = (x11 or {}).get("modes", {})
    for probe, expect_by_mode in X11_EXPECTED.items():
        out["matrix"][probe] = {}
        for mode in ("m0", "m1", "m2", "m3"):
            got = modes.get(mode, {}).get("probes", {}).get(probe)
            exp = expect_by_mode[mode]
            if isinstance(got, dict) and "status" in got:
                ok_ = got["status"] == exp[0] if isinstance(exp, tuple) else got["status"] == exp
                if ok_ and isinstance(exp, tuple):
                    text = json.dumps(got.get("body") or {}, ensure_ascii=False)
                    ok_ = exp[1] in text
            else:
                ok_ = got is exp if isinstance(exp, bool) else got == exp
            out["matrix"][probe][mode] = {"expected": exp if not isinstance(exp, tuple) else list(exp),
                                          "actual": got, "ok": bool(ok_)}
            if not ok_:
                out["mismatches"].append(f"{probe}@{mode}: 期望 {exp!r} 实测 {got!r}")
    for mode in ("m0", "m1", "m2", "m3"):
        restart = modes.get(mode, {}).get("restart")
        if restart is None:
            continue
        if not restart.get("refused"):
            out["mismatches"].append(f"restart@{mode}: 去旗标重启未拒绝 {restart}")
    guard = (x11 or {}).get("guard") or {}
    if not guard.get("refused"):
        out["mismatches"].append(f"guard: D2×registry 未声明组合未拒启 {guard}")
    out["ok"] = not out["mismatches"]
    return out


def diff_matrix(capture, sql, tz):
    tzinfo = timezone(timedelta(minutes=0))
    try:
        from zoneinfo import ZoneInfo
        tzinfo = ZoneInfo(tz)
    except Exception:
        pass
    stname = capture.get("stname", {})
    batch_stname = capture.get("batchStname", {})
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
                spec = next(s for s in ALL_PAGES if s["key"] == key)
                text = dom["rawText"]
                for m in spec["empty"]:
                    empty_markers.append({"marker": m, "present": m in text})
            checks.append({
                "dim": "empty", "state": state_name, "markers": empty_markers,
                "ok": all(x["present"] for x in empty_markers) if empty_markers else True,
                "na": not empty_markers,
            })

            # ---- R2 新面三方核（batch 投影/claim 卡/config 三态/token 列）----
            checks.extend(newface_checks(key, state_name, state, s_union, batch_stname))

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
    # ---- R2 新面探针 ----
    # config reconcile：POST 200 + reconciled + 版本对齐 + SQL 写回（end 快照）
    pcr = capture["probes"].get("cfg-reconcile")
    if pcr:
        rec = next((a for a in pcr["apis"] if a["path"].endswith("/settings/guard/reconcile")
                    and isinstance(a["body"], dict)), None)
        versions_aligned = bool(rec) and rec.get("status") == 200 and \
            rec["body"].get("reconciled") is True and \
            (rec["body"].get("versions") or {}).get("persisted") == 3
        writeback = any(r.get("domain") == "guard" and r.get("persisted_version") == 3
                        and r.get("runtime_version") == 3
                        for r in union.get("A", {}).get("config_state", []))
        probe_out["cfg-reconcile"] = {"api_ok": versions_aligned,
                                      "sql_writeback": writeback,
                                      "ok": versions_aligned and writeback}
    # U02 stale 保留箱（hm-stale / el-stale）
    for pname, want_retained_all in (("u02-stale-home", True), ("u02-stale-execlogs", True)):
        pst = capture["probes"].get(pname)
        if not pst:
            continue
        text = pst["dom"]["rawText"]
        stale_ok = all(m in text for m in pst.get("stale_markers", []))
        retained_ok = all(needle in got for _id, needle, got in pst.get("retained", []))
        probe_out[pname] = {"stalebox": stale_ok, "retained": retained_ok,
                            "detail": pst.get("retained"),
                            "ok": stale_ok and retained_ok}
    # X11 组合模式降级提示文案（API 400 ↔ DOM 横幅一致）
    pxd = capture["probes"].get("x11-degrade-scope")
    if pxd:
        api400 = next((a for a in pxd["apis"]
                       if "/openapi-tokens" in a["path"] and a["status"] == 400
                       and isinstance(a["body"], dict)
                       and a["body"].get("error") == "ISSUE_PARAMS_UNSUPPORTED"), None)
        banners = "\n".join(pxd["dom"].get("banners") or [])
        api_side = bool(api400)
        dom_side = ("ISSUE_PARAMS_UNSUPPORTED" in banners
                    and "ImmutableRobotOwnership 候选装配下本端点不支持" in banners)
        probe_out["x11-degrade-scope"] = {"api_400": api_side, "dom_banner": dom_side,
                                          "banner": banners[:300],
                                          "ok": api_side and dom_side}
    # X11 四模式 API 一致性矩阵（capture.x11 → 期望矩阵比对 + guard/重启）
    if "x11" in capture:
        probe_out["x11-fourmode"] = x11_fourmode_probe_out(capture.get("x11"))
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
                if c["dim"] == "newface" and not c["ok"]:
                    for x in c["bad"]:
                        drifts.append({"page": key, "state": state,
                                       "dim": "newface/" + c.get("face", "?"),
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
        # ---- R2 新面探针 ----
        if name == "cfg-reconcile" and not res.get("ok"):
            drifts.append({"page": "settings", "state": "reconcile", "dim": "newface/cfg",
                           "detail": f"config reconcile 面异常: {res}"})
        if name in ("u02-stale-home", "u02-stale-execlogs") and not res.get("ok"):
            drifts.append({"page": name.replace("u02-stale-", ""), "state": "stale",
                           "dim": "newface/u02",
                           "detail": f"U02 过期响应保留箱呈现异常: {res}"})
        if name == "x11-degrade-scope" and not res.get("ok"):
            drifts.append({"page": "int-api(X 组合模式)", "state": "degrade",
                           "dim": "newface/x11degrade",
                           "detail": f"X11 降级提示文案与 API 不一致: {res}"})
        if name == "x11-fourmode" and not res.get("ok"):
            for m in res.get("mismatches", []):
                drifts.append({"page": "x11-fourmode", "state": "apimatrix",
                               "dim": "newface/x11api", "detail": m})
    return drifts


def render_md(matrix, probe_out, legends, drifts, tz, run_dir):
    lines = []
    lines.append(f"# 前后端三方一致性矩阵（WAVE4-Q2 + WAVE3-R2 增量 · 自动生成 · tz={tz}）\n")
    lines.append("| 页面 | 实例 | normal-API数 | 时间 | ID截断 | 枚举 | 字段API↔SQL | 空态 | R2新面 | 错误码行 |")
    lines.append("|---|---|---|---|---|---|---|---|---|---|")
    for key, row in matrix.items():
        dims = {"time": [], "id": [], "enum": [], "field": [], "empty": [],
                "errorcode": [], "newface": []}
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
                     f"{dimcell('field')} | {dimcell('empty')} | {dimcell('newface')} | {err_n} 行 |")
    lines.append("\n## 探针（真实错误码呈现 + R2 新面探针）\n")
    for k, v in probe_out.items():
        if k == "x11-fourmode":
            continue
        lines.append(f"- {k}: `{json.dumps(v, ensure_ascii=False)}`")
    x11 = probe_out.get("x11-fourmode")
    if x11:
        lines.append("\n## X11 四模式 API 一致性（同 seed=M0/M1/M2/M3 隔离实例 vs V2-X11 矩阵）\n")
        lines.append("| 探针 | M0 legacy | M1 D2 | M2 registry | M3 组合 |")
        lines.append("|---|---|---|---|---|")
        for probe, by_mode in x11.get("matrix", {}).items():
            cells = []
            for m in ("m0", "m1", "m2", "m3"):
                c = by_mode.get(m, {})
                cells.append(("OK " if c.get("ok") else "MISMATCH ")
                             + f"期望={json.dumps(c.get('expected'), ensure_ascii=False)}"
                             + ("" if c.get("ok") else f" 实测={json.dumps(c.get('actual'), ensure_ascii=False)}"))
            lines.append(f"| {probe} | " + " | ".join(cells) + " |")
        mism = x11.get("mismatches", [])
        lines.append(f"\n- 不一致项：{len(mism)}（guard 拒启/去旗标重启拒绝含于 mismatch 计数）")
        for m in mism:
            lines.append(f"  - {m}")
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


# ---------------- 防复发条款①：--red-proof 反向证可失败 ----------------
# 对真实 capture.json 施加逐项登记篡改后离线重放：每个篡改必须让对应新面断言
# 变红（恒真/引号空洞/负例不判别三教训的反证）。全部变红=断言可判别。
RED_PROOF_TAMPERS = [
    ("R1-batch-closed-projection", "batch 列表投影 closed→open（API↔详情/SQL 推导断链）",
     lambda c: _tamper_batch_list_status(c, BATCH_CLOSED_ID, "open")),
    ("R2-batch-claim-card", "claim 批详情 API 移除 submitting 行（对账卡徽标↔API 断链）",
     lambda c: _tamper_drop_detail_row(c, BATCH_RECON_ID, "k-claim-1")),
    ("R3-cfg-tristate", "SQL config_state guard desired 3→9（三态 API↔SQL 断链）",
     lambda c: _tamper_cfg_state(c, "guard", {"desired_version": 9})),
    ("R4-token-scope", "tokens API tokenScope readonly→robot（scope 列↔SQL 断链）",
     lambda c: _tamper_token_scope(c, SCOPE_ROBOT_FUTURE, "robot")),
    ("R5-u02-stale-box", "U02 home 探针 DOM 移除保留箱文案（保留箱断言）",
     lambda c: _tamper_probe_text(c, "u02-stale-home", "已保留最近一次成功数据")),
    ("R6-x11-degrade-copy", "X11 降级横幅移除错误码（API↔DOM 文案断链）",
     lambda c: _tamper_probe_banners(c, "x11-degrade-scope", "ISSUE_PARAMS_UNSUPPORTED")),
    # R7 系列（DEC-3 后契约依据明确）：506 管理台提交状态码 400 已非任何合法
    # 结果；channel 与凭据生命周期为转发契约核心面。三个反例分别证明检测器
    # 抓错误状态、错误通道与凭据漂移（旧"201 当错误注入"在 DEC-3 后失效）。
    ("R7-x11-fourmode", "X11 m2 admin_submit 状态篡改为 400（DEC-3 后非合法结果）",
     lambda c: _tamper_x11_probe(c, "m2", "admin_submit_506", "status", 400)),
    ("R7b-x11-forward-channel", "X11 m2 转发通道篡改为 direct（channel 契约）",
     lambda c: _tamper_x11_probe(c, "m2", "admin_submit_506_channel", "value", "direct")),
    ("R7c-x11-forward-credential", "X11 m2 凭据篡改为 active 残留（生命周期契约）",
     lambda c: _tamper_x11_probe(c, "m2", "admin_submit_506_credential", "value",
                                 "revoked=0,active=1,issued=1")),
    ("R8-token-expiry-pill", "int-api DOM 移除「已到期」徽标（expiry 列呈现断言）",
     lambda c: _tamper_page_text(c, "int-api", "normal", "已到期")),
    ("R9-batch-row-pill", "claim 批详情 DOM 行状态徽标文案漂移（BATCH_STNAME 契约）",
     lambda c: _tamper_page_text(c, "tasks-batches", "detail-recon", "提交中（门内）")),
    ("R10-batch-root-field", "batch 列表 API rowCount 2→5（根字段↔SQL 断链）",
     lambda c: _tamper_batch_list_field(c, BATCH_RECON_ID, "rowCount", 5)),
]
RED_PROOF_EXPECT = {  # 篡改键 → 漂移 detail 必含子串（对应断言的判别面）
    "R1-batch-closed-projection": "closed",
    "R2-batch-claim-card": "k-claim-1",
    "R3-cfg-tristate": "guard",
    "R4-token-scope": SCOPE_ROBOT_FUTURE,
    "R5-u02-stale-box": "u02",
    "R6-x11-degrade-copy": "x11degrade",
    "R7-x11-fourmode": "admin_submit_506@m2",
    "R7b-x11-forward-channel": "admin_submit_506_channel@m2",
    "R7c-x11-forward-credential": "admin_submit_506_credential@m2",
    "R8-token-expiry-pill": "token",
    "R9-batch-row-pill": "BATCH_STNAME",
    "R10-batch-root-field": "rowCount",
}


def _tamper_batch_list_status(capture, batch_id, new_status):
    for st in capture["pages"]["tasks-batches"]["states"].values():
        for a in st["apis"]:
            if a["path"].startswith("/api/v1/admin/batches") and isinstance(a["body"], dict):
                for it in a["body"].get("batches", []):
                    if isinstance(it, dict) and it.get("batchId") == batch_id:
                        it["status"] = new_status
                        return True
    return False


def _tamper_drop_detail_row(capture, batch_id, child_key):
    hit = False
    for st in capture["pages"]["tasks-batches"]["states"].values():
        for a in st["apis"]:
            if f"/api/v1/admin/batches/{batch_id}" in a["path"] and isinstance(a["body"], dict):
                rows = a["body"].get("rows")
                if isinstance(rows, list):
                    keep = [r for r in rows if not (isinstance(r, dict) and r.get("childKey") == child_key)]
                    if len(keep) != len(rows):
                        a["body"]["rows"] = keep
                        hit = True
    return hit


def _tamper_cfg_state(capture, domain, patch):
    hit = False
    for snap in capture["sql"].values():
        for row in snap.get("A", {}).get("config_state", []):
            if row.get("domain") == domain:
                row.update(patch)
                hit = True
    return hit


def _tamper_token_scope(capture, robot, new_scope):
    for st in capture["pages"]["int-api"]["states"].values():
        for a in st["apis"]:
            if a["path"].startswith("/api/v1/admin/tokens") and isinstance(a["body"], dict):
                for it in a["body"].get("tokens", []):
                    if isinstance(it, dict) and it.get("robotId") == robot:
                        it["tokenScope"] = new_scope
                        return True
    return False


def _tamper_probe_text(capture, probe, needle):
    dom = capture["probes"][probe]["dom"]
    for k in ("rawText", "visibleText"):
        if needle in (dom.get(k) or ""):
            dom[k] = dom[k].replace(needle, "")
            return True
    return False


def _tamper_probe_banners(capture, probe, needle):
    dom = capture["probes"][probe]["dom"]
    hit = False
    banners = dom.get("banners") or []
    for i, b in enumerate(banners):
        if needle in b:
            banners[i] = b.replace(needle, "")
            hit = True
    return hit


def _tamper_x11_probe(capture, mode, probe, field, value):
    p = capture.get("x11", {}).get("modes", {}).get(mode, {}).get("probes", {}).get(probe)
    if isinstance(p, dict):
        p[field] = value
        return True
    return False


def _tamper_page_text(capture, page, state, needle):
    dom = capture["pages"][page]["states"][state]["dom"]
    hit = False
    for k in ("rawText", "visibleText"):
        if needle in (dom.get(k) or ""):
            dom[k] = dom[k].replace(needle, "")
            hit = True
    return hit


def _tamper_batch_list_field(capture, batch_id, field, value):
    for st in capture["pages"]["tasks-batches"]["states"].values():
        for a in st["apis"]:
            if a["path"].startswith("/api/v1/admin/batches") and isinstance(a["body"], dict):
                for it in a["body"].get("batches", []):
                    if isinstance(it, dict) and it.get("batchId") == batch_id:
                        it[field] = value
                        return True
    return False


def run_red_proof(capture_path, run_dir):
    """反向证可失败：逐篡改重放，断言对应漂移出现（且只依赖该断言面）。"""
    base = json.loads(capture_path.read_text(encoding="utf-8"))
    results = []
    all_red = True
    for key, desc, tamper in RED_PROOF_TAMPERS:
        capture = copy.deepcopy(base)
        try:
            injected = tamper(capture)
        except Exception as e:  # noqa: BLE001
            results.append({"tamper": key, "desc": desc, "injected": False, "red": False,
                            "note": f"tamper error: {e}"})
            all_red = False
            continue
        matrix, probe_out, _ = diff_matrix(capture, capture["sql"], capture["tz"])
        drifts = summarize(matrix, probe_out)
        expect = RED_PROOF_EXPECT[key]
        red = any(expect in d["detail"] or expect in d["dim"] for d in drifts)
        results.append({"tamper": key, "desc": desc, "injected": injected, "red": red,
                        "drift_count": len(drifts),
                        "expected_drifts": [d["detail"][:160] for d in drifts
                                            if expect in d["detail"] or expect in d["dim"]][:3]})
        if not (injected and red):
            all_red = False
    out = {"mode": "red-proof", "source": str(capture_path), "all_red": all_red,
           "results": results}
    (run_dir / "red-proof.json").write_text(
        json.dumps(out, ensure_ascii=False, indent=1, default=str), encoding="utf-8")
    print(f"[red-proof] all_red={all_red} ({sum(1 for r in results if r['red'])}/{len(results)} 变红)")
    for r in results:
        print(f"  {'RED ' if r['red'] else 'GREEN'} {r['tamper']} — {r['desc']}")
    return 0 if all_red else 1


def _git_revision(repo):
    try:
        r = subprocess.run(["git", "rev-parse", "HEAD"], cwd=str(repo),
                           capture_output=True, text=True, encoding="utf-8", timeout=30)
        if r.returncode == 0:
            return r.stdout.strip()
    except Exception:  # noqa: BLE001
        pass
    return "unknown"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--server-binary", type=Path, required=True)
    parser.add_argument("--scratch-dir", type=Path, required=True)
    parser.add_argument("--tz", type=str, default="Asia/Shanghai")
    parser.add_argument("--replay", type=Path, default=None,
                        help="离线重放：从 capture.json 重算矩阵（不启服务）")
    parser.add_argument("--red-proof", type=Path, default=None,
                        help="防复发条款①：对 capture.json 施加登记篡改反向重放，"
                             "逐断言证明可失败（全部变红=0；任一未变红=1）")
    args = parser.parse_args()
    started = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    if args.red_proof:
        # 工件独立命名（防复发条款③）：red-proof 产物写入专用 scratch 子目录，
        # 不落在被重放的 capture 目录（避免覆盖该次 full 跑的 RESULT.json）
        run_dir = args.scratch_dir / "red-proof"
        run_dir.mkdir(parents=True, exist_ok=True)
        rc = run_red_proof(args.red_proof, run_dir)
        (run_dir / "RESULT.json").write_text(json.dumps(
            {"mode": "red-proof", "revision": _git_revision(REPO), "started": started,
             "finished": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
             "exit": rc, "source": str(args.red_proof)}, indent=2, ensure_ascii=False),
            encoding="utf-8")
        return rc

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
                   "stname": col.capture["stname"], "batchStname": col.capture.get("batchStname", {}),
                   "sql": col.sql, "x11": col.capture.get("x11")}
        (run_dir / "capture.json").write_text(
            json.dumps(capture, ensure_ascii=False, indent=1, default=str), encoding="utf-8")

    matrix, probe_out, legends = diff_matrix(capture, capture["sql"], tz)
    drifts = summarize(matrix, probe_out)
    (run_dir / "matrix.json").write_text(
        json.dumps({"matrix": matrix, "probes": probe_out, "legends": legends,
                    "drifts": drifts}, ensure_ascii=False, indent=1, default=str),
        encoding="utf-8")
    md = render_md(matrix, probe_out, legends, drifts, tz, run_dir)
    exit_code = 0 if not drifts else 1
    # W6-R1 F-1 对齐：RESULT.json 统一内嵌 revision/started/finished/exit/counts
    (run_dir / "RESULT.json").write_text(json.dumps(
        {"mode": "full" if not args.replay else "replay",
         "revision": _git_revision(REPO),
         "binarySha256": (hashlib.sha256(args.server_binary.read_bytes()).hexdigest()
                          if args.server_binary.exists() else ""),
         "started": started,
         "finished": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
         "pages": len(matrix), "drifts": len(drifts), "exit": exit_code,
         "driftList": [{"page": d["page"], "state": d["state"], "dim": d["dim"],
                        "detail": d["detail"]} for d in drifts]},
        indent=2, ensure_ascii=False), encoding="utf-8")
    print(f"[done] run_dir={run_dir} drifts={len(drifts)}")
    print(md)
    return exit_code


if __name__ == "__main__":
    sys.exit(main())
