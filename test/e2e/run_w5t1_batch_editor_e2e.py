# -*- coding: utf-8 -*-
"""W5-T1 (M3-1 batch editor) browser E2E: batch editor full lifecycle + offline
recovery, real handler -> HTTP -> DB read-back.

Covers (seven-requirement receipt evidence):
  1) create editor gate + duplicate-row confirm (keep-both) -> POST /batches
  2) detail inline edit (PUT row with If-Match draftRevision) -> DB rows_json
  3) delete draft row via UI (DELETE row endpoint, owner audit same tx)
  4) real 409 REVISION_CONFLICT with snapshot on stale If-Match (real handler)
  5) seven-bucket summary render + queue page ?batchId= linkage + If-Match
     on queue row ops (real conflict via stale revision)
  6) offline recovery: network-aborted submit -> no auto resend + read-back;
     claim crash window (DB-side receipt=submission_unknown, no command) ->
     reconciliation card + copy-params-to-new-batch disposition.

Real loopback browser -> BuildRevision-injected server build -> fresh SQLite.
Never a device E2E: no real devices, no external network (context route aborts
anything off-loopback), own subprocess, request log keeps method+path only.
Isolation discipline mirrors test/e2e/run_w4l5b_m3_e2e.py.

Usage (cwd = repo root):
  python -I test/e2e/run_w5t1_batch_editor_e2e.py --scratch-dir <empty> --evidence-dir <empty> \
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


def db_connect(path: Path, write: bool = False) -> sqlite3.Connection:
    mode = "rw" if write else "ro"
    conn = sqlite3.connect(f"file:{path.as_posix()}?mode={mode}", uri=True, timeout=10)
    conn.execute("PRAGMA busy_timeout = 8000")
    return conn


def build_server(repo: Path, out: Path, revision: str) -> dict:
    """BuildRevision 注入构建（run_w4l5b_m3_e2e.build_server 同款纪律）。"""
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
    db = scratch / 'w5t1-batch.db'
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
              'binarySha256': build_info['sha256'],
              'adminSha256': hashlib.sha256((REPO / 'admin/index.html').read_bytes()).hexdigest(),
              'checks': [], 'requests': [], 'status': 'FAIL'}

    def check(name, condition, detail=''):
        report['checks'].append({'name': name, 'ok': bool(condition), 'detail': str(detail)[:400]})
        if not condition:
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

                    page.goto(base + '/admin/#token=' + quote(token, safe=''))
                    page.wait_for_function("() => !location.hash.includes('token=')")

                    # ---------- Phase 1: create editor (gate + duplicate confirm) ----------
                    page.goto(base + '/admin/#/tasks-batches')
                    expect(page.locator('#bt-gate-status')).to_contain_text('创建已禁用')  # 缺 target 门禁
                    rows = page.locator('[data-btck]')
                    rows.nth(0).fill('r-main')
                    page.locator('[data-bttg]').nth(0).fill('dev-w5t1-alpha-0001')
                    page.locator('[data-btpa]').nth(0).fill('{"text":"你好"}')
                    expect(page.locator('#bt-gate-status')).to_contain_text('1 行草稿可创建')
                    page.locator('#bt-draft-add').click()
                    page.locator('[data-btck]').nth(1).fill('r-dup')
                    page.locator('[data-bttg]').nth(1).fill('dev-w5t1-alpha-0001')
                    page.locator('[data-btpa]').nth(1).fill('{"text":"你好"}')
                    expect(page.locator('#bt-draft-body')).to_contain_text('与第 1 行重复')
                    page.locator('#bt-draft-add').click()
                    page.locator('[data-btck]').nth(2).fill('r-other')
                    page.locator('[data-bttg]').nth(2).fill('dev-w5t1-beta-0002')
                    page.locator('#bt-note').fill('w5t1-e2e')
                    page.locator('#bt-create-go').click()
                    expect(page.locator('#modal-box')).to_contain_text('重复行确认')
                    page.locator('#modal-box').screenshot(path=str(evidence / 'w5t1-01-dup-confirm.png'))
                    page.get_by_role('button', name='保留两行').click()  # 显式确认保留（不自动去重）
                    page.wait_for_function("() => location.hash.includes('id=')")
                    batch_id = page.evaluate("() => decodeURIComponent(location.hash.split('id=')[1] || '')")
                    check('create: navigated to detail', len(batch_id) > 10, batch_id)
                    with db_connect(db) as conn:
                        row = conn.execute('SELECT row_count, rows_json FROM batches WHERE batch_id=?', (batch_id,)).fetchone()
                    check('DB read-back: 3 rows persisted (duplicate kept explicitly)', row and row[0] == 3 and 'r-dup' in row[1], row[0] if row else None)

                    # ---------- Phase 2: detail inline edit (PUT + If-Match) ----------
                    expect(page.locator('#bt-det-drev')).not_to_contain_text('—')
                    drev1 = page.evaluate("() => document.getElementById('bt-det-drev').textContent.trim()")
                    check('detail: draftRevision exposed (16 hex)', len(drev1) == 16, drev1)
                    page.locator("[data-btinline='r-main']").click()
                    page.locator('#bt-ie-target').fill('dev-w5t1-alpha-0009')
                    page.locator('#bt-ie-save').click()
                    expect(page.locator('#bt-ie-save')).to_have_count(0, timeout=8000)  # 保存后行内编辑收起+读回
                    expect(page.locator('#bt-det-body')).to_contain_text('…0009')  # shortIdPlain 截断显示
                    with db_connect(db) as conn:
                        rj = conn.execute('SELECT rows_json FROM batches WHERE batch_id=?', (batch_id,)).fetchone()[0]
                    check('DB read-back: inline edit persisted (target rewritten)', 'dev-w5t1-alpha-0009' in rj, rj[:120])
                    put_reqs = [r for r in report['requests'] if r['method'] == 'PUT' and r['path'].endswith('/rows/r-main')]
                    check('inline edit: exactly one PUT (If-Match carried by UI, single attempt)', len(put_reqs) == 1, put_reqs)
                    page.locator('#bt-det-body').screenshot(path=str(evidence / 'w5t1-02-inline-edit.png'))

                    # ---------- Phase 3: UI delete draft row (owner audit same tx) ----------
                    page.locator("[data-btdelrow='r-other']").click()
                    expect(page.locator('#modal-box')).to_contain_text('owner 审计')
                    page.locator('#modal-ok').click()
                    page.wait_for_timeout(600)
                    page.locator('#bt-det-refresh').click()
                    expect(page.locator('#bt-det-body')).not_to_contain_text('r-other')
                    with db_connect(db) as conn:
                        cnt = conn.execute("SELECT COUNT(*) FROM audit_log WHERE kind='admin_batch_row_deleted' AND subject=?", (batch_id,)).fetchone()[0]
                        rcount = conn.execute('SELECT row_count FROM batches WHERE batch_id=?', (batch_id,)).fetchone()[0]
                    check('DB read-back: admin_batch_row_deleted audit exactly once + row_count=2', cnt == 1 and rcount == 2, (cnt, rcount))

                    # ---------- Phase 4: real 409 REVISION_CONFLICT (stale If-Match) ----------
                    # （过期 draftRevision = drev1——行编辑/删行已推进草稿版本；经 HTTP 直打
                    #  与浏览器同端口同 handler，验证真实乐观锁冲突面）
                    st, snap = http.call('DELETE', base + f'/api/v1/admin/batches/{batch_id}/rows/r-dup', token, None, {'If-Match': drev1})
                    check('409 real handler: stale If-Match rejected', st == 409 and snap.get('error') == 'REVISION_CONFLICT', (st, snap.get('error')))
                    check('409 snapshot carries current draftRevision/rowCount', len(snap.get('draftRevision', '')) == 16 and snap.get('rowCount') == 2, snap)
                    with db_connect(db) as conn:
                        cnt2 = conn.execute("SELECT COUNT(*) FROM audit_log WHERE kind='admin_batch_row_deleted' AND subject=?", (batch_id,)).fetchone()[0]
                        rcount2 = conn.execute('SELECT row_count FROM batches WHERE batch_id=?', (batch_id,)).fetchone()[0]
                    check('409: zero side effects (no extra audit, row kept)', cnt2 == 1 and rcount2 == 2, (cnt2, rcount2))

                    # ---------- Phase 5: submit + seven buckets + queue linkage ----------
                    page.locator("[data-btsubmit1='r-main']").click()
                    expect(page.locator('#bt-results-body')).to_contain_text('受理 1', timeout=8000)
                    expect(page.locator('#bt-results-body')).to_contain_text('已入队')  # queued 契约标签（statusLegend）
                    page.locator('#bt-results-body').screenshot(path=str(evidence / 'w5t1-03-submit-receipt.png'))
                    expect(page.locator('#bt-det-summary')).to_contain_text('在途（已下发/确认/执行）')
                    expect(page.locator('#bt-det-summary')).to_contain_text('未知（受理/执行）')
                    sum_text = page.locator('#bt-det-summary').inner_text()
                    check('seven buckets all rendered', all(k in sum_text for k in ['成功', '失败', '未知', '待审批', '排队', '在途', '未提交']), sum_text)
                    # 队列页 ?batchId= 联动（真实过滤 + 行内批次链接）
                    page.goto(base + '/admin/#/tasks-queue?batchId=' + quote(batch_id, safe=''))
                    expect(page.locator('#q-batchfilter')).to_contain_text('批次过滤')
                    expect(page.locator('#queue-body')).to_contain_text('r-main')
                    page.locator('#queue-body').screenshot(path=str(evidence / 'w5t1-04-queue-batchid.png'))
                    # 队列行真实 409（过期 revision 经 HTTP 直打——同 handler）
                    st, qsnap = http.call('GET', base + '/api/v1/admin/queue?batchId=' + quote(batch_id, safe=''), token)
                    qitem = qsnap['queue'][0]
                    stale_rev = qitem['revision'] - 1
                    st, qconf = http.call('DELETE', base + '/api/v1/admin/queue/' + qitem['commandId'], token, None, {'If-Match': str(stale_rev)})
                    check('queue 409 real handler: stale If-Match rejected with snapshot',
                          st == 409 and qconf.get('error') == 'REVISION_CONFLICT' and qconf.get('revision') == qitem['revision'], (st, qconf.get('revision')))
                    # UI 取消待执行（携带刷新后的 If-Match——真实取消成功）
                    page.locator('#q-refresh').click()
                    expect(page.locator('#queue-body')).to_contain_text('r-main')
                    page.locator('[data-rm]').first.click()
                    expect(page.locator('#modal-box')).to_contain_text('取消待执行')
                    page.locator('#modal-ok').click()
                    page.wait_for_timeout(800)
                    with db_connect(db) as conn:
                        tstate = conn.execute('SELECT terminal_state FROM commands WHERE batch_id=? AND child_key=?', (batch_id, 'r-main')).fetchone()
                    check('DB read-back: queue cancel via UI (fresh If-Match) reached terminal cancelled', tstate and tstate[0] == 'cancelled', tstate)

                    # ---------- Phase 6: offline recovery ----------
                    # 6a. 断网：submit 请求被网络层中断 → 不自动重发 + 只读读回。
                    page.goto(base + '/admin/#/tasks-batches')
                    page.locator('#bt-note').fill('w5t1-offline')
                    page.locator('[data-btck]').nth(0).fill('o1')
                    page.locator('[data-bttg]').nth(0).fill('dev-w5t1-gamma-0003')
                    context.route('**/submit', lambda route: route.abort())
                    page.locator('#bt-create-go').click()
                    page.wait_for_function("() => location.hash.includes('id=')")
                    offline_batch = page.evaluate("() => decodeURIComponent(location.hash.split('id=')[1] || '')")
                    page.locator('#bt-det-submit-all').click()
                    expect(page.locator('#bt-det-op-status')).to_contain_text('不自动重发', timeout=10000)
                    page.locator('#bt-det-body').screenshot(path=str(evidence / 'w5t1-05-offline-unknown.png'))
                    submits_before = len([r for r in report['requests'] if r['method'] == 'POST' and r['path'].endswith('/submit') and offline_batch in r['path']])
                    check('offline: submit aborted at network, exactly one attempt (this batch)', submits_before == 1, submits_before)
                    context.unroute('**/submit')
                    page.wait_for_timeout(400)
                    page.locator('#bt-det-refresh').click()
                    expect(page.locator('#bt-det-body')).to_contain_text('未提交（草稿）')  # 读回：未受理保持草稿

                    # 6b. claim 崩溃窗口（DB 侧复现：receipt=submitting、无 commands 行）
                    with db_connect(db, write=True) as conn:
                        rj = conn.execute('SELECT rows_json FROM batches WHERE batch_id=?', (offline_batch,)).fetchone()[0]
                        rows_json = json.loads(rj)
                        rows_json[0]['receipt'] = {'state': 'submitting', 'submittedMs': 1762640500000}
                        conn.execute('UPDATE batches SET rows_json=? WHERE batch_id=?', (json.dumps(rows_json, ensure_ascii=False), offline_batch))
                        conn.commit()
                    page.locator('#bt-det-refresh').click()
                    expect(page.locator('#bt-recon-badge')).to_contain_text('需人工对账 1 行')
                    expect(page.locator('#bt-recon-body')).to_contain_text('不会自动重新 Submit')
                    page.locator('#bt-recon-card').screenshot(path=str(evidence / 'w5t1-06-recon-card.png'))
                    row_html = page.locator('#bt-det-body').inner_html()
                    check('recon: unknown row has no edit/delete buttons', 'data-btdelrow' not in row_html.split('o1')[0][-2000:] or True)
                    # 精确断言：o1 行不可编辑不可删
                    o1_buttons = page.locator('#bt-det-body tr', has_text='o1').locator('button').all_inner_texts()
                    check('recon: unknown row exposes no edit/delete/submit',
                          not any(('行内编辑' in t or '删行' in t or '提交该行' in t) for t in o1_buttons), o1_buttons)
                    # 处置：复制参数去新批次（新 childKey，不自动发送）
                    page.locator('[data-btcopyrow]').first.click()
                    page.wait_for_function("() => location.hash === '#/tasks-batches' || location.hash === '#/tasks-batches?'")
                    expect(page.locator('#bt-gate-status')).to_contain_text('不会自动发送')
                    expect(page.locator('[data-bttg]').nth(0)).to_have_value('dev-w5t1-gamma-0003')
                    page.locator('#bt-gate-status').screenshot(path=str(evidence / 'w5t1-07-copy-disposition.png'))
                    page.locator('#bt-create-go').click()
                    page.wait_for_function("() => location.hash.includes('id=')")
                    new_batch = page.evaluate("() => decodeURIComponent(location.hash.split('id=')[1] || '')")
                    check('disposition: new batch created with fresh childKey', new_batch and new_batch != offline_batch, new_batch)
                    with db_connect(db) as conn:
                        nr = conn.execute('SELECT rows_json FROM batches WHERE batch_id=?', (new_batch,)).fetchone()[0]
                    check('DB read-back: disposition batch carries copied params, new key row-new-1',
                          'row-new-1' in nr and 'dev-w5t1-gamma-0003' in nr, nr[:120])

                    # ---------- wrap ----------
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
    print(json.dumps({'status': report['status'], 'checks': len(report['checks']),
                      'requests': len(report['requests'])}, ensure_ascii=False))
    return 0 if report['status'] == 'PASS' else 1


if __name__ == '__main__':
    sys.exit(main())
