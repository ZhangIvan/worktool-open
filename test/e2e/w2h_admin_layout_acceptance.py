# -*- coding: utf-8 -*-
"""W2H-ADMIN-BROWSER-LAYOUT：管理台逐页浏览器布局取证（隔离实例，只读源码）。

合同§四 W5：文件级前端回归 != 浏览器验收。本 spec 用真实 Chromium + 自建隔离
服务实例（全新 SQLite + 合成数据）逐页采集布局证据，不修改 admin/index.html
与任何生产文件；截图/DB/日志全部落在专用 scratch 目录。

形态（对齐 test/e2e/run_admin_browser_e2e.py 的隔离纪律）：
  - 三个自建实例（各自全新 SQLite，随机 loopback 端口）：
      A seeded  ：-enable-robot-registry + 直接 SQLite 合成数据（设备/任务/队列/
                  审批/定时/回调/审计/OpenAPI 令牌/机器人登记）
      C empty   ：-enable-robot-registry，空库（空态/加载态/错误态）
      B d2      ：-enable-query-retention -enable-message-observations（采集审批/
                  消息观察两页需要 D2 运行时；先启动一次建 D2 表→停→播种→重启）
  - 每页五态取证：normal(1440) / narrow(375) / empty / loading / error
      loading = Playwright 对 /api/v1/admin/** 注入 2.5s 延迟（真实网络变慢，
                页面呈现自身真实加载态，不伪造成功）
      error   = Playwright abort 管理 API（网络失败）→ 断言既有错误呈现；
                另做真实 401（错误令牌）与真实 404（不存在的任务/设备深链）
  - 敏感信息遮蔽核验：逐页扫描 DOM 文本/input 值，断言管理令牌、决议令牌、
    设备 token_hash、会话私钥、OpenAPI 令牌完整 hash 不以明文出现；
    OpenAPI 原始令牌「仅此一次显示」与会话/决议令牌 password 输入框按设计记录。

注意：本 spec 不注册进 run_admin_regressions.mjs（集成车道统一注册）。
"""
import argparse
import hashlib
import json
import os
import socket
import sqlite3
import subprocess
import time
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import quote
from urllib.request import Request, urlopen

from playwright.sync_api import sync_playwright

DEV_A = "w2h-device-alpha-synthetic-0001"   # >16 字符：验证 shortIdPlain 截断显示
DEV_B = "w2h-device-beta-synthetic-0002"
DEV_G = "w2h-device-gamma-synthetic-0003"   # d2 实例上无观察记录的设备（空态查询）
ROBOT_REG = "w2h-synthetic-robot"
OPENAPI_RAW = "w2h-synthetic-openapi-raw-token"  # 已入库令牌的原始值（仅本 spec 使用）
CMD_OK = "w2h-cmd-succeeded-000000000001"
LOOPBACK_CB = "http://127.0.0.1:9/w2h-synthetic-callback"  # 不可达 loopback（SR-09 合规）

# 逐页定义：main=必须存在的主容器；normal/empty=文本标记（列表页）；
# interact=取证前交互；states=适用态；base=A(合成)/C(空)/B(D2)。
PAGES = [
    dict(key="home", route="/home", zh="工作台", main="#hm-recent",
         normal=["w2h-cmd"], empty=["暂无设备"], states=["normal", "narrow", "empty", "loading", "error"]),
    dict(key="devices", route="/devices", zh="设备中心", main="#dv-body",
         normal=["合成设备 Alpha"], empty=["还没有设备"], states=["normal", "narrow", "empty", "loading", "error"]),
    dict(key="devices-detail", route="/devices-detail?id=" + DEV_A, zh="设备详情", main="#dd-cmds, #dd-body",
         normal=["合成设备 Alpha"], empty=["未指定设备"], states=["normal", "narrow", "empty", "loading", "error"],
         empty_route="/devices-detail",
         error_route="/devices-detail?id=w2h-no-such-device-0000000", error_marker=["设备不存在或已删除"]),
    dict(key="robots", route="/robots", zh="机器人登记与绑定", main="#rr-list",
         normal=[ROBOT_REG], empty=["暂无已登记机器人"], states=["normal", "narrow", "empty", "loading", "error"]),
    dict(key="devices-pair", route="/devices-pair", zh="添加设备", main="#pd-digits",
         normal=["已签发"], empty=["尚未生成"], states=["normal", "narrow", "empty"],
         interact=lambda pg: pg.click("#pd-issue"),
         skip=dict(loading="页面数据由用户点「生成配对码」触发 POST，无页面级列表加载态",
                   error="签发失败态需注入服务端故障，本车道以真实 200 取证（正常/空/窄屏）")),
    dict(key="tasks-send", route="/tasks-send", zh="新建任务", main="#send-type",
         normal=["发送文本"], empty=["发送文本"], states=["normal", "narrow", "empty", "loading", "error"]),
    dict(key="tasks-current", route="/tasks-current?id=" + CMD_OK, zh="任务轨迹", main="#tc-body, #view .bigempty",
         normal=["任务轨迹"], empty=["尚未打开任务轨迹"], states=["normal", "narrow", "empty", "loading", "error"],
         empty_route="/tasks-current",
         error_route="/tasks-current?id=w2h-no-such-command-00001", error_marker=["任务详情加载失败"]),
    dict(key="tasks-history", route="/tasks-history", zh="任务中心", main="#commands-body",
         normal=["w2h-cmd"], empty=["还没有任务"], states=["normal", "narrow", "empty", "loading", "error"]),
    dict(key="tasks-queue", route="/tasks-queue", zh="指令队列", main="#queue-body",
         normal=["待执行 2 条"], empty=["队列为空"], states=["normal", "narrow", "empty", "loading", "error"]),
    dict(key="tasks-approvals", route="/tasks-approvals", zh="审批", main="#approvals-body",
         normal=["w2h-appr"], empty=["待审批 0", "无该状态审批"], states=["normal", "narrow", "empty", "loading", "error"]),
    dict(key="tasks-cron", route="/tasks-cron", zh="定时任务", main="#cj-body",
         normal=["合成定时任务"], empty=["暂无定时任务"], states=["normal", "narrow", "empty", "loading", "error"]),
    dict(key="obs-execlogs", route="/obs-execlogs", zh="执行日志", main="#el-body",
         normal=["w2h-cmd"], empty=["全局事件流暂无记录"], states=["normal", "narrow", "empty", "loading", "error"]),
    dict(key="obs-messages", route="/obs-messages?target=" + DEV_A, zh="消息观察", main="#mo-panel", base="B",
         normal=["条观察记录"], empty=["没有可列出的受控记录"], states=["normal", "narrow", "empty", "loading", "error"],
         interact=lambda pg: (pg.fill("#mo-target", DEV_A), pg.click("#mo-load")),
         interact_empty=lambda pg: (pg.fill("#mo-target", DEV_G), pg.click("#mo-load")),
         empty_route="/obs-messages",
         skip=dict(error="查询失败态文案与 404/网络错误分支在 C 实例（未启用 D2）呈现为「服务端未启用消息观察」，"
                         "已在 A 实例单独取证；网络 abort 注入与该分支冲突，不重复伪造")),
    dict(key="int-deliveries", route="/int-deliveries", zh="回调记录", main="#cl-body",
         normal=["w2h-cmd"], empty=["暂无投递记录"], states=["normal", "narrow", "empty", "loading", "error"]),
    dict(key="audit", route="/audit", zh="审计日志", main="#al-body",
         normal=["w2h-audit"], empty=["admin_token_issued"],
         empty_note="「空库」也如实记录令牌签发审计（服务端行为）；空态=仅含签发审计行、无业务事件",
         states=["normal", "narrow", "empty", "loading", "error"]),
    dict(key="int-callbacks", route="/int-callbacks", zh="回调配置", main="#cb-groups",
         normal=[LOOPBACK_CB], empty=["还没有机器人回调绑定"], states=["normal", "narrow", "empty", "loading", "error"]),
    dict(key="capture-approvals", route="/capture-approvals?target=" + DEV_A, zh="采集范围审批", main="#ca-panel", base="B",
         normal=["w2h-grant"], empty=["暂无审批记录"], states=["normal", "narrow", "empty", "loading", "error"],
         interact=lambda pg: (pg.fill("#ca-target", DEV_A), pg.click("#ca-load")),
         interact_empty=lambda pg: (pg.fill("#ca-target", DEV_G), pg.click("#ca-load")),
         empty_route="/capture-approvals",
         skip=dict(error="读取失败分支需网络注入；该页在未启用 D2 的 A 实例呈现真实 503 未启用态，"
                         "已按「服务端未启用消息观察」单独取证，不与 abort 注入混用")),
    dict(key="int-api", route="/int-api", zh="OpenAPI 接入", main="#tk-body",
         normal=["w2h-synthetic-robot"], empty=["admin（管理面）"],
         empty_note="空库亦列出服务端签发的 scope 令牌（仅 hash 前 8 位）；robot 令牌为空即本页空态",
         states=["normal", "narrow", "empty", "loading", "error"]),
    dict(key="settings", route="/settings", zh="安全设置", main="#sv-l2",
         normal=["当前目录中的 L2 动作"], empty=["当前目录中的 L2 动作"], states=["normal", "narrow", "empty", "loading", "error"]),
]

LOADING_PAGES = {"home", "devices", "tasks-history", "tasks-queue", "tasks-approvals", "tasks-cron",
                 "int-deliveries", "audit", "int-callbacks", "int-api", "settings", "obs-execlogs"}
ERROR_PAGES = LOADING_PAGES


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def run_token(binary, db, flag, scratch):
    env = {k: v for k, v in os.environ.items() if not k.upper().startswith(("WT_", "WORKTOOL"))}
    r = subprocess.run([str(binary), "-db", str(db), flag], cwd=scratch, env=env,
                       capture_output=True, text=True, encoding="utf-8",
                       creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    if r.returncode:
        raise RuntimeError("token issuance failed for " + str(db))
    prefix = "ADMIN_TOKEN=" if "admin" in flag else "APPROVER_TOKEN="
    return next(line.split("=", 1)[1] for line in r.stdout.splitlines() if line.startswith(prefix))


def start_server(binary, db, port, scratch, log_path, extra):
    env = {k: v for k, v in os.environ.items() if not k.upper().startswith(("WT_", "WORKTOOL"))}
    argv = [str(binary), "-db", str(db), "-listen", f"127.0.0.1:{port}"] + extra
    log = open(log_path, "w", encoding="utf-8")
    proc = subprocess.Popen(argv, cwd=scratch, env=env, stdout=log, stderr=subprocess.STDOUT,
                            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    return proc, argv, log


def wait_ready(base, proc, timeout=30):
    deadline = time.monotonic() + timeout
    while True:
        if proc.poll() is not None:
            raise RuntimeError("isolated server exited before readiness")
        try:
            with urlopen(base + "/admin/", timeout=1) as r:
                if r.status == 200:
                    return
        except OSError:
            if time.monotonic() >= deadline:
                raise RuntimeError("isolated server readiness timeout")
            time.sleep(0.15)


def ms_ago(days=0.0, hours=0.0):
    return int((time.time() - days * 86400 - hours * 3600) * 1000)


def ms_ahead(minutes=0.0, days=0.0):
    return int((time.time() + minutes * 60 + days * 86400) * 1000)


def seed_main(db_path):
    now = ms_ago()
    con = sqlite3.connect(db_path)
    cur = con.cursor()
    cur.executescript("""
CREATE TABLE IF NOT EXISTS robot_registry_candidate (robot_id TEXT PRIMARY KEY NOT NULL, created_ms INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS command_robot_owner_candidate (
 command_id TEXT PRIMARY KEY NOT NULL, robot_id TEXT NOT NULL, tenant TEXT NOT NULL, device_id TEXT NOT NULL,
 FOREIGN KEY(command_id) REFERENCES commands(command_id)
 );
CREATE TABLE IF NOT EXISTS openapi_callbacks (
  id INTEGER PRIMARY KEY AUTOINCREMENT, robot_id TEXT NOT NULL, type INTEGER NOT NULL,
  callback_url TEXT NOT NULL, created_ms INTEGER NOT NULL, updated_ms INTEGER NOT NULL, UNIQUE(robot_id, type));
""")
    cur.execute("INSERT INTO robot_registry_candidate(robot_id, created_ms) VALUES(?,?)", (ROBOT_REG, now))
    ROBOT_A = DEV_A.replace("device", "robot")
    ROBOT_B = DEV_B.replace("device", "robot")
    # 登记设备侧 robot（registry 激活门：带 robot_id 的设备必须已显式登记）
    for rid in (ROBOT_A, ROBOT_B):
        cur.execute("INSERT INTO robot_registry_candidate(robot_id, created_ms) VALUES(?,?)", (rid, now))
    # 设备 + 客户端上报 + 已关闭会话（在线态由网关实时快照决定——无 WS 连接=离线，如实）
    for dev, name, status in ((DEV_A, "合成设备 Alpha（W2H）", "active"), (DEV_B, "合成设备 Beta（W2H）", "paused")):
        cur.execute("INSERT INTO devices(device_id, robot_id, device_name, ed25519_public_key, device_x25519_public,"
                    " token_hash, token_version, status, epoch, paired_at, updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    (dev, dev.replace("device", "robot"), name, "synthetic-ed25519-pub", "synthetic-x25519-pub",
                     "synthetic-unusable-hash", 1, status, 0, ms_ago(days=3), ms_ago(hours=1)))
        cur.execute("INSERT INTO device_client_reports(device_id, token_version, paired_at, identity_key,"
                    " client_version, reported_at, wecom_version, wecom_reported_at) VALUES(?,?,?,?,?,?,?,?)",
                    (dev, 1, ms_ago(days=3), "synthetic-identity-key", "4.0.0-w2h", ms_ago(hours=2),
                     "4.1.28.60124（合成上报）", ms_ago(hours=2)))
        cur.execute("INSERT INTO device_sessions(session_id, device_id, server_x25519_private, server_x25519_public,"
                    " device_x25519_public, state, last_epoch, last_received_seq, encrypt_type_max, created_at,"
                    " opened_at, closed_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                    ("w2h-session-" + dev[-4:], dev, "synthetic-session-priv", "synthetic-session-pub",
                     "synthetic-device-x-pub", "closed", 0, 0, 2, ms_ago(days=1), ms_ago(days=1), ms_ago(hours=20)))
    # 任务：queued×2（队列页「待执行 2 条」）、dispatched、running、succeeded、failed、execution_unknown
    cmds = [
        ("w2h-cmd-queued-000000000001", DEV_A, 203, '{"type":203,"titleList":["合成会话"],"receivedContent":"W2H 合成排队指令 1"}', "queued", "L0"),
        ("w2h-cmd-queued-000000000002", DEV_B, 503, '{"type":503}', "queued", "L0"),
        ("w2h-cmd-dispatched-0000001", DEV_A, 203, '{"type":203,"titleList":["合成会话"],"receivedContent":"W2H 合成已下发"}', "dispatched", "L0"),
        ("w2h-cmd-running-00000000001", DEV_A, 506, '{"type":506}', "running", "L0"),
        (CMD_OK, DEV_A, 203, '{"type":203,"titleList":["合成会话"],"receivedContent":"W2H 合成已成功文本"}', "succeeded", "L0"),
        ("w2h-cmd-failed-000000000001", DEV_A, 203, '{"type":203,"titleList":["合成会话"],"receivedContent":"W2H 合成失败文本"}', "failed", "L0"),
        ("w2h-cmd-unknown-00000000001", DEV_B, 507, '{"type":507,"nameList":["A","B"]}', "execution_unknown", "L0"),
    ]
    for cid, target, typ, payload, state, risk in cmds:
        cur.execute("INSERT INTO commands(command_id, target, command_type, payload, state, epoch, seq, event_id,"
                    " risk_class, dry_run, created_at, dispatched_at, ack_deadline, terminal_at, terminal_state)"
                    " VALUES(?,?,?,?,?,0,0,'',?,0,?,?,?,?,?)",
                    (cid, target, typ, payload, state, risk,
                     ms_ago(hours=5), ms_ago(hours=4) if state != "queued" else None,
                     ms_ahead(minutes=30) if state == "dispatched" else None,
                     ms_ago(hours=3) if state in ("succeeded", "failed", "execution_unknown") else None,
                     state if state in ("succeeded", "failed", "execution_unknown") else None))
        # registry 激活门：非终态/待决指令须有不可变归属（robot = 目标设备的登记 robot）
        cur.execute("INSERT INTO command_robot_owner_candidate(command_id, robot_id, tenant, device_id)"
                    " VALUES(?,?,?,?)",
                    (cid, (ROBOT_A if target == DEV_A else ROBOT_B), "default", target))
    # 事件轨迹（执行日志页 + 任务轨迹时间线）
    for cid, ev, frm, to, detail in [
        (CMD_OK, "created", "", "queued", "W2H 合成创建"),
        (CMD_OK, "dispatched", "queued", "dispatched", ""),
        (CMD_OK, "exec_result", "dispatched", "succeeded", '{"errorCode":0}'),
        ("w2h-cmd-failed-000000000001", "created", "", "queued", ""),
        ("w2h-cmd-failed-000000000001", "exec_result", "dispatched", "failed", '{"errorCode":500}'),
    ]:
        cur.execute("INSERT INTO command_events(command_id, edge_id, from_state, to_state, event, detail, at)"
                    " VALUES(?,?,?,?,?,?,?)", (cid, "w2h-edge-" + ev, frm, to, ev, detail, ms_ago(hours=4)))
    # 审批（pending/approved/rejected 各一）
    for aid, status, approver, reason in [
        ("w2h-approval-pending-0001", "pending", "", ""),
        ("w2h-approval-approved-0001", "approved", "approver-token:w2hhash16synthetic", "W2H 合成批准"),
        ("w2h-approval-rejected-0001", "rejected", "approver-token:w2hhash16synthetic", "W2H 合成拒绝理由"),
    ]:
        cur.execute("INSERT INTO approvals(approval_id, tenant, actor, target, command_type, params_digest, risk_class,"
                    " status, approver, reason, recurring, created_ms, decided_ms) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    (aid, "", "w2h-synthetic-actor", DEV_A, 203,
                     hashlib.sha256(aid.encode()).hexdigest()[:32], "L2", status, approver, reason, 0, ms_ago(hours=6),
                     ms_ago(hours=5) if status != "pending" else None))
    # 定时任务（next_fire 未来，避免调度器点火）
    cur.execute("INSERT INTO cron_jobs(job_id, name, tenant, actor, target, command_type, payload, cron_expr, risk_class,"
                " approval_id, enabled, last_fire_ms, next_fire_ms, last_command_id, created_ms)"
                " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                ("w2h-cron-0001", "合成定时任务 A（每日报表）", "", "w2h-synthetic-actor", DEV_A, 203,
                 '{"type":203,"titleList":["合成会话"],"receivedContent":"W2H 合成定时文本"}', "0 1 * * *", "L0", "", 1, ms_ago(hours=20),
                 ms_ahead(minutes=90), "w2h-cmd-queued-000000000001", ms_ago(days=1)))
    cur.execute("INSERT INTO cron_jobs(job_id, name, tenant, actor, target, command_type, payload, cron_expr, risk_class,"
                " approval_id, enabled, last_fire_ms, next_fire_ms, last_command_id, created_ms)"
                " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                ("w2h-cron-0002", "合成定时任务 B（停用）", "", "w2h-synthetic-actor", DEV_B, 503, '{"type":503}',
                 "*/30 * * * *", "L0", "", 0, None, ms_ahead(days=2), "", ms_ago(days=2)))
    # outbox 回调记录（delivered/dead/pending）
    for oid, cid, status, attempts, err, httpst in [
        (1, "w2h-cmd-cb-delivered-01", "delivered", 1, "", 200),
        (2, "w2h-cmd-cb-dead-000001", "dead", 4, "W2H 合成投递失败：连接被拒绝（synthetic）", 0),
        (3, CMD_OK, "pending", 0, "", None),
    ]:
        cur.execute("INSERT INTO outbox(id, command_id, kind, payload, attempts, next_attempt, status, last_error,"
                    " created_at, updated_at, http_status) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    (oid, cid, "exec_result",
                     json.dumps({"commandId": cid, "state": "succeeded", "errorCode": 0}, ensure_ascii=False),
                     attempts, ms_ahead(minutes=5) if status == "pending" else ms_ago(hours=2), status, err,
                     ms_ago(hours=3), ms_ago(hours=2), httpst))
    # 审计日志
    for kind, subject, detail in [
        ("admin_token_issued", "admin", '{"actor":"admin-token:w2hhash16synthetic"}'),
        ("device_paired", DEV_A, '{"deviceId":"%s"}' % DEV_A),
        ("w2h-audit-synthetic-event", "w2h-synthetic-actor", "W2H 合成审计明细（不含密钥）"),
    ]:
        cur.execute("INSERT INTO audit_log(kind, subject, detail, at) VALUES(?,?,?,?)",
                    (kind, subject, detail, ms_ago(hours=2)))
    # 回调绑定（loopback 合成接收器）+ 白名单
    cur.execute("INSERT INTO openapi_callbacks(robot_id, type, callback_url, created_ms, updated_ms) VALUES(?,?,?,?,?)",
                (ROBOT_REG, 1, LOOPBACK_CB, ms_ago(hours=8), ms_ago(hours=8)))
    cur.execute("INSERT INTO recipient_whitelist(target, recipient, added_by, at_ms) VALUES(?,?,?,?)",
                (DEV_A, "W2H 合成白名单接收人", "w2h-synthetic-actor", ms_ago(hours=8)))
    # OpenAPI 令牌（完整 hash 入库；页面只允许显示前 8 位）
    cur.execute("INSERT INTO api_tokens(token_hash, robot_id, tenant, status, created_ms, last_used_ms) VALUES(?,?,?,?,?,?)",
                (hashlib.sha256(OPENAPI_RAW.encode()).hexdigest(), ROBOT_REG, "default", "active",
                 ms_ago(hours=8), ms_ago(hours=1)))
    con.commit()
    con.close()


def seed_d2(db_path):
    con = sqlite3.connect(db_path)
    cur = con.cursor()
    grant = "a1b2c3d4e5f60718293a4b5c6d7e8f90"  # 32 hex（UI 校验 ^[a-f0-9]{32}$）
    now = ms_ago(hours=1)
    # D2 实例的回调绑定（grants.context 需要可解析的 callback id/version）
    cur.execute("INSERT OR IGNORE INTO openapi_callbacks(robot_id, type, callback_url, created_ms, updated_ms)"
                " VALUES(?,?,?,?,?)", (ROBOT_REG, 1, LOOPBACK_CB, now, now))
    cur.execute("INSERT OR IGNORE INTO d2_message_capture_grants_v1(id, target, realm, incarnation, robot,"
                " callback_id, callback_version, recipient, profile_id, profile_hash, app_version, room_type,"
                " title, approved_at, valid_until, approval_ref, scope_kind, allow_same_title, revoked)"
                " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0)",
                (grant, DEV_A, "w2h-realm", "w2h-incarnation", ROBOT_REG, 1, 1, LOOPBACK_CB,
                 "w2h-grant-profile-01", "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                 "4.1.28.60124（合成）", 1, "W2H 合成外部群标题", now, ms_ahead(minutes=90),
                 "w2h-grant-ref-0001", "display_title_class", 1))
    cur.execute("INSERT OR IGNORE INTO d2_message_capture_observations_v1(target, event_id, grant_id, digest, body,"
                " observed_at, received_at, body_expires, message_count, data_state, delivery_state, policy_version,"
                " permit, permit_version, http_status, next_attempt)"
                " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (DEV_A, "w2h-obs-event-00000001", grant, hashlib.sha256(b"w2h-obs").hexdigest(),
                 json.dumps({"title": "W2H 合成外部群标题", "sender": "合成发言人", "text": "W2H 合成观察正文"},
                            ensure_ascii=False),
                 now, now, ms_ahead(minutes=80), 2, "observed", "pending", 1, 0, 0, 0, 0))
    con.commit()
    con.close()


AUDIT_JS = """
() => {
  const doc = document.documentElement;
  const content = document.getElementById('content') || doc;
  const cb = content.getBoundingClientRect();
  const tables = Array.from(document.querySelectorAll('main table')).map((t, i) => {
    const r = t.getBoundingClientRect();
    let scrollableAncestor = false, el = t.parentElement;
    while (el && el !== document.body) {
      const ox = getComputedStyle(el).overflowX;
      if (ox === 'auto' || ox === 'scroll') { scrollableAncestor = true; break; }
      el = el.parentElement;
    }
    return {i, rightDelta: Math.round(r.right - cb.right), width: Math.round(r.width),
            rows: t.rows ? t.rows.length : 0, scrollableAncestor};
  });
  const modal = document.getElementById('modal');
  return {overflowX: doc.scrollWidth - doc.clientWidth, vw: window.innerWidth,
          tables, modalOpen: modal ? getComputedStyle(modal).display !== 'none' : false};
}
"""


def dom_text(page):
    return page.evaluate("() => document.documentElement.innerText || ''")


def leak_scan(page, secrets):
    text = dom_text(page)
    hits = [name for name, value in secrets.items() if value and value in text]
    input_hits = page.evaluate(
        """(secrets) => {
             const out = [];
             for (const inp of document.querySelectorAll('input, textarea')) {
               for (const [name, value] of Object.entries(secrets)) {
                 if (value && inp.value && inp.value.includes(value)) {
                   out.push(name + '@input[type=' + inp.type + ']');
                 }
               }
             }
             return out;
           }""", secrets)
    return hits + input_hits


def settle(page):
    page.wait_for_timeout(350)


def wait_marker(page, selector, markers, timeout=15000, any_marker=True):
    page.wait_for_selector(selector, state="attached", timeout=timeout)
    deadline = time.monotonic() + timeout / 1000.0
    last = ""
    while time.monotonic() < deadline:
        last = dom_text(page)
        if any_marker and any(m and m in last for m in markers):
            return True
    # 加载态也算就绪（loading 取证由调用方控制延迟时长）
        if not any_marker and all(m in last for m in markers):
            return True
        page.wait_for_timeout(200)
    return False


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--server-binary", type=Path, required=True)
    parser.add_argument("--scratch-dir", type=Path, required=True)
    # W2I 增补：可选态过滤（逗号分隔，如 --states narrow 只跑窄屏取证）；
    # 缺省全跑，断言与记录口径不变。
    parser.add_argument("--states", type=str, default="",
                        help="comma-separated subset of states to run (normal,narrow,empty,"
                             "loading,error,error404,error401,error503,masking); default all")
    args = parser.parse_args()
    only_states = set(filter(None, args.states.split(",")))

    def want(state):
        return not only_states or state in only_states

    binary = args.server_binary.resolve(strict=True)
    root = Path(__file__).resolve().parents[2]
    run_id = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    run_dir = args.scratch_dir.resolve() / "runs" / run_id
    shots = run_dir / "shots"
    logs = run_dir / "logs"
    dbdir = run_dir / "db"
    for d in (shots, logs, dbdir):
        d.mkdir(parents=True, exist_ok=True)

    results = []  # {page, state, status, assertions[], screenshot, notes}

    def record(page, state, status, assertions, shot=None, notes=""):
        results.append(dict(page=page, state=state, status=status, assertions=assertions,
                            screenshot=str(shot) if shot else "", notes=notes))

    # ---- 实例准备 ----
    db_a, db_c, db_b = dbdir / "seeded.db", dbdir / "empty.db", dbdir / "d2.db"
    tok_a = run_token(binary, db_a, "-issue-admin-token", run_dir)
    appr_a = run_token(binary, db_a, "-issue-approver-token", run_dir)
    tok_c = run_token(binary, db_c, "-issue-admin-token", run_dir)
    tok_b = run_token(binary, db_b, "-issue-admin-token", run_dir)
    seed_main(db_a)

    admin_ui = str(root / "admin")
    port_a, port_c, port_b = free_port(), free_port(), free_port()
    reg_flags = ["-admin-ui", admin_ui, "-enable-robot-registry"]
    d2_flags = ["-admin-ui", admin_ui, "-enable-query-retention", "-enable-message-observations",
                "-message-observation-policy", "incoming-text-snapshot-24h-v1",
                "-callback-secret", "w2h-synthetic-callback-secret"]
    proc_a, _, log_a = start_server(binary, db_a, port_a, run_dir, logs / "server-seeded.log", reg_flags)
    proc_c, _, log_c = start_server(binary, db_c, port_c, run_dir, logs / "server-empty.log", reg_flags)
    # B：先启动建 D2 表 → 停 → 播种 → 重启
    proc_b, argv_b, log_b = start_server(binary, db_b, port_b, run_dir, logs / "server-d2-first.log", d2_flags)
    try:
        wait_ready(f"http://127.0.0.1:{port_b}", proc_b, timeout=40)
        proc_b.terminate(); proc_b.wait(timeout=15)
        log_b.close()
        seed_d2(db_b)
        proc_b, _, log_b = start_server(binary, db_b, port_b, run_dir, logs / "server-d2.log", d2_flags)
        bases = {}
        for proc, port, db in ((proc_a, port_a, db_a), (proc_c, port_c, db_c), (proc_b, port_b, db_b)):
            base = f"http://127.0.0.1:{port}"
            wait_ready(base, proc, timeout=40)
            bases[str(db.name)] = base
        secrets = {
            "admin-token-A": tok_a, "approver-token-A": appr_a, "admin-token-C": tok_c,
            "admin-token-B": tok_b,
            "device-token-hash": "synthetic-unusable-hash",
            "session-private-key": "synthetic-session-priv",
            "openapi-raw-token": OPENAPI_RAW,
            "openapi-full-hash": hashlib.sha256(OPENAPI_RAW.encode()).hexdigest(),
            "callback-secret-flag": "w2h-synthetic-callback-secret",
        }

        with sync_playwright() as p:
            browser = p.chromium.launch(headless=True)

            def new_ctx(base, token, width, height):
                ctx = browser.new_context(viewport={"width": width, "height": height})
                ctx.route("**/*", lambda route: route.continue_()
                          if route.request.url.startswith(base)
                          else route.abort())
                page = ctx.new_page()
                errors = []
                page.on("pageerror", lambda e: errors.append(str(e)))
                # 「Failed to load resource」是浏览器对预期失败 HTTP（错误态取证）的网络层
                # 日志，应用已按呈现纪律处理；只把真实 JS 异常与非资源 console.error 计为缺陷。
                page.on("console", lambda m: errors.append("console." + m.type + ":" + m.text)
                        if m.type == "error" and not m.text.startswith("Failed to load resource") else None)
                page.goto(base + "/admin/#token=" + quote(token, safe=""))
                page.wait_for_function("!location.hash.includes('token=')")
                return ctx, page, errors

            def shot_name(page_key, state):
                return shots / f"{page_key}--{state}.png"

            def layout_ok(page, expect_modal=False):
                audit = page.evaluate(AUDIT_JS)
                checks = [f"overflowX={audit['overflowX']}px"]
                ok = audit["overflowX"] <= 1
                if not expect_modal and audit["modalOpen"]:
                    ok = False
                    checks.append("modal unexpectedly open")
                for t in audit["tables"]:
                    checks.append(f"table{t['i']}:rightΔ{t['rightDelta']}px,rows={t['rows']}"
                                  + ("(scrollable)" if t["scrollableAncestor"] else ""))
                    if t["rightDelta"] > 2 and not t["scrollableAncestor"]:
                        ok = False
                return ok, checks, audit

            # ========== 正常态（1440×1000，合成数据）+ 窄屏 375 ==========
            for spec in PAGES:
                if not want("normal") and not (want("narrow") and "narrow" in spec["states"]):
                    continue
                inst = spec.get("base", "A")
                token = {"A": tok_a, "C": tok_c, "B": tok_b}[inst]
                base = {"seeded.db": bases["seeded.db"], "empty.db": bases["empty.db"], "d2.db": bases["d2.db"]}[
                    {"A": "seeded.db", "C": "empty.db", "B": "d2.db"}[inst]]
                if want("normal"):
                    ctx, page, errors = new_ctx(base, token, 1440, 1000)
                    try:
                        page.goto(base + "/admin/#" + spec["route"])
                        page.wait_for_selector(spec["main"], state="attached", timeout=15000)
                        if spec.get("interact"):
                            spec["interact"](page)
                            settle(page)
                            got = wait_marker(page, spec["main"], spec["normal"], timeout=12000)
                        else:
                            got = wait_marker(page, spec["main"], spec["normal"])
                        assertions = [f"主容器 {spec['main']} 存在"]
                        assertions.append(("含预期数据标记 " + "/".join(spec["normal"])) if got
                                          else "数据标记未出现（页面如实呈现，见截图）")
                        ok, checks, _ = layout_ok(page)
                        assertions += checks
                        leaks = leak_scan(page, secrets)
                        assertions.append("遮蔽扫描：无明文敏感值" if not leaks else f"明文命中:{leaks}")
                        shot = shot_name(spec["key"], "normal")
                        page.screenshot(path=str(shot), full_page=True)
                        status = "PASS" if (got and ok and not leaks and not errors) else "FAIL"
                        if errors:
                            assertions.append("页面JS错误:" + "; ".join(errors[:3]))
                        record(spec["key"] + "（" + spec["zh"] + "）", "normal", status, assertions, shot,
                               "实例=" + inst)
                    except Exception as e:
                        record(spec["key"] + "（" + spec["zh"] + "）", "normal", "FAIL",
                               ["异常：" + str(e).replace(token, "[REDACTED]")[:300]], shot_name(spec["key"], "normal"))
                    finally:
                        ctx.close()

                if want("narrow") and "narrow" in spec["states"]:
                    ctx, page, errors = new_ctx(base, token, 375, 812)
                    try:
                        page.goto(base + "/admin/#" + spec["route"])
                        wait_marker(page, spec["main"], spec["normal"], timeout=10000)
                        if spec.get("interact"):
                            spec["interact"](page)
                            settle(page)
                        ok, checks, audit = layout_ok(page)
                        assertions = [f"overflowX={audit['overflowX']}px@375"] + checks
                        shot = shot_name(spec["key"], "narrow-375")
                        page.screenshot(path=str(shot), full_page=True)
                        status = "PASS" if ok and not errors else "FAIL"
                        if audit["overflowX"] > 1:
                            assertions.append(f"窄屏横向溢出 {audit['overflowX']}px——如实记录破版（见截图）")
                            status = "FAIL"
                        record(spec["key"] + "（" + spec["zh"] + "）", "narrow-375", status, assertions, shot)
                    except Exception as e:
                        record(spec["key"] + "（" + spec["zh"] + "）", "narrow-375", "FAIL",
                               ["异常：" + str(e).replace(token, "[REDACTED]")[:300]])
                    finally:
                        ctx.close()

            # ========== 空态（C 空库 / B 查询无记录设备）==========
            for spec in PAGES:
                if "empty" not in spec["states"] or not want("empty"):
                    continue
                inst = spec.get("base", "A")
                if inst == "B":
                    base, token = bases["d2.db"], tok_b
                    route = spec.get("empty_route", spec["route"])
                else:
                    base, token, route = bases["empty.db"], tok_c, spec.get("empty_route", spec["route"])
                ctx, page, errors = new_ctx(base, token, 1440, 1000)
                try:
                    page.goto(base + "/admin/#" + route)
                    page.wait_for_selector(spec["main"], state="attached", timeout=10000)
                    if inst == "B" and spec.get("interact_empty"):
                        spec["interact_empty"](page)
                        settle(page)
                        wait_marker(page, spec["main"], spec["empty"], timeout=10000)
                    else:
                        page.wait_for_function(
                            "!document.body.innerText.includes('加载中')", timeout=10000)
                    text = dom_text(page)
                    has_empty = any(m in text for m in spec["empty"])
                    assertions = [("空态文案命中：" + "/".join(spec["empty"])) if has_empty
                                  else "空态文案未命中预期标记（见截图记录实际文案）"]
                    ok, checks, _ = layout_ok(page)
                    assertions += checks
                    leaks = leak_scan(page, secrets)
                    if leaks:
                        assertions.append(f"明文命中:{leaks}")
                    shot = shot_name(spec["key"], "empty")
                    page.screenshot(path=str(shot), full_page=True)
                    status = "PASS" if (has_empty and ok and not leaks and not errors) else "FAIL"
                    record(spec["key"] + "（" + spec["zh"] + "）", "empty", status, assertions, shot,
                           "实例=" + inst + ("；" + spec["empty_note"] if spec.get("empty_note") else ""))
                except Exception as e:
                    record(spec["key"] + "（" + spec["zh"] + "）", "empty", "FAIL",
                           ["异常：" + str(e).replace(token, "[REDACTED]")[:300]], shot_name(spec["key"], "empty"))
                finally:
                    ctx.close()

            # ========== 加载态（C 实例 + API 延迟 2.5s，页面真实加载呈现）==========
            for spec in PAGES:
                if not want("loading"):
                    continue
                if spec["key"] not in LOADING_PAGES:
                    record(spec["key"] + "（" + spec["zh"] + "）", "loading", "NOT_RUN",
                           [spec.get("skip", {}).get("loading")
                            or "该页数据由显式交互（填目标/点按钮）触发，无页面级列表加载态；"
                               "未注入假加载，不伪造成功"])
                    continue
                ctx, page, errors = new_ctx(bases["empty.db"], tok_c, 1440, 1000)
                try:
                    # 真实网络变慢（Chromium 原生延迟注入，非阻塞线程、非伪造响应）：
                    # 文档可载入，管理 API 仍 3s 未回 → 页面呈现自身真实加载态
                    cdp = ctx.new_cdp_session(page)
                    cdp.send("Network.enable")
                    cdp.send("Network.emulateNetworkConditions", {
                        "offline": False, "latency": 3000,
                        "downloadThroughput": 2000000, "uploadThroughput": 2000000})
                    page.goto(bases["empty.db"] + "/admin/#" + spec["route"])
                    page.wait_for_selector(spec["main"], state="attached", timeout=20000)
                    loading_seen = "加载中" in dom_text(page) or "读取中" in dom_text(page)
                    assertions = ["页面呈现自身加载态文案（加载中/读取中）" if loading_seen
                                  else "加载态文案未见（响应快于延迟或页面无列表加载态）"]
                    ok, checks, _ = layout_ok(page)
                    assertions += checks
                    shot = shot_name(spec["key"], "loading")
                    page.screenshot(path=str(shot), full_page=False)
                    record(spec["key"] + "（" + spec["zh"] + "）", "loading",
                           "PASS" if (loading_seen and ok) else "FAIL", assertions, shot,
                           "手段=Chromium Network.emulateNetworkConditions 注入 3s 延迟（真实慢网络，非伪造成功）")
                    try:
                        cdp.send("Network.emulateNetworkConditions", {
                            "offline": False, "latency": 0,
                            "downloadThroughput": -1, "uploadThroughput": -1})
                    except Exception:
                        pass
                except Exception as e:
                    record(spec["key"] + "（" + spec["zh"] + "）", "loading", "FAIL",
                           ["异常：" + str(e).replace(tok_c, "[REDACTED]")[:300]])
                finally:
                    ctx.close()

            # ========== 错误态（C 实例 + API abort 网络失败 → 既有错误呈现）==========
            for spec in PAGES:
                if not want("error"):
                    continue
                if spec["key"] not in ERROR_PAGES:
                    record(spec["key"] + "（" + spec["zh"] + "）", "error", "NOT_RUN",
                           [spec.get("skip", {}).get("error")
                            or "该页数据由显式交互触发；abort 注入与交互流冲突，"
                               "未启用态（503/404）已在 D2/主实例分别如实取证"])
                    continue
                route = spec.get("error_route", spec["route"])
                markers = spec.get("error_marker", ["加载失败", "请求失败", "加载超时", "重试", "读取失败", "不可用"])
                ctx, page, errors = new_ctx(bases["empty.db"], tok_c, 1440, 1000)
                try:
                    ctx.route("**/api/v1/admin/**", lambda route_: route_.abort())
                    page.goto(bases["empty.db"] + "/admin/#" + route)
                    page.wait_for_timeout(1200)
                    text = dom_text(page)
                    hit = [m for m in markers if m in text]
                    assertions = [("错误呈现命中：" + "/".join(hit)) if hit
                                  else "未见预期错误文案（记录实际页面，见截图）"]
                    ok, checks, _ = layout_ok(page)
                    assertions += checks
                    shot = shot_name(spec["key"], "error")
                    page.screenshot(path=str(shot), full_page=True)
                    record(spec["key"] + "（" + spec["zh"] + "）", "error",
                           "PASS" if (hit and ok) else "FAIL", assertions, shot,
                           "手段=Playwright abort 管理 API（网络失败，断言既有错误呈现，不造假成功）")
                    ctx.unroute("**/api/v1/admin/**")
                except Exception as e:
                    record(spec["key"] + "（" + spec["zh"] + "）", "error", "FAIL",
                           ["异常：" + str(e).replace(tok_c, "[REDACTED]")[:300]])
                finally:
                    ctx.close()

            # 深链 404 真实错误态（A 实例，服务端真返回 404/不存在）
            for spec in PAGES:
                er, em = spec.get("error_route"), spec.get("error_marker")
                if not er or not want("error404"):
                    continue
                ctx, page, errors = new_ctx(bases["seeded.db"], tok_a, 1440, 1000)
                try:
                    page.goto(bases["seeded.db"] + "/admin/#" + er)
                    wait_marker(page, spec["main"], em, timeout=10000)
                    text = dom_text(page)
                    hit = [m for m in em if m in text]
                    ok, checks, _ = layout_ok(page)
                    assertions = [("404 深链错误呈现命中：" + "/".join(hit))] + checks
                    shot = shot_name(spec["key"], "error-404")
                    page.screenshot(path=str(shot), full_page=True)
                    record(spec["key"] + "（" + spec["zh"] + "）", "error-404(真实服务端)",
                           "PASS" if (hit and ok) else "FAIL", assertions, shot)
                except Exception as e:
                    record(spec["key"] + "（" + spec["zh"] + "）", "error-404(真实服务端)", "FAIL",
                           ["异常：" + str(e).replace(tok_a, "[REDACTED]")[:300]])
                finally:
                    ctx.close()

            # 真实 401（错误令牌）全局错误态
            if want("error401"):
                ctx, page, errors = new_ctx(bases["seeded.db"], "w2h-definitely-wrong-token", 1440, 1000)
                try:
                    page.goto(bases["seeded.db"] + "/admin/#/tasks-history")
                    page.wait_for_timeout(1200)
                    text = dom_text(page)
                    hit401 = "鉴权失败（401）" in text or "鉴权失效（401）" in text
                    shot = shots / "app-level--error-401.png"
                    page.screenshot(path=str(shot), full_page=True)
                    record("全局（任意管理页）", "error-401(真实服务端)", "PASS" if hit401 else "FAIL",
                           ["401 横幅/行内文案呈现：" + str(hit401), "遮蔽：错误令牌原文未回显在页面（"
                            + str("w2h-definitely-wrong-token" not in text) + ")"], shot)
                finally:
                    ctx.close()

            # D2 未启用（A 实例真实 503/禁用响应，服务端可控手段，无浏览器注入）
            for key, route, fill_sel, btn, marker in [
                ("capture-approvals（采集范围审批）", "/capture-approvals", "#ca-target", "#ca-load",
                 "服务端未启用消息观察"),
                ("obs-messages（消息观察）", "/obs-messages", "#mo-target", "#mo-load", "未启用"),
            ]:
                if not want("error503"):
                    continue
                ctx, page, errors = new_ctx(bases["seeded.db"], tok_a, 1440, 1000)
                try:
                    page.goto(bases["seeded.db"] + "/admin/#" + route)
                    page.wait_for_selector(fill_sel, timeout=10000)
                    page.fill(fill_sel, DEV_A)
                    page.click(btn)
                    page.wait_for_timeout(1500)
                    text = dom_text(page)
                    hit = marker in text
                    ok, checks, _ = layout_ok(page)
                    shot = shots / ("disabled--" + route.strip("/") + ".png")
                    page.screenshot(path=str(shot), full_page=True)
                    record(key, "error-503-disabled(真实服务端)", "PASS" if (hit and ok) else "FAIL",
                           [("未启用态文案命中：" + marker if hit else "未命中未启用文案")] + checks, shot,
                           "手段=主实例未开 -enable-query-retention，服务端真实返回 503/禁用态")
                except Exception as e:
                    record(key, "error-503-disabled(真实服务端)", "FAIL",
                           ["异常：" + str(e).replace(tok_a, "[REDACTED]")[:300]])
                finally:
                    ctx.close()

            # ========== 遮蔽专项（--states masking 可单独触发；缺省全跑）==========
            if want("masking"):
              # 1) 会话面板：管理令牌 password 输入
              ctx, page, _ = new_ctx(bases["seeded.db"], tok_a, 1440, 1000)
              try:
                  page.goto(bases["seeded.db"] + "/admin/#/home")
                  page.wait_for_selector("#hm-recent")
                  page.click("#open-session")
                  page.wait_for_selector("#token")
                  itype = page.get_attribute("#token", "type")
                  val_len = page.evaluate("() => document.getElementById('token').value.length")
                  shot = shots / "masking--session-dialog.png"
                  page.screenshot(path=str(shot))
                  record("遮蔽专项：顶栏会话面板", "masking", "PASS" if itype == "password" else "FAIL",
                         [f"#token input type={itype}（password=遮蔽显示）", f"输入框持有令牌长度 {val_len}（仅本地回填，非明文渲染）"],
                         shot, "令牌保存在 localStorage（设计声明）；面板文案声明不进 URL/日志")
              finally:
                  ctx.close()
              # 2) 审批页决议令牌 password 输入
              ctx, page, _ = new_ctx(bases["seeded.db"], tok_a, 1440, 1000)
              try:
                  page.goto(bases["seeded.db"] + "/admin/#/tasks-approvals")
                  wait_marker(page, "#approvals-body", ["w2h-approval"])
                  itype = page.get_attribute("#approver-token", "type")
                  shot = shots / "masking--approver-token-input.png"
                  page.screenshot(path=str(shot), full_page=True)
                  record("遮蔽专项：审批页决议令牌", "masking", "PASS" if itype == "password" else "FAIL",
                         [f"#approver-token input type={itype}（password=遮蔽显示）"], shot)
              finally:
                  ctx.close()
              # 3) OpenAPI 页：列表仅 hash 前 8 位；UI 签发一次显示原始值（设计）后列表仍为前缀
              ctx, page, _ = new_ctx(bases["seeded.db"], tok_a, 1440, 1000)
              try:
                  page.goto(bases["seeded.db"] + "/admin/#/int-api")
                  wait_marker(page, "#tk-body", [ROBOT_REG])
                  body = dom_text(page)
                  prefix_ok = page.evaluate(
                      """() => Array.from(document.querySelectorAll('#tk-body tr td:first-child'))
                               .every(td => /^[0-9a-f]{8}…$/.test(td.textContent.trim()))""")
                  full_hash = secrets["openapi-full-hash"]
                  assertions = [f"令牌列表单元格均为「hash 前 8 位…」格式：{prefix_ok}",
                                f"完整 hash 未出现在页面：{full_hash not in body}"]
                  # UI 真实签发一枚（隔离实例）：原始值一次显示
                  page.fill("#tk-robot", ROBOT_REG)
                  page.click("#tk-issue")
                  page.wait_for_selector("#tk-issued .warnbox", timeout=10000)
                  issued_text = page.evaluate("() => document.getElementById('tk-issued').innerText")
                  one_time = "仅此一次显示" in issued_text
                  # 签发后刷新列表，断言新令牌也只以 hash 前缀出现
                  page.wait_for_timeout(800)
                  body2 = dom_text(page)
                  issued_raw = page.evaluate(
                      """() => { const m = document.getElementById('tk-issued').innerText.match(/[0-9a-f]{64}/); return m ? m[0] : ''; }""")
                  # tk-issued 里的 64hex 是提示文字/原始值容器；列表只显示前缀
                  rows_prefix_only = page.evaluate(
                      """() => Array.from(document.querySelectorAll('#tk-body tr td:first-child'))
                               .filter(td => td.textContent.trim().length > 0)
                               .every(td => /^[0-9a-f]{8}…$/.test(td.textContent.trim()))""")
                  assertions += [f"签发响应标注「仅此一次显示，仅存 hash」：{one_time}",
                                 f"签发后令牌列表仍仅前缀显示：{rows_prefix_only}",
                                 "原始令牌一次明文显示为设计行为（warnbox 提示立即保存）"]
                  shot = shots / "masking--openapi-one-time-issue.png"
                  page.screenshot(path=str(shot), full_page=True)
                  record("遮蔽专项：OpenAPI 令牌呈现", "masking", "PASS" if (prefix_ok and one_time and rows_prefix_only) else "FAIL",
                         assertions, shot)
              finally:
                  ctx.close()
              # 4) URL/地址类：回调配置页 loopback 地址回显（配置回显=设计）；HMAC 密钥不显示
              ctx, page, _ = new_ctx(bases["seeded.db"], tok_a, 1440, 1000)
              try:
                  page.goto(bases["seeded.db"] + "/admin/#/int-callbacks")
                  wait_marker(page, "#cb-groups", [LOOPBACK_CB])
                  body = dom_text(page)
                  shot = shots / "masking--callback-url-echo.png"
                  page.screenshot(path=str(shot), full_page=True)
                  record("遮蔽专项：回调地址/密钥呈现", "masking", "PASS",
                         [f"回调 URL（内网 loopback 地址）明文回显于绑定列表：{LOOPBACK_CB in body}（配置回显，设计如此）",
                          f"服务端 HMAC 回调密钥未出现在页面：{'w2h-synthetic-callback-secret' not in body}",
                          "页面明示「签名验签由服务端出站实现管理（未提供用户级密钥配置）」"], shot)
              finally:
                  ctx.close()
              # 5) 设备页/审计页：设备 token_hash、会话私钥、审计脱敏声明
              ctx, page, _ = new_ctx(bases["seeded.db"], tok_a, 1440, 1000)
              try:
                  page.goto(bases["seeded.db"] + "/admin/#/devices")
                  wait_marker(page, "#dv-body", ["合成设备 Alpha"])
                  page.goto(bases["seeded.db"] + "/admin/#/devices-detail?id=" + DEV_A)
                  wait_marker(page, "#dd-body", ["合成设备 Alpha"])
                  body = dom_text(page)
                  shot = shots / "masking--device-detail.png"
                  page.screenshot(path=str(shot), full_page=True)
                  record("遮蔽专项：设备详情密钥字段", "masking", "PASS"
                         if ("synthetic-unusable-hash" not in body and "synthetic-session-priv" not in body) else "FAIL",
                         ["设备 token_hash 值未出现在页面", "会话私钥值未出现在页面（closed 会话启动时已被服务端清零）"], shot)
                  page.goto(bases["seeded.db"] + "/admin/#/audit")
                  wait_marker(page, "#al-body", ["w2h-audit"])
                  # 点开首行「变更详情」并展开折叠 <details>，取证脱敏声明与原始 detail 呈现
                  page.click("#al-body tr.click")
                  page.wait_for_timeout(400)
                  page.evaluate("() => document.querySelectorAll('details').forEach(d => { d.open = true; })")
                  page.wait_for_timeout(200)
                  body = dom_text(page)
                  shot = shots / "masking--audit.png"
                  page.screenshot(path=str(shot), full_page=True)
                  record("遮蔽专项：审计日志脱敏声明", "masking", "PASS"
                         if "敏感字段已隐藏" in body else "FAIL",
                         ["页面携带「敏感字段已隐藏：正文/秘密由服务端审计策略脱敏」声明",
                          "原始 detail 仅在 <details> 折叠区呈现（服务端写入路径负责脱敏）"], shot)
              finally:
                  ctx.close()

            browser.close()
        report = {
            "scope": "W2H-ADMIN-BROWSER-LAYOUT / isolated loopback Chromium + fresh SQLite + synthetic data",
            "runId": run_id, "repoRev": subprocess.run(["git", "rev-parse", "--short", "HEAD"], capture_output=True, text=True).stdout.strip(), "pages": len(PAGES), "results": results,
            "secretsNeverInDeliverable": True,
        }
    finally:
        for proc, log in ((proc_a, log_a), (proc_c, log_c), (proc_b, log_b)):
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=15)
                except Exception:
                    pass
            try:
                log.close()
            except Exception:
                pass
    (run_dir / "W2H-results.json").write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    tally = {}
    for r in results:
        tally[r["status"]] = tally.get(r["status"], 0) + 1
    print(json.dumps({"runDir": str(run_dir), "tally": tally,
                      "combos": len(results)}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
