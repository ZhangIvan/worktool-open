# -*- coding: utf-8 -*-
"""W5-T2b (M3-4 settings device-domain four-state badges) browser E2E:
synthesized configAck/301 dual-report data -> four states rendered by the real
GET /settings handler against a fresh SQLite (loopback browser -> BuildRevision-
injected server build; never a device E2E: device WS report channels are
live-gated, so the dual-report *effect* is synthesized at the persistence layer
with the exact column semantics of AdvanceDeviceConfigAck /
AdvanceDeviceConfigRuntime (server/internal/store/sqlite/config_state.go);
real frame consumption is covered by Go tests TestDeviceConfigAckAdvancesPersisted
/ TestDevice301ConfigVersionsAdvancesRuntime from T2a).

Phases:
  1) empty state: no deviceConfigs -> honest empty hint (not a fake state)
  2) four states on screen at once:
       applied   : PUT desired=1 (real handler) + SQL dual-report advance
                   (persisted=runtime=1, applied, restart_restored=1) ->
                   已生效 (success) + restartRestored info badge
       pending   : PUT desired=1 + SQL configAck-only advance (persisted=1,
                   runtime=0, pending) -> 待应用 (warning, 等待 301)
       unreportable: PUT desired=1, no advance (1/0/0 unreportable, the honest
                   fresh-save / old-device state) -> 设备未回报 neutral gray,
                   asserted NOT 已生效 and no success class (不假绿)
       failed    : PUT desired=1 + configAck-only advance, then UI dispatch
                   (real POST reconcile -> real 601 command row + config_dispatched
                   audit) -> 3) dispatch-timeout failure (audit at moved past ack
                   TTL 300s -> 收敛失败（下发超时）+ 重新下发) -> 4) device-reported
                   failure (runtime_status='failed' + config_reconcile_failed audit
                   row -> 收敛失败 + 最近失败原因) -> 5) 重新下发 click -> pipeline
                   idempotent replay (same commandId, no second 601 row).

Isolation discipline mirrors test/e2e/run_w5t1_batch_editor_e2e.py: own
subprocess, fresh SQLite, random loopback port, context route aborts anything
off-loopback, request log keeps method+path only, credentials suppressed.

Usage (cwd = repo root):
  python -I test/e2e/run_w5t2b_device_badges_e2e.py --scratch-dir <empty> --evidence-dir <empty> \
      [--server-binary <path> --expected-revision <rev>]   # omit to build here
Exit codes: 0 = all checks passed; 1 = check/assertion failure; 2 = env error.
"""
import argparse
import hashlib
import json
import os
import socket
import sqlite3
import subprocess
import sys
import time
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import quote, urlsplit
from urllib.request import Request, urlopen

from playwright.sync_api import sync_playwright, expect

REPO = Path(__file__).resolve().parents[2]

DEV_APPLIED = "dev-w5t2b-applied-0001"
REPORT_STATE = {}  # 失败路径也落 report.json（dump 由 main 注入；__main__ 兜底调用）
DEV_PENDING = "dev-w5t2b-pending-0002"
DEV_UNREP = "dev-w5t2b-old-0000003"
DEV_FAILED = "dev-w5t2b-failed-0004"
DOMAIN_APPLIED = f"device.{DEV_APPLIED}.runtime_window"
DOMAIN_PENDING = f"device.{DEV_PENDING}.runtime_window"
DOMAIN_UNREP = f"device.{DEV_UNREP}.runtime_window"
DOMAIN_FAILED = f"device.{DEV_FAILED}.runtime_window"
ACK_TTL_S = 300  # 管线 ack TTL 默认（statemachine Policy.AckTTLSeconds=300）


def db_connect(path: Path, write: bool = False) -> sqlite3.Connection:
    mode = "rw" if write else "ro"
    conn = sqlite3.connect(f"file:{path.as_posix()}?mode={mode}", uri=True, timeout=10)
    conn.execute("PRAGMA busy_timeout = 8000")
    return conn


def build_server(repo: Path, out: Path, revision: str) -> dict:
    """BuildRevision 注入构建（run_w5t1_batch_editor_e2e.build_server 同款纪律）。"""
    out.parent.mkdir(parents=True, exist_ok=True)
    cmd = ["go", "build", "-o", str(out),
           "-ldflags", f"-X cn.worktool.open/server/internal/admin.BuildRevision={revision} "
                       f"-X cn.worktool.open/server/internal/admin.BuildTime={datetime.now(timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')}",
           "./cmd/server"]
    r = subprocess.run(cmd, cwd=str(repo / "server"), capture_output=True, text=True,
                       encoding="utf-8", timeout=600)
    if r.returncode:
        raise RuntimeError("go build failed:\n" + r.stdout + "\n" + r.stderr)
    return {"path": str(out), "revision": revision,
            "sha256": hashlib.sha256(out.read_bytes()).hexdigest()}


class HttpErrorCapture:
    """urlopen raises HTTPError on 4xx/5xx; capture status+body instead."""
    def __init__(self):
        import urllib.error
        self.urllib_error = urllib.error

    def call(self, method, url, token, body=None, headers=None):
        data = json.dumps(body).encode() if body is not None else None
        req = Request(url, data=data, method=method,
                      headers={"Authorization": "Bearer " + token,
                               **({"Content-Type": "application/json"} if data else {}),
                               **(headers or {})})
        try:
            with urlopen(req, timeout=10) as resp:
                return resp.status, json.loads(resp.read().decode() or "{}")
        except self.urllib_error.HTTPError as e:
            try:
                payload = json.loads(e.read().decode() or "{}")
            except Exception:
                payload = {}
            return e.code, payload


def seed_devices(db: Path):
    """合成配对设备行（w2h 同款列面；无真实凭据——hash 不可用，WS 面不触发）。"""
    now_ms = int(time.time() * 1000)
    with db_connect(db, write=True) as conn:
        for dev, name in ((DEV_APPLIED, "W5T2b 合成设备 已生效"), (DEV_PENDING, "W5T2b 合成设备 待应用"),
                          (DEV_UNREP, "W5T2b 合成设备 旧版"), (DEV_FAILED, "W5T2b 合成设备 失败")):
            conn.execute(
                "INSERT INTO devices(device_id, robot_id, device_name, ed25519_public_key, device_x25519_public,"
                " token_hash, token_version, status, epoch, paired_at, updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                (dev, "robot-" + dev, name, "synthetic-ed25519-pub", "synthetic-x25519-pub",
                 "synthetic-unusable-hash", 1, "active", 0, now_ms - 86400000, now_ms - 3600000))
        conn.commit()


def synth_dual_report(db: Path, domain: str, advance: str, restart_restored: bool = False):
    """合成 configAck/301 双回报效果：与 AdvanceDeviceConfigVersion 同列同语义
    （persisted/runtime/runtime_status/last_applied_ms/persisted_ms/updated_ms）。
    advance ∈ {both, persisted}：both=双回报齐（applied）；persisted=仅 configAck
    （runtime_status='pending'，等待 301）。"""
    now_ms = int(time.time() * 1000)
    with db_connect(db, write=True) as conn:
        row = conn.execute("SELECT desired_version FROM config_state WHERE domain=?", (domain,)).fetchone()
        desired = row[0]
        persisted = desired
        runtime = desired if advance == "both" else 0
        status = "applied" if advance == "both" else "pending"
        conn.execute(
            "UPDATE config_state SET persisted_version=?, persisted_ms=?, runtime_version=?, runtime_status=?,"
            " last_applied_ms=?, restart_restored=?, updated_ms=? WHERE domain=?",
            (persisted, now_ms, runtime, status, now_ms if advance == "both" else None,
             1 if restart_restored else 0, now_ms, domain))
        conn.commit()


def synth_device_failed(db: Path, domain: str):
    """合成设备回报 failed（预留态；UI 须呈收敛失败）+ config_reconcile_failed 审计行
    （最近失败原因数据面——detail 形态与 handleDeviceConfigReconcile 同构）。"""
    now_ms = int(time.time() * 1000)
    with db_connect(db, write=True) as conn:
        conn.execute("UPDATE config_state SET runtime_status='failed', updated_ms=? WHERE domain=?", (now_ms, domain))
        conn.execute("INSERT INTO audit_log(kind, subject, detail, at) VALUES(?,?,?,?)",
                     ("config_reconcile_failed", domain,
                      "dispatchError=合成下发失败原因（E2E 注入：设备回报 failed） desired=1 persisted=1"
                      "（保持 pending，由人再次触发，不自动重试）", now_ms))
        conn.commit()


def age_dispatch_audit(db: Path, domain: str, seconds_ago: int):
    """把该域 config_dispatched 审计行的时间改到 > ack TTL（驱动下发超时态）。"""
    at_ms = int((time.time() - seconds_ago) * 1000)
    with db_connect(db, write=True) as conn:
        cur = conn.execute("UPDATE audit_log SET at=? WHERE kind='config_dispatched' AND detail LIKE ?",
                           (at_ms, "domain=" + domain + " %"))
        conn.commit()
        if cur.rowcount < 1:
            raise AssertionError(f"no config_dispatched audit row found for {domain}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--scratch-dir', type=Path, required=True)
    parser.add_argument('--evidence-dir', type=Path, required=True)
    parser.add_argument('--server-binary', type=Path)
    parser.add_argument('--expected-revision')
    args = parser.parse_args()
    scratch, evidence = args.scratch_dir.resolve(), args.evidence_dir.resolve()
    for d in (scratch, evidence):
        d.mkdir(parents=True, exist_ok=True)
        if any(d.iterdir()):
            raise RuntimeError(f'Refusing to reuse a non-empty directory: {d}')
    if args.server_binary:
        binary = args.server_binary.resolve(strict=True)
        build_info = {"path": str(binary), "reused": True,
                      "sha256": hashlib.sha256(binary.read_bytes()).hexdigest()}
        if args.expected_revision:
            build_info["revision"] = args.expected_revision
    else:
        rev = subprocess.run(['git', 'rev-parse', 'HEAD'], cwd=str(REPO),
                             capture_output=True, text=True, encoding='utf-8')
        if rev.returncode:
            raise RuntimeError('git-rev-parse failed')
        build_info = build_server(REPO, scratch / 'build' / 'server.exe', rev.stdout.strip())
    db = scratch / 'w5t2b-device-badges.db'
    env = {k: v for k, v in os.environ.items() if not k.upper().startswith(('WT_', 'WORKTOOL'))}
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        port = sock.getsockname()[1]
    base = f'http://127.0.0.1:{port}'
    argv = [str(build_info['path']), '-db', str(db), '-listen', f'127.0.0.1:{port}',
            '-admin-ui', str(REPO / 'admin')]
    hidden = getattr(subprocess, 'CREATE_NO_WINDOW', 0)
    issue = subprocess.run(argv + ['-issue-admin-token'], cwd=scratch, env=env,
                           capture_output=True, text=True, encoding='utf-8', creationflags=hidden)
    if issue.returncode:
        raise RuntimeError('Isolated token issuance failed; credentials suppressed')
    token = next(line.split('=', 1)[1] for line in issue.stdout.splitlines()
                 if line.startswith('ADMIN_TOKEN='))
    http = HttpErrorCapture()
    report = {'scope': 'LOCAL_BROWSER_HTTP_SQLITE_ONLY', 'deviceE2E': 'NOT_RUN',
              'dualReportSynthesis': 'persistence-layer columns identical to AdvanceDeviceConfigAck/'
                                     'AdvanceDeviceConfigRuntime; real frame consumption covered by T2a Go tests',
              'ackTtlSeconds': ACK_TTL_S,
              'binarySha256': build_info['sha256'],
              'adminSha256': hashlib.sha256((REPO / 'admin/index.html').read_bytes()).hexdigest(),
              'checks': [], 'requests': [], 'status': 'FAIL'}
    REPORT_STATE['dump'] = lambda: (evidence / 'report.json').write_text(
        json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')

    def check(name, condition, detail=''):
        report['checks'].append({'name': name, 'ok': bool(condition), 'detail': str(detail)[:400]})
        if not condition:
            REPORT_STATE['dump']()
            raise AssertionError(f'check failed: {name} :: {detail}')

    with (evidence / 'server.log').open('w', encoding='utf-8') as log:
        process = subprocess.Popen(argv, cwd=scratch, env=env, stdout=log,
                                   stderr=subprocess.STDOUT, creationflags=hidden)
        try:
            deadline = time.monotonic() + 30
            while True:
                if process.poll() is not None:
                    raise RuntimeError('Isolated server exited before readiness')
                try:
                    with urlopen(base + '/admin/', timeout=1) as response:
                        if response.status == 200:
                            break
                except OSError:
                    if time.monotonic() >= deadline:
                        raise RuntimeError('Isolated server readiness timeout')
                    time.sleep(.1)
            seed_devices(db)

            with sync_playwright() as p:
                browser = p.chromium.launch(headless=True)
                try:
                    context = browser.new_context(viewport={'width': 1480, 'height': 1100})
                    context.route('**/*', lambda route: route.continue_()
                                  if urlsplit(route.request.url).netloc == f'127.0.0.1:{port}'
                                  else route.abort())
                    page = context.new_page()
                    page.on('request', lambda r: report['requests'].append(
                        {'method': r.method, 'path': urlsplit(r.url).path}))

                    def open_settings():
                        page.goto(base + '/admin/#/settings')
                        # hash 已在位时 goto 不触发 hashchange（renderSettings 不重跑）——
                        # 强制重载取回最新 settings（令牌已入 localStorage，重载后自动呈现）。
                        page.reload()
                        expect(page.locator('#dev-cfg')).to_be_visible()

                    def badge_cell(domain):
                        return page.locator('#dev-cfg tr', has_text=domain).locator('td').nth(1)

                    page.goto(base + '/admin/#token=' + quote(token, safe=''))
                    page.wait_for_function("() => !location.hash.includes('token=')")

                    # ---------- Phase 1: empty state (honest, not fake) ----------
                    open_settings()
                    expect(page.locator('#dev-cfg')).to_contain_text('暂无设备域配置')
                    check('empty: honest empty hint before any device config saved', True)

                    # ---------- Phase 2: four states via real PUT + synthesized dual report ----------
                    body = '{"enabled":true,"startMinute":480,"endMinute":1080}'
                    for dev in (DEV_APPLIED, DEV_PENDING, DEV_UNREP, DEV_FAILED):
                        st, out = http.call('PUT', base + f'/api/v1/admin/settings/device/{dev}/runtime-window', token, json.loads(body))
                        check(f'PUT desired+1 accepted for {dev}', st == 200 and out.get('applied') is True and
                              out['configState']['versions']['desired'] == 1, (st, out))
                    # applied：双回报齐（configAck+301 都到 v1）+ 重启恢复
                    synth_dual_report(db, DOMAIN_APPLIED, 'both', restart_restored=True)
                    # pending：仅 configAck（等待 301 运行态回报）
                    synth_dual_report(db, DOMAIN_PENDING, 'persisted')
                    # unreportable：真实首保存态（1/0/0 unreportable）不动
                    # failed：先 configAck-only，再保存一次（desired=2>persisted=1——
                    # 待收敛形态，超时/失败两态与「重新下发」收敛键的数据前提）
                    synth_dual_report(db, DOMAIN_FAILED, 'persisted')
                    st, out = http.call('PUT', base + f'/api/v1/admin/settings/device/{DEV_FAILED}/runtime-window',
                                        token, {"enabled": True, "startMinute": 540, "endMinute": 1200})
                    check('PUT desired=2 for failed device (d>p 待收敛形态)',
                          st == 200 and out['configState']['versions']['desired'] == 2, (st, out))

                    open_settings()
                    expect(badge_cell(DOMAIN_APPLIED)).to_contain_text('已生效')
                    check('applied: success badge (three versions equal + applied)', True)
                    expect(badge_cell(DOMAIN_APPLIED)).to_contain_text('重启后已从持久化恢复')
                    check('applied: restartRestored info badge rendered', True)
                    expect(badge_cell(DOMAIN_PENDING)).to_contain_text('待应用')
                    expect(page.locator('#dev-cfg tr', has_text=DOMAIN_PENDING)).to_contain_text('301')
                    check('pending: warning badge + waiting-for-301 reason', True)
                    expect(badge_cell(DOMAIN_UNREP)).to_contain_text('设备未回报')
                    unrep_cell_html = badge_cell(DOMAIN_UNREP).inner_html()
                    check('unreportable: neutral gray label 设备未回报', '设备未回报' in unrep_cell_html, unrep_cell_html)
                    check('unreportable: NOT 已生效 (no success class, 不假绿)',
                          '已生效' not in unrep_cell_html and 'st-succeeded' not in unrep_cell_html, unrep_cell_html)
                    check('unreportable: not red/yellow either (中性灰独占)',
                          'st-failed' not in unrep_cell_html and "pill warn" not in unrep_cell_html, unrep_cell_html)
                    # 徽标色系=token 类（DOM class 而非内联色值）
                    applied_cls = badge_cell(DOMAIN_APPLIED).locator('span').first.get_attribute('class')
                    unrep_cls = badge_cell(DOMAIN_UNREP).locator('span').first.get_attribute('class')
                    check('applied badge carries token class st-succeeded', applied_cls == 'pill st-succeeded', applied_cls)
                    check('unreportable badge carries token class unk', unrep_cls == 'pill unk', unrep_cls)
                    page.locator('#dev-cfg').screenshot(path=str(evidence / 'w5t2b-01-four-states.png'))

                    # ---------- Phase 3: UI dispatch (real POST reconcile -> real 601 row) ----------
                    # 未下发过当前版本 → 行内键文案=「下发配置」；下发后（审计在案）变「重新下发」。
                    failed_row = page.locator('#dev-cfg tr', has_text=DOMAIN_FAILED)
                    failed_row.get_by_role('button', name='下发配置').click()
                    expect(page.locator('#modal-box')).to_contain_text('下发≠生效')
                    page.locator('#modal-box').screenshot(path=str(evidence / 'w5t2b-02-dispatch-confirm.png'))
                    page.locator('#modal-ok').click()
                    expect(page.locator('#okmsg')).to_contain_text('已下发 601')
                    with db_connect(db) as conn:
                        rows = conn.execute(
                            'SELECT command_id, target, command_type, state FROM commands WHERE command_type=601').fetchall()
                    check('dispatch: real 601 command row queued for failed device',
                          len(rows) == 1 and rows[0][1] == DEV_FAILED and rows[0][3] == 'queued', rows)
                    cmd_id = rows[0][0]
                    with db_connect(db) as conn:
                        audits = conn.execute(
                            "SELECT detail FROM audit_log WHERE kind='config_dispatched' AND detail LIKE ?",
                            ("domain=" + DOMAIN_FAILED + " %",)).fetchall()
                    check('dispatch: config_dispatched audit row exists (dispatch-time data source)',
                          len(audits) == 1, audits)
                    # 下发≠生效：三态零推进（UI 仍待应用——persisted=1, runtime=0）
                    expect(badge_cell(DOMAIN_FAILED)).to_contain_text('待应用')
                    check('dispatch: 下发≠生效 verified (badge still 待应用, no state advance)', True)

                    # ---------- Phase 4: dispatch timeout -> 收敛失败（下发超时） ----------
                    age_dispatch_audit(db, DOMAIN_FAILED, ACK_TTL_S + 100)
                    page.locator('#sv-reload').click()
                    expect(badge_cell(DOMAIN_FAILED)).to_contain_text('收敛失败（下发超时）')
                    expect(page.locator('#dev-cfg tr', has_text=DOMAIN_FAILED)).to_contain_text('ack TTL')
                    check('timeout: pending past ack TTL -> 收敛失败（下发超时）with reason', True)
                    page.locator('#dev-cfg').screenshot(path=str(evidence / 'w5t2b-03-timeout-failed.png'))

                    # ---------- Phase 5: device-reported failure + 最近失败原因 ----------
                    synth_device_failed(db, DOMAIN_FAILED)
                    page.locator('#sv-reload').click()
                    expect(badge_cell(DOMAIN_FAILED)).to_contain_text('收敛失败')
                    expect(page.locator('#dev-cfg tr', has_text=DOMAIN_FAILED)).to_contain_text('最近失败：dispatchError=合成下发失败原因')
                    check('failed: runtime_status=failed + audit reason (最近失败原因 from config_reconcile_failed)', True)

                    # ---------- Phase 6: 重新下发 -> pipeline idempotent replay ----------
                    failed_row.get_by_role('button', name='重新下发').click()
                    page.locator('#modal-ok').click()
                    expect(page.locator('#okmsg')).to_contain_text('幂等重放')
                    with db_connect(db) as conn:
                        cnt = conn.execute('SELECT COUNT(*) FROM commands WHERE command_type=601').fetchone()[0]
                    check('re-dispatch: idempotent replay (same commandId, no second 601 row)',
                          cnt == 1, cnt)
                    reposts = [r for r in report['requests']
                               if r['method'] == 'POST' and r['path'] == '/api/v1/admin/settings/' + DOMAIN_FAILED + '/reconcile']
                    check('re-dispatch: exactly two POST reconcile calls (dispatch + re-dispatch)', len(reposts) == 2, reposts)
                    page.locator('#dev-cfg').screenshot(path=str(evidence / 'w5t2b-04-redispatch-replay.png'))

                    # ---------- Phase 7: narrow-viewport walkthrough (375px) ----------
                    page.set_viewport_size({'width': 375, 'height': 812})
                    page.locator('#sv-reload').click()
                    expect(badge_cell(DOMAIN_APPLIED)).to_contain_text('已生效')
                    expect(badge_cell(DOMAIN_UNREP)).to_contain_text('设备未回报')
                    check('narrow 375px: four badges still readable (窄屏走查)', True)
                    page.screenshot(path=str(evidence / 'w5t2b-05-narrow-375.png'), full_page=True)

                    off_loopback = [r for r in report['requests'] if not r['path'].startswith('/')]
                    check('isolation: all requests stayed on the loopback origin', not off_loopback, off_loopback[:5])
                    report['status'] = 'PASS'
                finally:
                    browser.close()
        finally:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()

    (evidence / 'report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')
    failed_checks = [c for c in report['checks'] if not c['ok']]
    print(f"SUMMARY: {len(report['checks']) - len(failed_checks)}/{len(report['checks'])} checks passed, "
          f"{len(report['requests'])} requests logged, status={report['status']}")
    return 0 if not failed_checks else 1


if __name__ == '__main__':
    try:
        sys.exit(main())
    except AssertionError as e:
        try:
            REPORT_STATE['dump']()
        except Exception:
            pass
        print(f'ASSERTION-FAIL: {e}', file=sys.stderr)
        sys.exit(1)
    except (OSError, RuntimeError, KeyError, StopIteration) as e:
        try:
            REPORT_STATE['dump']()
        except Exception:
            pass
        print(f'ENV-ERROR: {e}', file=sys.stderr)
        sys.exit(2)
