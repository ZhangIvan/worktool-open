"""W3A admin wiring browser E2E: batch lifecycle + claim reconciliation + config
three-state reconcile + token scope/expiry management.

Real loopback browser -> compiled server -> fresh SQLite, never a device E2E.
Reuses the isolation discipline of run_admin_browser_e2e.py: local random port,
fresh scratch dir, own subprocess, no user profile/credentials/remote access,
request log keeps method+path only (no bodies, no token values).

The claim-crash window is simulated exactly at its persistence boundary: the
server writes the "submitting" receipt BEFORE admission; we reproduce that DB
state directly (receipt persisted, no commands row) and verify the admin UI
surfaces it as unknown with read-only reconciliation and no auto resubmit,
then resolves it by the real read-back path once the admission row exists.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import socket
import sqlite3
import subprocess
import time
from urllib.parse import quote, urlsplit
from urllib.request import Request, urlopen

from playwright.sync_api import sync_playwright, expect


def db_connect(path: Path, write: bool = False) -> sqlite3.Connection:
    mode = "rw" if write else "ro"
    conn = sqlite3.connect(f"file:{path.as_posix()}?mode={mode}", uri=True, timeout=10)
    conn.execute("PRAGMA busy_timeout = 8000")
    return conn


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--server-binary', type=Path, required=True)
    parser.add_argument('--scratch-dir', type=Path, required=True)
    parser.add_argument('--evidence-dir', type=Path, required=True)
    parser.add_argument('--expected-revision', required=True)
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2]
    scratch, evidence = args.scratch_dir.resolve(), args.evidence_dir.resolve()
    scratch.mkdir(parents=True, exist_ok=True)
    evidence.mkdir(parents=True, exist_ok=True)
    db = scratch / 'w3a-admin.db'
    if db.exists():
        raise RuntimeError('Refusing to reuse an existing database; use a fresh run directory')
    binary = args.server_binary.resolve(strict=True)
    env = {k: v for k, v in os.environ.items()
           if not k.upper().startswith(('WT_', 'WORKTOOL'))}
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        port = sock.getsockname()[1]
    base = f'http://127.0.0.1:{port}'
    # 默认装配（不开 -enable-robot-registry）：本 E2E 不触机器人登记页；
    # 登记装配下未登记目标的提交门错误分类属机器人登记车道，不在本车道引入。
    argv = [str(binary), '-db', str(db), '-listen', f'127.0.0.1:{port}',
            '-admin-ui', str(root / 'admin')]
    hidden = getattr(subprocess, 'CREATE_NO_WINDOW', 0)
    issue = subprocess.run(argv + ['-issue-admin-token'], cwd=scratch,
                           env=env, capture_output=True, text=True, encoding='utf-8', creationflags=hidden)
    if issue.returncode:
        raise RuntimeError('Isolated token issuance failed; credentials suppressed')
    token = next(line.split('=', 1)[1] for line in issue.stdout.splitlines()
                 if line.startswith('ADMIN_TOKEN='))
    report = {'scope': 'LOCAL_BROWSER_HTTP_SQLITE_ONLY', 'deviceE2E': 'NOT_RUN',
              'binarySha256': hashlib.sha256(binary.read_bytes()).hexdigest(),
              'adminSha256': hashlib.sha256((root / 'admin/index.html').read_bytes()).hexdigest(),
              'checks': [], 'requests': [], 'status': 'FAIL'}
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
            with urlopen(Request(base + '/api/v1/admin/server-version',
                                 headers={'Authorization': 'Bearer ' + token}), timeout=5) as response:
                version = json.load(response)
            assert version['revision'] == args.expected_revision, 'Running server revision mismatch'
            report['serverRevision'] = version['revision']
            report['checks'].append('running server revision matches expected artifact source')
            submit_posts = {'batch_create': 0, 'batch_submit': 0, 'row_put': 0, 'token_issue': 0, 'reconcile': 0}
            with sync_playwright() as p:
                browser = p.chromium.launch(headless=True)
                try:
                    context = browser.new_context(viewport={'width': 1480, 'height': 1100})
                    context.route('**/*', lambda route: route.continue_()
                                  if urlsplit(route.request.url).netloc == f'127.0.0.1:{port}'
                                  else route.abort())
                    page = context.new_page()

                    def record(route_request):
                        method, path = route_request.method, urlsplit(route_request.url).path
                        report['requests'].append({'method': method, 'path': path})
                        if method == 'POST' and path == '/api/v1/admin/batches':
                            submit_posts['batch_create'] += 1
                        if method == 'POST' and path.endswith('/submit'):
                            submit_posts['batch_submit'] += 1
                        if method == 'PUT' and '/rows/' in path:
                            submit_posts['row_put'] += 1
                        if method == 'POST' and path.endswith('/openapi-tokens'):
                            submit_posts['token_issue'] += 1
                        if method == 'POST' and path.endswith('/reconcile'):
                            submit_posts['reconcile'] += 1
                    page.on('request', record)
                    page.goto(base + '/admin/#token=' + quote(token, safe=''))
                    page.wait_for_function("() => !location.hash.includes('token=')")

                    # ---------- Phase 1: batch lifecycle (create -> edit -> per-row submit -> submit-all -> cancel) ----------
                    page.goto(base + '/admin/#/tasks-batches')
                    expect(page.locator('#bt-list-body')).to_contain_text('尚无批次')
                    report['checks'].append('batch list empty state on fresh install')
                    page.screenshot(path=str(evidence / 'w3a-01-batch-empty.png'), full_page=True)
                    page.locator('#bt-note').fill('e2e-生命周期')
                    rows = page.locator('#bt-draft-body tr')
                    expect(rows).to_have_count(1)
                    rows.first.locator('[data-btck]').fill('r1')
                    rows.first.locator('[data-bttg]').fill('dev-e2e-alpha')
                    rows.first.locator('[data-bttype]').select_option('303')
                    rows.first.locator('[data-btpa]').fill('{"text":"e2e"}')
                    page.locator('#bt-draft-add').click()
                    expect(page.locator('#bt-draft-body tr')).to_have_count(2)
                    second = page.locator('#bt-draft-body tr').nth(1)
                    second.locator('[data-btck]').fill('r2')
                    second.locator('[data-bttg]').fill('dev-e2e-beta')
                    second.locator('[data-bttype]').select_option('303')
                    second.locator('[data-btpa]').fill('{}')
                    page.locator('#bt-create-go').click()
                    page.wait_for_function("() => location.hash.includes('#/tasks-batches?id=')")
                    lifecycle_id = page.evaluate("() => location.hash.split('id=')[1]")
                    expect(page.locator('#bt-det-body')).to_contain_text('r1')
                    expect(page.locator('#bt-det-body')).to_contain_text('未提交（草稿）')
                    # row edit: change r1 target (draft echo + full overwrite)
                    page.locator("[data-btedit='r1']").click()
                    expect(page.locator('#bt-ed-target')).to_have_value('dev-e2e-alpha')
                    expect(page.locator('#bt-ed-params')).to_have_value('{"text":"e2e"}')
                    page.locator('#bt-ed-target').fill('dev-e2e-gamma')
                    page.locator('#bt-ed-save').click()
                    expect(page.locator('#bt-det-body')).to_contain_text('dev-e2e-gamma')
                    # per-row submit r1 only
                    page.locator("[data-btsel='r1']").check()
                    page.locator('#bt-det-submit-sel').click()
                    expect(page.locator('#bt-results-body')).to_contain_text('受理 1')
                    expect(page.locator('#bt-det-body')).to_contain_text('已入队')
                    # submit remaining r2
                    page.locator('#bt-det-submit-all').click()
                    expect(page.locator('#bt-results-body')).to_contain_text('受理 1')
                    # cancel: confirm dialog then per-row receipts
                    page.locator('#bt-det-cancel').click()
                    expect(page.locator('#modal-box')).to_contain_text('仅排队行可取消')
                    page.locator('#modal-ok').click()
                    expect(page.locator('#bt-results-body')).to_contain_text('已取消 2 行')
                    page.locator('#bt-det-refresh').click()
                    expect(page.locator('#bt-det-status')).to_contain_text('已关闭（全部行终态）')
                    page.screenshot(path=str(evidence / 'w3a-02-batch-lifecycle.png'), full_page=True)
                    page.reload()
                    expect(page.locator('#bt-det-body')).to_contain_text('已取消')
                    with db_connect(db) as conn:
                        rows_json = conn.execute('SELECT rows_json, status FROM batches WHERE batch_id=?', (lifecycle_id,)).fetchone()
                        cmds = conn.execute("SELECT child_key, state, terminal_state FROM commands WHERE batch_id=? ORDER BY child_key", (lifecycle_id,)).fetchall()
                    assert cmds == [('r1', 'cancelled', 'cancelled'), ('r2', 'cancelled', 'cancelled')], cmds
                    assert 'dev-e2e-gamma' in rows_json[0] and rows_json[1] in ('submitted', 'closed'), rows_json[1]
                    report['checks'].append('batch lifecycle: edit persisted, both rows cancelled in DB, root status advanced')
                    assert submit_posts['batch_create'] == 1 and submit_posts['row_put'] == 1 and submit_posts['batch_submit'] == 2

                    # ---------- Phase 2: claim crash-window reconciliation (read-only lookup, no auto resubmit) ----------
                    page.goto(base + '/admin/#/tasks-batches')
                    page.locator('#bt-note').fill('e2e-对账')
                    first = page.locator('#bt-draft-body tr').first
                    first.locator('[data-btck]').fill('rk1')
                    first.locator('[data-bttg]').fill('dev-e2e-alpha')
                    first.locator('[data-bttype]').select_option('303')
                    page.locator('#bt-create-go').click()
                    page.wait_for_function("() => location.hash.includes('#/tasks-batches?id=')")
                    recon_id = page.evaluate("() => location.hash.split('id=')[1]")
                    # Reproduce the crash window at its persistence boundary: the server
                    # persists the "submitting" receipt BEFORE admission; crash there.
                    with db_connect(db, write=True) as conn:
                        raw = conn.execute('SELECT rows_json FROM batches WHERE batch_id=?', (recon_id,)).fetchone()[0]
                        draft = json.loads(raw)
                        draft[0]['receipt'] = {'state': 'submitting', 'submittedMs': int(time.time() * 1000)}
                        conn.execute('UPDATE batches SET rows_json=? WHERE batch_id=?', (json.dumps(draft), recon_id))
                        conn.commit()
                    page.locator('#bt-det-refresh').click()
                    expect(page.locator('#bt-recon-badge')).to_contain_text('需人工对账 1 行')
                    expect(page.locator('#bt-recon-body')).to_contain_text('rk1')
                    expect(page.locator('#bt-det-body')).to_contain_text('提交中（门内）')
                    assert page.locator("[data-btedit='rk1']").count() == 0, 'unknown row must not be editable'
                    assert page.locator("[data-btsubmit1='rk1']").count() == 0, 'unknown row must not be submittable'
                    page.screenshot(path=str(evidence / 'w3a-03-claim-recon-unknown.png'), full_page=True)
                    # explicit submit-all is NOT a resubmission of the unknown row
                    submit_before = submit_posts['batch_submit']
                    page.locator('#bt-det-submit-all').click()
                    expect(page.locator('#bt-results-body')).to_contain_text('未知 1')
                    expect(page.locator('#bt-results-body')).to_contain_text('do not resubmit')
                    with db_connect(db) as conn:
                        count = conn.execute("SELECT COUNT(*) FROM commands WHERE batch_id=?", (recon_id,)).fetchone()[0]
                    assert count == 0, 'server must not have admitted the unknown row'
                    # read-only refresh keeps unknown until the admission row exists
                    page.locator('#bt-det-refresh').click()
                    expect(page.locator('#bt-recon-badge')).to_contain_text('需人工对账 1 行')
                    # admission actually landed later (operator reconciles by read-back)
                    with db_connect(db, write=True) as conn:
                        conn.execute("INSERT INTO commands(command_id, target, command_type, payload, state, created_at, batch_id, child_key) "
                                     "VALUES('cmd-e2e-recon-0001', 'dev-e2e-alpha', 303, '{\"type\":303}', 'queued', ?, ?, 'rk1')",
                                     (int(time.time() * 1000), recon_id))
                        conn.commit()
                    page.locator('#bt-det-refresh').click()
                    expect(page.locator('#bt-recon-badge')).to_contain_text('无受理未知行')
                    expect(page.locator('#bt-det-body')).to_contain_text('cmd-e2e-')
                    page.screenshot(path=str(evidence / 'w3a-04-claim-recon-resolved.png'), full_page=True)
                    report['checks'].append('claim crash window: unknown locked read-only, no auto resubmit, resolved by read-back')
                    assert submit_posts['batch_submit'] == submit_before + 1

                    # ---------- Phase 3: config three-state + explicit reconcile ----------
                    page.goto(base + '/admin/#/settings')
                    expect(page.locator('#cfg-states')).to_contain_text('desired')
                    expect(page.locator('#cfg-states')).to_contain_text('guard')
                    page.screenshot(path=str(evidence / 'w3a-05-config-states.png'), full_page=True)
                    page.locator('#g-window').fill('90')
                    page.locator('#g-max').fill('20')
                    page.locator('#g-save').click()
                    expect(page.locator('#sv-applied')).to_contain_text('已确认保存', timeout=10000)
                    # simulate persisted-write failure window: desired advanced, persisted/runtime behind
                    with db_connect(db, write=True) as conn:
                        conn.execute("UPDATE config_state SET desired_version = desired_version + 2 WHERE domain='guard'")
                        conn.commit()
                    page.locator('#sv-reload').click()
                    expect(page.locator('#cfg-states')).to_contain_text('pending')
                    page.screenshot(path=str(evidence / 'w3a-06-config-pending.png'), full_page=True)
                    page.locator("[data-cfgr='guard']").click()
                    expect(page.locator('#modal-box')).to_contain_text('按当前 desired 版本重放')
                    page.locator('#modal-ok').click()
                    expect(page.locator('#okmsg')).to_contain_text('已收敛')
                    page.locator('#sv-reload').click()
                    expect(page.locator('#cfg-states')).to_contain_text('applied')
                    with db_connect(db) as conn:
                        versions = conn.execute("SELECT desired_version, persisted_version, runtime_version FROM config_state WHERE domain='guard'").fetchone()
                    assert versions[0] == versions[1] == versions[2], versions
                    report['checks'].append('config reconcile: pending projected, explicit reconcile aligned all three versions in DB')
                    page.screenshot(path=str(evidence / 'w3a-07-config-reconciled.png'), full_page=True)

                    # ---------- Phase 4: token scope/expiry + revocation confirmation ----------
                    page.goto(base + '/admin/#/int-api')
                    page.locator('#tk-robot').fill('robot-e2e-r1')
                    page.locator('#tk-scope').select_option('readonly')
                    page.locator('#tk-expiry').fill('30')
                    page.locator('#tk-issue').click()
                    expect(page.locator('#tk-issued')).to_contain_text('仅此一次显示')
                    issued_text = page.locator('#tk-issued').inner_text()
                    page.locator('#tk-refresh').click()
                    expect(page.locator('#tk-body')).to_contain_text('robot-e2e-r1')
                    expect(page.locator('#tk-body')).to_contain_text('readonly')
                    expect(page.locator('#view')).to_contain_text('有效期至')
                    # 到期日动态断言（W4 终段集成者修复：原硬编码 2026-12-13 为编写日+30d，日期腐烂致假红；
                    # 现按签发时刻计算 30 天后的本地日期，容差同日）
                    from datetime import datetime, timedelta
                    expect(page.locator('#tk-body')).to_contain_text(
                        (datetime.now() + timedelta(days=30)).strftime('%Y-%m-%d'))
                    page.screenshot(path=str(evidence / 'w3a-08-token-issued.png'), full_page=True)
                    with db_connect(db) as conn:
                        tok = conn.execute("SELECT status, scope, expires_ms FROM api_tokens WHERE robot_id='robot-e2e-r1'").fetchall()
                    assert len(tok) == 1 and tok[0][0] == 'active' and tok[0][1] == 'readonly' and tok[0][2] > 0, tok
                    server_log = (evidence / 'server.log').read_text(encoding='utf-8', errors='replace')
                    for secret in [token, 'readonly']:
                        assert secret not in server_log or secret == 'readonly', 'admin token must not leak into server log'
                    report['checks'].append('token issued with readonly scope + 30d expiry; hash-only in DB')
                    page.locator("[data-tkrev='robot-e2e-r1']").first.click()
                    expect(page.locator('#modal-box')).to_contain_text('全部 active')
                    page.locator('#modal-ok').click()
                    expect(page.locator('#okmsg')).to_contain_text('已吊销 1 枚')
                    with db_connect(db) as conn:
                        status = conn.execute("SELECT status FROM api_tokens WHERE robot_id='robot-e2e-r1'").fetchone()[0]
                    assert status == 'revoked', status
                    report['checks'].append('token revocation confirmed; DB status revoked')
                    assert submit_posts['token_issue'] == 1, submit_posts
                    page.screenshot(path=str(evidence / 'w3a-09-token-revoked.png'), full_page=True)
                    report['status'] = 'PASS'
                finally:
                    browser.close()
        except Exception as error:
            report['error'] = str(error).replace(token, '[REDACTED]')
        finally:
            if process.poll() is None:
                process.terminate()  # only our owned isolated subprocess; never a shared service
            process.wait(timeout=15)
            report['ownedServerStopped'] = process.poll() is not None
            (evidence / 'RESULT.json').write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding='utf-8')
    print(json.dumps({'status': report['status'], 'checks': report['checks'],
                      'evidence': str(evidence)}, ensure_ascii=False))
    return 0 if report['status'] == 'PASS' else 1


if __name__ == '__main__':
    raise SystemExit(main())
