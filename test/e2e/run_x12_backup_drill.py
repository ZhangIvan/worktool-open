#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""X12 备份恢复隔离演练（V2 合同 §十二.X12 / test/e2e 车道）。

对 v8~v11 迁移后时代的真实库（server 二进制 -issue-admin-token 自建 → python
直写播种业务行，播种口径与 test/e2e/run_cross_e2e.py 同纪律）执行完整闭环：

  S1 主演练（v11 源库）
    构建（BuildRevision ldflags 注入）→ 源库播种（含在途 dispatched/batch/
    outbox pending due/receipt/撤销记录）→ 源实例运行中**在线备份**
    （wt-backup = VACUUM INTO 成套快照）→ 灾难注入（硬杀源实例 + 备份后写入：
    撤销/新 receipt/新幂等键/新指令 + 半迁移破坏 → 源库形状门拒绝启动）→
    全新隔离目录恢复（wt-backup -restore）→ 恢复实例启动（loopback、
    **回调默认禁**）→ 观察窗零外发断言（outbox 逐行不动/零新指令/零会话/
    cron 不触发）→ 一致性核对（schema 1..11 成套/表计数/关键行/manifest 哈希）→
    RTO（恢复→healthz）与 RPO（备份后写入丢失清单+墙钟窗口）实测。
  S1-R 回滚倒退可见性：恢复副本缺备份后撤销/receipt/幂等键 → 逐项断言
    “倒退可见”（状态回退到备份时点，不静默、可对账；重放行为另由
    server/internal/backup/rollback_regression_test.go 在隔离副本钉死）。
  S3 时代演练（v7 旧布局快照）：v7 源 → 备份（manifest schema=1..7）→ 注入
    真半迁移（登记 v8 + 异形 batch_id 列）→ 源启动被形状门拒 → 恢复 →
    当前二进制在恢复副本上完成 v8-v11 迁移 → 启动 + 业务行完好。
  S4 配套文件引用一致性：x12_check_deployment_refs.py 对恢复部署目录
    （含演示 TLS 证书/密钥对）正反例。
  LINUX 单列：交叉编译产物（GOOS=linux GOARCH=amd64）记录哈希后如实
    NOT_RUN——Windows 容器无法执行 Linux ELF，目标 OS 启动/运行须在 Linux
    环境单列复跑（不宣称 Linux 通过）。

退出码：0 = 全部断言通过；1 = 断言失败；2 = 环境错误。
证据：--out-dir 下 evidence.json + 各日志/清单/部署描述符（每次运行必须使用
全新目录，不与其他任务复用）。

用法：python test/e2e/run_x12_backup_drill.py --repo-root PATH --out-dir PATH
      [--observe-seconds 20] [--skip-linux-build]
"""

import argparse
import hashlib
import json
import os
import socket
import sqlite3
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")

# ---- 证据收集 ----

EVIDENCE = {"schema": "x12-drill/1", "assertions": [], "artifacts": {}}
FAILURES = []


def now_utc_iso():
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds")


def record(node, value):
    parts = node.split(".")
    cur = EVIDENCE
    for p in parts[:-1]:
        cur = cur.setdefault(p, {})
    cur[parts[-1]] = value


def check(name, ok, detail=""):
    EVIDENCE["assertions"].append({"name": name, "ok": bool(ok), "detail": str(detail)[:2000]})
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f" — {detail}" if detail and not ok else ""))
    if not ok:
        FAILURES.append(name)
    return bool(ok)


def phase(title):
    print(f"\n=== {title} ===")


# ---- 基础工具 ----

def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def http_get(url, headers=None, timeout=5):
    req = urllib.request.Request(url, headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, resp.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")


class ServerProc:
    """server 二进制托管：stdout 逐行落日志文件，等待 listening 行/健康检查。"""

    def __init__(self, binary, db_path, port, log_path, extra_args=()):
        self.log_path = log_path
        self.args = [binary, "-listen", f"127.0.0.1:{port}", "-db", str(db_path), *extra_args]
        self.log_lines = []
        self._fh = open(log_path, "w", encoding="utf-8")
        self.proc = subprocess.Popen(
            self.args, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            text=True, encoding="utf-8", errors="replace",
        )
        self._reader = threading.Thread(target=self._pump, daemon=True)
        self._reader.start()

    def _pump(self):
        for line in self.proc.stdout:
            line = line.rstrip("\n")
            self.log_lines.append(line)
            self._fh.write(line + "\n")
            self._fh.flush()

    def wait_listening(self, port, timeout=40):
        deadline = time.time() + timeout
        while time.time() < deadline:
            if any("listening on" in l for l in self.log_lines):
                status, _ = http_get(f"http://127.0.0.1:{port}/healthz")
                if status == 200:
                    return True
            if self.proc.poll() is not None:
                return False
            time.sleep(0.2)
        return False

    def stop(self, timeout=10):
        """硬杀（terminate=Windows TerminateProcess）——灾难演练的拟真形态；
        恢复语义由 WAL 自恢复保证（演练证据的一部分）。"""
        if self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout)
            except subprocess.TimeoutExpired:
                self.proc.kill()
                self.proc.wait(timeout)
        self._reader.join(timeout=2)
        self._fh.write(f"[exit={self.proc.returncode}]\n")
        self._fh.close()


def run_capture(args, cwd=None, timeout=180, env_extra=None):
    env = os.environ.copy()
    if env_extra:
        env.update(env_extra)
    p = subprocess.run(args, capture_output=True, text=True, encoding="utf-8",
                       errors="replace", cwd=cwd, timeout=timeout, env=env)
    return p.returncode, p.stdout, p.stderr


def sql_exec(db_path, statements):
    """直写播种/注入（bootstrap，非协议行为；与 run_cross_e2e.py 同纪律）。"""
    conn = sqlite3.connect(str(db_path), timeout=10)
    conn.execute("PRAGMA busy_timeout=5000")
    try:
        for stmt in statements:
            conn.execute(stmt)
        conn.commit()
    finally:
        conn.close()


def sql_rows(db_path, query, params=()):
    conn = sqlite3.connect(str(db_path), timeout=10)
    conn.execute("PRAGMA busy_timeout=5000")
    try:
        return conn.execute(query, params).fetchall()
    finally:
        conn.close()


def table_counts(db_path):
    names = [r[0] for r in sql_rows(
        db_path, "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name")]
    return {n: sql_rows(db_path, f'SELECT count(*) FROM "{n}"')[0][0] for n in names}


# ---- 构建阶段 ----

def build_all(repo, out_dir, skip_linux):
    phase("P0 构建（BuildRevision 注入 + Linux 交叉编译单列）")
    server_dir = repo / "server"
    rev = run_capture(["git", "rev-parse", "HEAD"], cwd=str(repo))[1].strip()
    build_time = now_utc_iso()
    ldflags = (
        f"-X 'cn.worktool.open/server/internal/admin.BuildVersion=x12-drill' "
        f"-X 'cn.worktool.open/server/internal/admin.BuildRevision={rev}' "
        f"-X 'cn.worktool.open/server/internal/admin.BuildTime={build_time}'"
    )
    bin_dir = out_dir / "bin"
    bin_dir.mkdir(parents=True, exist_ok=True)
    server_exe = bin_dir / "server.exe"
    backup_exe = bin_dir / "wt-backup.exe"
    rc, _, err = run_capture(["go", "build", "-ldflags", ldflags, "-o", str(server_exe), "./cmd/server"], cwd=str(server_dir), timeout=600)
    if rc != 0:
        print(err)
        sys.exit(2)
    rc, _, err = run_capture(["go", "build", "-o", str(backup_exe), "./cmd/wt-backup"], cwd=str(server_dir), timeout=600)
    if rc != 0:
        print(err)
        sys.exit(2)
    record("build.serverRevisionInjected", rev)
    record("build.serverSha256", sha256_file(server_exe))
    record("build.backupToolSha256", sha256_file(backup_exe))

    if not skip_linux:
        linux_dir = out_dir / "bin-linux"
        linux_dir.mkdir(parents=True, exist_ok=True)
        for name, pkg in (("server-linux-amd64", "./cmd/server"), ("wt-backup-linux-amd64", "./cmd/wt-backup")):
            rc, _, err = run_capture(
                ["go", "build", "-ldflags", ldflags, "-o", str(linux_dir / name), pkg],
                cwd=str(server_dir), timeout=600,
                env_extra={"GOOS": "linux", "GOARCH": "amd64", "CGO_ENABLED": "0"},
            )
            if rc != 0:
                print(err)
                sys.exit(2)
            record(f"linux.{name}.sha256", sha256_file(linux_dir / name))
        record("linux.status", "NOT_RUN")
        record("linux.reason", (
            "交叉编译产物仅记录哈希；Windows 容器无法执行 Linux ELF。目标 OS 启动/运行"
            "须在 Linux 环境（物理机/容器/WSL2，SQLite 文件路径 + 本演练同流程）单列复跑，"
            "不因交叉编译成功宣称 Linux 通过（合同 §十二.X12 原文口径）。"
        ))
    return server_exe, backup_exe, rev


# ---- S1 主演练 ----

def seed_static(db_path, now_ms):
    """播种阶段 A（源实例未运行）：v11 时代形态的静态业务面。"""
    stmts = [
        # 设备：active / 备份后将被吊销 / 备份前已吊销
        "INSERT INTO devices(device_id,robot_id,device_name,ed25519_public_key,token_hash,token_version,status,epoch,paired_at,updated_at) VALUES "
        f"('x12-dev-active',NULL,'active-dev','pk-a','th-a',1,'active',3,{now_ms},{now_ms}),"
        f"('x12-dev-torevoke',NULL,'torevoke-dev','pk-b','th-b',1,'active',0,{now_ms},{now_ms}),"
        f"('x12-dev-revoked',NULL,'revoked-dev','pk-c','th-c',1,'revoked',0,{now_ms},{now_ms})",
        # 指令：queued / 终态 / 批次两行（batch_id+child_key = v8 批量合同形态）
        "INSERT INTO commands(command_id,target,command_type,payload,state,epoch,seq,event_id,risk_class,dry_run,created_at,batch_id,child_key,revision,sort_key) VALUES "
        f"('x12-cmd-queued','x12-dev-active',303,'{{\"type\":303}}','queued',0,0,'','L2',0,{now_ms},'','',0,0),"
        f"('x12-cmd-done','x12-dev-active',303,'{{\"type\":303}}','succeeded',3,7,'','L2',0,{now_ms - 60000},'','',2,0),"
        f"('x12-cmd-b1','x12-dev-active',203,'{{\"type\":203}}','queued',0,0,'','L2',0,{now_ms},'x12-batch-1','k1',0,0),"
        f"('x12-cmd-b2','x12-dev-active',206,'{{\"type\":206}}','queued',0,0,'','L2',0,{now_ms},'x12-batch-1','k2',0,0)",
        f"INSERT INTO batches(batch_id,tenant,actor,note,rows_json,row_count,status,created_ms) VALUES "
        f"('x12-batch-1','default','x12-actor','x12 drill batch','[]',2,'open',{now_ms})",
        # outbox：pending 且到期（若误配回调会被立即投递——零外发断言的探针）+ 已投递行
        "INSERT INTO outbox(command_id,kind,payload,attempts,next_attempt,status,last_error,created_at,updated_at,http_status) VALUES "
        f"('x12-cmd-done','exec_result','{{\"commandId\":\"x12-cmd-done\"}}',0,{now_ms - 1000},'pending','',{now_ms},{now_ms},NULL),"
        f"('x12-cmd-done','report','{{\"kind\":\"report\"}}',1,{now_ms - 5000},'delivered','',{now_ms - 5000},{now_ms - 4000},200)",
        # 幂等键 / 入向 receipt / 墓碑 / 审批 / cron（未来触发 + 逾期但停用）
        "INSERT INTO idempotency_keys(key,params_hash,command_id,response,created_at) VALUES "
        f"('default|x12-actor|send.text|seed-1','h1','x12-cmd-queued','',{now_ms})",
        "INSERT INTO inbound_events(device_id,event_id,payload_digest,receipt,at) VALUES "
        f"('x12-dev-active','x12-ev-1','dg-1','rc-1',{now_ms})",
        "INSERT INTO tombstones(command_id,event_id,final_state,terminal_at,purge_after) VALUES "
        f"('x12-cmd-done','','succeeded',{now_ms - 60000},{now_ms + 7 * 86400000})",
        "INSERT INTO approvals(approval_id,tenant,actor,target,command_type,params_digest,risk_class,status,approver,reason,recurring,created_ms,decided_ms) VALUES "
        f"('x12-appr-1','default','x12-actor','x12-dev-active',303,'pd','L2','approved','x12-approver','drill','1',{now_ms - 60000},{now_ms - 50000})",
        "INSERT INTO cron_jobs(job_id,name,tenant,actor,target,command_type,payload,cron_expr,risk_class,approval_id,enabled,last_fire_ms,next_fire_ms,last_command_id,created_ms,timezone) VALUES "
        f"('x12-cron-future','future','default','x12-actor','x12-dev-active',303,'{{\"type\":303}}','5 4 * * *','L2','x12-appr-1',1,NULL,{now_ms + 3600000},'',{now_ms},'UTC'),"
        f"('x12-cron-paused','paused','default','x12-actor','x12-dev-active',303,'{{\"type\":303}}','7 4 * * *','L2','x12-appr-1',0,NULL,{now_ms - 3600000},'',{now_ms},'Asia/Shanghai')",
        # 令牌：active 机器人令牌 + 备份前已吊销令牌
        "INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms,last_used_ms,scope,expires_ms,rotated_from) VALUES "
        f"('x12-tok-bot','v1:x12-robot-1','default','active',{now_ms},NULL,'robot',NULL,''),"
        f"('x12-tok-revoked','v1:x12-robot-2','default','revoked',{now_ms - 60000},NULL,'robot',NULL,'')",
    ]
    sql_exec(db_path, stmts)


def scenario_s1(server_exe, backup_exe, out_dir, rev, observe_seconds):
    phase("S1 主演练：v11 源库在线备份 → 灾难 → 隔离恢复 → 零外发观察")
    s1 = out_dir / "s1"
    src_dir = s1 / "src"
    src_dir.mkdir(parents=True, exist_ok=True)
    src_db = src_dir / "worktool.db"

    # 1) 源库自建（真实二进制创建并迁移到 v11；-issue-admin-token 干净退出——
    #    令牌 hash 行随后随快照进入恢复副本，恢复实例零改写即可鉴权）。
    rc, out, err = run_capture([str(server_exe), "-db", str(src_db), "-issue-admin-token"], timeout=60)
    if rc != 0 or "ADMIN_TOKEN=" not in out:
        print(out, err)
        sys.exit(2)
    admin_token = out.split("ADMIN_TOKEN=", 1)[1].splitlines()[0].strip()
    record("s1.bootstrap.schemaVersions",
           [r[0] for r in sql_rows(src_db, "SELECT version FROM schema_migrations ORDER BY version")])

    now_ms = int(time.time() * 1000)
    seed_static(src_db, now_ms)

    # 2) 源实例运行（loopback、回调禁）。
    port = free_port()
    src_proc = ServerProc(server_exe, src_db, port, s1 / "source-server.log")
    if not src_proc.wait_listening(port):
        print("\n".join(src_proc.log_lines))
        sys.exit(2)
    record("s1.sourceOnline", True)

    # 3) 在途指令在源实例启动后播种（源实例的启动恢复不会再跑、不会翻状态；
    #    恢复实例启动时才翻 execution_unknown——恢复时点语义的行为对照）。
    ack_future = int(time.time() * 1000) + 300_000
    sql_exec(src_db, [
        "INSERT INTO commands(command_id,target,command_type,payload,state,epoch,seq,event_id,risk_class,dry_run,created_at,dispatched_at,ack_deadline,batch_id,child_key,revision,sort_key) VALUES "
        f"('x12-cmd-dispatched','x12-dev-active',303,'{{\"type\":303}}','dispatched',3,5,'','L2',0,{now_ms - 1000},{now_ms},{ack_future},'','',1,0)",
    ])

    # 4) 在线备份（源实例保持运行——WAL 并发读不阻断）。
    snap = s1 / "snap.db"
    t0 = time.time()
    rc, out, err = run_capture([str(backup_exe), "-db", str(src_db), "-out", str(snap)], timeout=120)
    backup_secs = round(time.time() - t0, 3)
    if rc != 0:
        print(out, err)
        sys.exit(2)
    record("s1.backup.wallSeconds", backup_secs)
    manifest = json.loads((Path(str(snap) + ".manifest.json")).read_text(encoding="utf-8"))
    record("s1.backup.manifest", {
        "startedAt": manifest["backupStartedAt"], "finishedAt": manifest["backupFinishedAt"],
        "sha256": manifest["snapshot"]["sha256"], "schema": manifest["snapshot"]["schemaMigrations"],
        "sourceJournalMode": manifest["source"]["journalMode"],
        "sourceWalBytes": manifest["source"].get("walSizeBytes"),
        "sourceShmBytes": manifest["source"].get("shmSizeBytes"),
        "tableCounts": manifest["snapshot"]["tableCounts"],
    })
    check("S1.backup.onlineWhileSourceRunning", True,
          f"源实例运行中备份成功 wall={backup_secs}s journal={manifest['source']['journalMode']} "
          f"wal={manifest['source'].get('walSizeBytes')}B shm={manifest['source'].get('shmSizeBytes')}B")
    check("S1.backup.schemaSetComplete",
          manifest["snapshot"]["schemaMigrations"] == list(range(1, 12)),
          str(manifest["snapshot"]["schemaMigrations"]))
    # 备份时点关键行快照（源实例此后空闲，快照内容=此刻源库状态）。
    at_backup = {
        "commands": sql_rows(src_db, "SELECT command_id,state FROM commands ORDER BY command_id"),
        "outbox": sql_rows(src_db, "SELECT id,status,attempts,http_status,next_attempt,updated_at FROM outbox ORDER BY id"),
        "cron": sql_rows(src_db, "SELECT job_id,enabled,next_fire_ms,last_command_id FROM cron_jobs ORDER BY job_id"),
    }
    record("s1.atBackup.commandStates", at_backup["commands"])

    # 5) 灾难：硬杀源实例 + 备份后写入（撤销/新 receipt/新幂等键/新指令）+ 半迁移破坏。
    src_proc.stop()
    disaster_ms = int(time.time() * 1000)
    sql_exec(src_db, [
        f"UPDATE devices SET status='revoked', updated_at={disaster_ms} WHERE device_id='x12-dev-torevoke'",
        "UPDATE api_tokens SET status='revoked' WHERE token_hash='x12-tok-bot'",
        f"INSERT INTO inbound_events(device_id,event_id,payload_digest,receipt,at) VALUES ('x12-dev-active','x12-ev-2','dg-2','rc-2',{disaster_ms})",
        f"INSERT INTO idempotency_keys(key,params_hash,command_id,response,created_at) VALUES ('default|x12-actor|send.text|seed-2','h2','x12-cmd-post','',{disaster_ms})",
        "INSERT INTO commands(command_id,target,command_type,payload,state,epoch,seq,event_id,risk_class,dry_run,created_at,batch_id,child_key,revision,sort_key) VALUES "
        f"('x12-cmd-post','x12-dev-active',303,'{{\"type\":303}}','queued',0,0,'','L2',0,{disaster_ms},'','',0,0)",
        # 半迁移破坏：v11 已登记但 v8 属主对象被库外直插破坏（sort_key 列被夺）——
        # 现行每次 Open 的形状终检必须拒绝启动。
        "ALTER TABLE commands DROP COLUMN sort_key",
    ])
    record("s1.disasterAt", now_utc_iso())

    # 6) 受灾区启动尝试：形状门必须拒绝（只换二进制/只复制主 DB 都救不回）。
    boot_port = free_port()
    rc, out, err = run_capture([str(server_exe), "-listen", f"127.0.0.1:{boot_port}", "-db", str(src_db)], timeout=60)
    (s1 / "source-boot-after-disaster.log").write_text(out + err, encoding="utf-8")
    check("S1.disaster.sourceRefusesToBoot", rc != 0 and "形状校验失败" in (out + err),
          f"exit={rc} err={(err or out).strip()[:300]}")

    # 7) 隔离恢复（全新目录）+ 启动 → RTO。
    restore_dir = s1 / "restore"
    restore_db = restore_dir / "worktool.db"
    rto_t0 = time.time()
    rc, out, err = run_capture([str(backup_exe), "-restore", str(snap), "-to", str(restore_db)], timeout=120)
    if rc != 0:
        print(out, err)
        sys.exit(2)
    restore_place_secs = round(time.time() - rto_t0, 3)
    # 恢复副本放置后、启动前：与快照逐字节一致（哈希=manifest）。
    check("S1.restore.placedBytesEqualSnapshot", sha256_file(restore_db) == manifest["snapshot"]["sha256"])
    r_port = free_port()
    r_proc = ServerProc(server_exe, restore_db, r_port, s1 / "restore-server.log")
    if not r_proc.wait_listening(r_port):
        print("\n".join(r_proc.log_lines))
        r_proc.stop()
        sys.exit(2)
    rto_secs = round(time.time() - rto_t0, 3)
    record("s1.restore.rtoSeconds", rto_secs)
    record("s1.restore.placeSeconds", restore_place_secs)
    check("S1.restore.bootClean", True, f"放置 {restore_place_secs}s + 启动到 healthz 200，RTO={rto_secs}s")

    # 8) 零外发断言（配置面）：恢复实例必须回调禁（listening 行回显）。
    listen_line = next((l for l in r_proc.log_lines if "listening on" in l), "")
    check("S1.restore.callbackDisabled", "callback=disabled" in listen_line, listen_line)

    # 9) 观察窗（outbox 轮询 250ms / cron 15s / TTL 10s 均覆盖）。
    observe_started = time.time()
    healthy = True
    while time.time() - observe_started < observe_seconds:
        status, _ = http_get(f"http://127.0.0.1:{r_port}/healthz")
        if status != 200:
            healthy = False
        time.sleep(2)
    check("S1.observe.healthy", healthy)

    # BuildRevision 一致性（只读端点；令牌行随快照进入副本，零改写鉴权）。
    status, body = http_get(f"http://127.0.0.1:{r_port}/api/v1/admin/server-version",
                            headers={"Authorization": f"Bearer {admin_token}"})
    ver = json.loads(body) if status == 200 else {}
    check("S1.restore.buildRevisionInjected", status == 200 and ver.get("revision") == rev,
          f"status={status} body={body[:200]}")
    record("s1.restore.serverVersion", ver)

    r_proc.stop()
    record("s1.observe.seconds", observe_seconds)

    # 10) 恢复副本一致性核对（基准=快照时点，而非受灾后的源库）。
    manifest_counts = manifest["snapshot"]["tableCounts"]
    restored_counts = table_counts(restore_db)
    check("S1.consistency.schemaSet",
          [r[0] for r in sql_rows(restore_db, "SELECT version FROM schema_migrations ORDER BY version")] == list(range(1, 12)))
    # 表计数：全部一致，除恢复启动 RecoverInflight 的确定性对账写入集——把在途
    # dispatched 翻 execution_unknown 时按不变量①记一条 command_events 边行 +
    # 一条 command_transition 审计行（E06/E07/E08 对账登记；无其他任何启动写入）。
    drift = {t: (manifest_counts[t], restored_counts.get(t)) for t in manifest_counts
             if manifest_counts[t] != restored_counts.get(t)}
    expected_drift = {
        "command_events": (manifest_counts["command_events"], manifest_counts["command_events"] + 1),
        "audit_log": (manifest_counts["audit_log"], manifest_counts["audit_log"] + 1),
    }
    check("S1.consistency.tableCounts", drift == expected_drift, f"drift={drift} expected={expected_drift}")

    # outbox 逐行不动（零外发/零改写：pending 到期行仍 pending、attempts 不增）。
    out_now = sql_rows(restore_db, "SELECT id,status,attempts,http_status,next_attempt,updated_at FROM outbox ORDER BY id")
    check("S1.zeroOutbound.outboxRowsUntouched", out_now == at_backup["outbox"],
          f"backup={at_backup['outbox']} restored={out_now}")

    # 指令面：queued 未被派发、dispatched 被恢复启动翻 execution_unknown、终态保留。
    cmd_now = {r[0]: r[1] for r in sql_rows(restore_db, "SELECT command_id,state FROM commands")}
    check("S1.consistency.commandStates", (
        cmd_now.get("x12-cmd-queued") == "queued"
        and cmd_now.get("x12-cmd-dispatched") == "execution_unknown"
        and cmd_now.get("x12-cmd-done") == "succeeded"
        and cmd_now.get("x12-cmd-b1") == "queued" and cmd_now.get("x12-cmd-b2") == "queued"
        and "x12-cmd-post" not in cmd_now), str(cmd_now))
    dq = sql_rows(restore_db, "SELECT dispatched_at FROM commands WHERE command_id='x12-cmd-queued'")[0][0]
    check("S1.zeroOutbound.queuedNeverDispatched", dq is None, f"dispatched_at={dq}")
    cron_now = sql_rows(restore_db, "SELECT job_id,enabled,next_fire_ms,last_command_id FROM cron_jobs ORDER BY job_id")
    check("S1.zeroOutbound.cronNotFired", cron_now == at_backup["cron"],
          f"backup={at_backup['cron']} restored={cron_now}")
    check("S1.zeroOutbound.zeroDeviceSessions",
          sql_rows(restore_db, "SELECT count(*) FROM device_sessions")[0][0] == 0)

    # 11) 回滚倒退可见性（X12「回滚旧快照使撤销记录/receipt/去重倒退」）：
    #     恢复副本回到备份时点——倒退逐项可见可对账，绝不静默。
    regressions = {
        "deviceRevokedAfterBackup.activeAgain":
            sql_rows(restore_db, "SELECT status FROM devices WHERE device_id='x12-dev-torevoke'")[0][0] == "active",
        "tokenRevokedAfterBackup.activeAgain":
            sql_rows(restore_db, "SELECT status FROM api_tokens WHERE token_hash='x12-tok-bot'")[0][0] == "active",
        "receiptWrittenAfterBackup.missing":
            sql_rows(restore_db, "SELECT count(*) FROM inbound_events WHERE event_id='x12-ev-2'")[0][0] == 0,
        "idempotencyKeyWrittenAfterBackup.missing":
            sql_rows(restore_db, "SELECT count(*) FROM idempotency_keys WHERE key LIKE '%seed-2'")[0][0] == 0,
        "preBackupRevocation.preserved":
            sql_rows(restore_db, "SELECT status FROM devices WHERE device_id='x12-dev-revoked'")[0][0] == "revoked",
    }
    record("s1.rollbackRegressions", regressions)
    check("S1.rollback.regressionsAllVisible", all(regressions.values()), str(regressions))

    # 12) RPO：备份完成后到灾难注入的墙钟窗口 + 实际丢失对象清单（均为注入物）。
    fin = datetime.fromisoformat(manifest["backupFinishedAt"])
    rpo_secs = round((disaster_ms / 1000.0) - fin.timestamp(), 3)
    lost = {
        "deviceRevocation": "x12-dev-torevoke revoked@post-backup",
        "tokenRevocation": "x12-tok-bot revoked@post-backup",
        "receipt": "x12-ev-2",
        "idempotencyKey": "seed-2",
        "command": "x12-cmd-post",
    }
    record("s1.rpo", {"boundSeconds": rpo_secs, "lostObjects": lost,
                      "note": "丢失=备份时点之后的已提交写入（快照时点一致性的预期行为）"})
    check("S1.rpo.recorded", rpo_secs >= 0, f"RPO 窗口={rpo_secs}s（备份完成→灾难注入）")

    # 13) 快照完整性复核（独立第二遍）。
    rc, out, _ = run_capture([str(backup_exe), "-verify", str(snap)], timeout=120)
    check("S1.integrity.verifyPass", rc == 0 and '"countsOk": true' in out, out[:300])
    record("s1.restore.dbSha256AfterRun", sha256_file(restore_db))
    return {"snapshot": str(snap), "manifest": str(snap) + ".manifest.json", "restoreDir": str(restore_dir)}


# ---- S3 时代演练 ----

V7_REVERT = [
    "DELETE FROM schema_migrations WHERE version IN (8,9,10,11)",
    "DROP INDEX IF EXISTS idx_commands_batch",
    "DROP TABLE IF EXISTS batches",
    "ALTER TABLE commands DROP COLUMN batch_id",
    "ALTER TABLE commands DROP COLUMN child_key",
    "ALTER TABLE commands DROP COLUMN revision",
    "ALTER TABLE commands DROP COLUMN sort_key",
    "ALTER TABLE cron_jobs DROP COLUMN timezone",
    "ALTER TABLE api_tokens DROP COLUMN scope",
    "ALTER TABLE api_tokens DROP COLUMN expires_ms",
    "ALTER TABLE api_tokens DROP COLUMN rotated_from",
    "DROP TABLE IF EXISTS config_state",
]


def scenario_s3(server_exe, backup_exe, out_dir):
    phase("S3 时代演练：v7 旧布局快照 → 真半迁移灾难 → 恢复副本上 v8-v11 迁移")
    s3 = out_dir / "s3"
    src_dir = s3 / "src"
    src_dir.mkdir(parents=True, exist_ok=True)
    src_db = src_dir / "worktool.db"

    rc, out, err = run_capture([str(server_exe), "-db", str(src_db), "-issue-admin-token"], timeout=60)
    if rc != 0:
        print(out, err)
        sys.exit(2)
    now_ms = int(time.time() * 1000)
    sql_exec(src_db, [
        "INSERT INTO commands(command_id,target,command_type,payload,state,epoch,seq,event_id,risk_class,dry_run,created_at) VALUES "
        f"('s3-cmd-1','s3-dev',303,'{{\"type\":303}}','queued',0,0,'','L2',0,{now_ms}),"
        f"('s3-cmd-2','s3-dev',505,'{{\"type\":505}}','succeeded',2,1,'','L1',0,{now_ms - 1000})",
    ])
    # 回退到 v7 旧布局（语句与 server/internal/store/sqlite/migration_fault_injection_test.go
    # migV7Revert 逐条一致——fixture 口径单一来源）。
    sql_exec(src_db, V7_REVERT)
    v7_versions = [r[0] for r in sql_rows(src_db, "SELECT version FROM schema_migrations ORDER BY version")]
    check("S3.source.isV7", v7_versions == list(range(1, 8)), str(v7_versions))

    snap = s3 / "snap-v7.db"
    rc, out, err = run_capture([str(backup_exe), "-db", str(src_db), "-out", str(snap)], timeout=120)
    if rc != 0:
        print(out, err)
        sys.exit(2)
    manifest = json.loads((Path(str(snap) + ".manifest.json")).read_text(encoding="utf-8"))
    check("S3.backup.schemaSetIsV7", manifest["snapshot"]["schemaMigrations"] == list(range(1, 8)),
          str(manifest["snapshot"]["schemaMigrations"]))

    # 真半迁移注入：登记 v8 但属主对象异形（BLOB 类型 batch_id——形状门靶子）。
    sql_exec(src_db, [
        "INSERT INTO schema_migrations(version, applied_at) VALUES (8, 1)",
        "ALTER TABLE commands ADD COLUMN batch_id BLOB",
    ])
    port = free_port()
    rc, out, err = run_capture([str(server_exe), "-listen", f"127.0.0.1:{port}", "-db", str(src_db)], timeout=60)
    (s3 / "source-boot-after-disaster.log").write_text(out + err, encoding="utf-8")
    check("S3.disaster.sourceRefusesToBoot", rc != 0 and "形状校验失败" in (out + err),
          f"exit={rc} err={(err or out).strip()[:200]}")

    # 恢复 + 当前二进制在副本上完成 v8-v11 迁移。
    restore_dir = s3 / "restore"
    restore_db = restore_dir / "worktool.db"
    rto_t0 = time.time()
    rc, out, err = run_capture([str(backup_exe), "-restore", str(snap), "-to", str(restore_db)], timeout=120)
    if rc != 0:
        print(out, err)
        sys.exit(2)
    r_port = free_port()
    r_proc = ServerProc(server_exe, restore_db, r_port, s3 / "restore-server.log")
    booted = r_proc.wait_listening(r_port)
    rto = round(time.time() - rto_t0, 3)
    check("S3.restore.bootsAndMigrates", booted, "\n".join(r_proc.log_lines[-10:]))
    if booted:
        versions = [r[0] for r in sql_rows(restore_db, "SELECT version FROM schema_migrations ORDER BY version")]
        cmds = dict(sql_rows(restore_db, "SELECT command_id,state FROM commands"))
        check("S3.restore.migratedToV11", versions == list(range(1, 12)), str(versions))
        check("S3.restore.businessRowsPreserved",
              cmds.get("s3-cmd-1") == "queued" and cmds.get("s3-cmd-2") == "succeeded", str(cmds))
        record("s3.restore.rtoSeconds", rto)
    r_proc.stop()


# ---- S4 配套文件引用一致性 ----

def scenario_s4(out_dir, s1_paths):
    phase("S4 配套文件引用一致性（正反例）")
    checker = Path(__file__).resolve().parent.parent / "x12_check_deployment_refs.py"
    dep_dir = out_dir / "s4"
    dep_dir.mkdir(parents=True, exist_ok=True)

    # 演示 TLS 证书/密钥对（cryptography 可用时生成真对；否则以非 PEM 文本走
    # “引用在场但格式无效”路径——两种形态都检验检查器的判定）。
    cert1 = dep_dir / "tls-cert.pem"
    key1 = dep_dir / "tls-key.pem"
    cert2 = dep_dir / "tls-cert-2.pem"
    key2 = dep_dir / "tls-key-2.pem"
    try:
        from cryptography import x509
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import rsa
        from cryptography.x509.oid import NameOID
        import datetime as _dt

        def make_pair(cert_path, key_path):
            key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
            subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "x12-drill.local")])
            cert = (x509.CertificateBuilder()
                    .subject_name(subject).issuer_name(subject)
                    .public_key(key.public_key())
                    .serial_number(x509.random_serial_number())
                    .not_valid_before(_dt.datetime.now(_dt.timezone.utc))
                    .not_valid_after(_dt.datetime.now(_dt.timezone.utc) + _dt.timedelta(days=365))
                    .sign(key, hashes.SHA256()))
            cert_path.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
            key_path.write_bytes(key.private_bytes(
                serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                serialization.NoEncryption()))

        make_pair(cert1, key1)
        make_pair(cert2, key2)
    except ImportError:
        cert1.write_text("not a pem cert\n", encoding="utf-8")
        key1.write_text("not a pem key\n", encoding="utf-8")
        cert2.write_text("not a pem cert 2\n", encoding="utf-8")
        key2.write_text("not a pem key 2\n", encoding="utf-8")

    good = {
        "files": {
            "binary": str(out_dir / "bin" / "server.exe"),
            "database": str(Path(s1_paths["restoreDir"]) / "worktool.db"),
            "snapshot": s1_paths["snapshot"],
            "snapshotManifest": s1_paths["manifest"],
            "tlsCert": str(cert1),
            "tlsKey": str(key1),
        },
        "callbackUrl": "",
    }
    (dep_dir / "deployment-good.json").write_text(json.dumps(good, indent=2), encoding="utf-8")
    rc, out, err = run_capture([sys.executable, "-I", str(checker), "--deployment", str(dep_dir / "deployment-good.json")], timeout=120)
    check("S4.refs.positiveCase", rc == 0, (out + chr(10) + err)[:600])
    record("s4.positiveReport", out[:2000])

    bad = json.loads(json.dumps(good))
    bad["files"]["tlsKey"] = str(key2)  # 证书/密钥错配
    (dep_dir / "deployment-bad.json").write_text(json.dumps(bad, indent=2), encoding="utf-8")
    rc, out, err = run_capture([sys.executable, "-I", str(checker), "--deployment", str(dep_dir / "deployment-bad.json")], timeout=120)
    check("S4.refs.negativeCaseDetectsMismatch", rc != 0 and "TLS" in out, (out + chr(10) + err)[:600])
    record("s4.negativeReport", out[:2000])


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--repo-root", default=str(Path(__file__).resolve().parents[2]))
    ap.add_argument("--out-dir", required=True, help="本次演练的全新证据目录（不复用）")
    ap.add_argument("--observe-seconds", type=int, default=20)
    ap.add_argument("--skip-linux-build", action="store_true")
    args = ap.parse_args()

    repo = Path(args.repo_root).resolve()
    out_dir = Path(args.out_dir).resolve()
    if out_dir.exists() and any(out_dir.iterdir()):
        print(f"[env] 演练目录必须为空或不存在: {out_dir}", file=sys.stderr)
        sys.exit(2)
    out_dir.mkdir(parents=True, exist_ok=True)
    record("meta", {
        "startedAt": now_utc_iso(), "repoRoot": str(repo), "outDir": str(out_dir),
        "repoHead": run_capture(["git", "rev-parse", "HEAD"], cwd=str(repo))[1].strip(),
        "observeSeconds": args.observe_seconds,
    })

    server_exe, backup_exe, rev = build_all(repo, out_dir, args.skip_linux_build)
    s1_paths = scenario_s1(server_exe, backup_exe, out_dir, rev, args.observe_seconds)
    scenario_s3(server_exe, backup_exe, out_dir)
    scenario_s4(out_dir, s1_paths)

    record("meta.finishedAt", now_utc_iso())
    total = len(EVIDENCE["assertions"])
    passed = sum(1 for a in EVIDENCE["assertions"] if a["ok"])
    ev_path = out_dir / "evidence.json"
    ev_path.write_text(json.dumps(EVIDENCE, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"\nSUMMARY: {passed}/{total} assertions passed; failures={FAILURES or 'none'}; evidence={ev_path}")
    sys.exit(0 if not FAILURES else 1)


if __name__ == "__main__":
    main()
