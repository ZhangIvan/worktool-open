"""Isolated loopback browser E2E for queue per-item cancel (P3-CANCEL-QUEUE).

Real compiled server -> fresh SQLite -> synthetic queued commands -> real browser.
Covers the lane contract end to end:
  - per-item atomic cancel (synthetic outbox failure for ONE command => partial
    completion, failed item stays queued with no receipt, others cancelled with
    exactly one 101018 receipt each);
  - honest partial-success UI (itemized counts, no fake full success);
  - unknown lock persists across page refresh (sessionStorage) and blocks
    resubmission;
  - reconciliation read-back (/api/v1/admin/queue/clears) gates the explicit
    unlock; an empty queue is never treated as proof of success;
  - recovery: after the fault is removed, re-clear cancels the remaining item.

Never uses a user's browser profile, existing database, credentials, or any
remote server. Keeps all evidence; token never printed into reports.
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


def admin_api(base, token, method, path, body=None):
    data = json.dumps(body).encode() if body is not None else None
    request = Request(base + path, data=data, method=method, headers={
        'Authorization': 'Bearer ' + token,
        **({'Content-Type': 'application/json'} if data else {})})
    with urlopen(request, timeout=10) as response:
        payload = response.read()
        return response.status, json.loads(payload) if payload else None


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
    db = scratch / 'isolated-queue.db'
    if db.exists():
        raise RuntimeError('Refusing to reuse an existing database; use a fresh run directory')
    binary = args.server_binary.resolve(strict=True)
    env = {k: v for k, v in os.environ.items()
           if not k.upper().startswith(('WT_', 'WORKTOOL'))}
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        port = sock.getsockname()[1]
    base = f'http://127.0.0.1:{port}'
    argv = [str(binary), '-db', str(db), '-listen', f'127.0.0.1:{port}',
            '-admin-ui', str(root / 'admin')]
    hidden = getattr(subprocess, 'CREATE_NO_WINDOW', 0)
    issue = subprocess.run(argv + ['-issue-admin-token'], cwd=scratch,
                           env=env, capture_output=True, text=True, encoding='utf-8', creationflags=hidden)
    if issue.returncode:
        raise RuntimeError('Isolated token issuance failed; credentials suppressed')
    token = next(line.split('=', 1)[1] for line in issue.stdout.splitlines()
                 if line.startswith('ADMIN_TOKEN='))
    target = 'isolated-queue-target'
    report = {'scope': 'LOCAL_BROWSER_HTTP_SQLITE_ONLY', 'deviceE2E': 'NOT_RUN',
              'binarySha256': hashlib.sha256(binary.read_bytes()).hexdigest(),
              'adminSha256': hashlib.sha256((root / 'admin/index.html').read_bytes()).hexdigest(),
              'target': target, 'checks': [], 'requests': [], 'status': 'FAIL'}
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

            # 合成数据：3 条真实排队指令（L0 503，无设备连接即留 queued）。
            command_ids = []
            for i in range(3):
                status, body = admin_api(base, token, 'POST', '/api/v1/admin/commands', {
                    'target': target, 'type': 503,
                    'params': {'receivedContent': f'p3-e2e-{i}'}})
                assert status == 201, (status, body)
                command_ids.append(body['commandId'])
            status, body = admin_api(base, token, 'GET', f'/api/v1/admin/queue?target={target}')
            assert status == 200 and body['count'] == 3, (status, body)

            # 定向故障注入：仅第 2 条指令的 outbox 插入失败（单条回执写失败 →
            # 该条取消整体回滚；其余条目正常取消——真实部分成功场景）。
            victim = command_ids[1]
            with sqlite3.connect(db, timeout=10) as connection:
                connection.execute(
                    "CREATE TRIGGER p3_e2e_synth_fail BEFORE INSERT ON outbox "
                    f"WHEN NEW.command_id = '{victim}' "
                    "BEGIN SELECT RAISE(ABORT,'synthetic storage failure'); END")

            with sync_playwright() as p:
                browser = p.chromium.launch(headless=True)
                try:
                    context = browser.new_context(viewport={'width': 1440, 'height': 1000})
                    context.route('**/*', lambda route: route.continue_()
                                  if urlsplit(route.request.url).netloc == f'127.0.0.1:{port}'
                                  else route.abort())
                    page = context.new_page()
                    page.on('request', lambda r: report['requests'].append(
                        {'method': r.method, 'path': urlsplit(r.url).path}))
                    page.goto(base + '/admin/#token=' + quote(token, safe=''))
                    page.wait_for_function("!location.hash.includes('token=')")

                    # —— 步骤 1：真实部分成功（UI 如实报告，不冒充全部成功）——
                    page.goto(base + '/admin/#/tasks-queue')
                    expect(page.locator('#q-summary')).to_contain_text('待执行 3 条')
                    page.get_by_text('更多操作（清空指定目标的待执行指令）', exact=True).click()
                    page.locator('#q-clear-target').fill(target)
                    page.locator('#q-clear').click()
                    with page.expect_response(lambda r: r.request.method == 'DELETE'
                                              and urlsplit(r.url).path == '/api/v1/admin/queue') as pending:
                        page.locator('#modal-ok').click()
                    response = pending.value
                    body = response.json()
                    assert response.status == 200, (response.status, body)
                    assert body['attempted'] == 3 and body['cleared'] == 2 and body['failed'] == 1 \
                        and body['skipped'] == 0 and body['truncated'] is False, body
                    assert len(body['commandIds']) == 2 and victim not in body['commandIds'], body
                    failed = [r for r in body['results'] if r['status'] == 'failed']
                    assert len(failed) == 1 and failed[0]['commandId'] == victim \
                        and 'synthetic storage failure' in failed[0]['error'], body
                    expect(page.locator('body')).to_contain_text('清空部分完成')
                    expect(page.locator('body')).to_contain_text('失败 1 条')
                    report['checks'].append('partial completion: itemized 200 receipt (2 cancelled / 1 failed), UI reports honestly')
                    page.screenshot(path=str(evidence / 'queue-partial.png'), full_page=True)
                    expect(page.locator('#q-summary')).to_contain_text('待执行 1 条')
                    report['checks'].append('failed item stays queued (atomic rollback, no cancelled-without-receipt state)')

                    # —— 步骤 2：未知锁（响应不可达 → unknown，跨刷新保持）——
                    with sqlite3.connect(db, timeout=10) as connection:
                        connection.execute('DROP TRIGGER p3_e2e_synth_fail')
                    state = {'aborted': False}

                    def abort_next_clear(route):
                        if route.request.method == 'DELETE' \
                                and urlsplit(route.request.url).path == '/api/v1/admin/queue' \
                                and not state['aborted']:
                            state['aborted'] = True
                            route.abort()
                        else:
                            route.continue_()
                    context.route('**/*', abort_next_clear)
                    page.locator('#q-clear').click()
                    page.locator('#modal-ok').click()
                    expect(page.locator('#q-locks')).to_contain_text('结果未知')
                    expect(page.locator('#q-locks')).to_contain_text('空队列不能证明本次请求完成')
                    page.screenshot(path=str(evidence / 'queue-unknown-lock.png'), full_page=True)
                    # 锁拦截重复提交：无新 DELETE 发出。
                    deletes_before = sum(1 for r in report['requests']
                                         if r['method'] == 'DELETE' and r['path'] == '/api/v1/admin/queue')
                    page.locator('#q-clear').click()
                    expect(page.locator('body')).to_contain_text('不要重复清空')
                    deletes_after = sum(1 for r in report['requests']
                                        if r['method'] == 'DELETE' and r['path'] == '/api/v1/admin/queue')
                    assert deletes_after == deletes_before, 'unknown lock must block resubmission'
                    context.unroute('**/*', abort_next_clear)
                    report['checks'].append('unknown outcome locks target; resubmission blocked, no duplicate DELETE')

                    # 刷新（同会话）：未知锁保持——不因刷新静默放行。
                    page.reload()
                    expect(page.locator('#q-locks')).to_contain_text('结果未知')
                    locked_value = page.evaluate("sessionStorage.getItem('wt.admin.qclear.locks')")
                    assert locked_value and 'unknown' in locked_value, locked_value
                    report['checks'].append('unknown lock survives page refresh via sessionStorage')
                    page.get_by_text('更多操作（清空指定目标的待执行指令）', exact=True).click()

                    # —— 步骤 3：对账读回 → 显式解除 → 可恢复重清 ——
                    with page.expect_response(lambda r: urlsplit(r.url).path == '/api/v1/admin/queue/clears') as pending:
                        page.locator('[data-qrec]').first.click()
                    assert pending.value.status == 200
                    out_panel = page.locator('[data-qrecout]')
                    expect(out_panel).to_contain_text('取消 2 条')
                    expect(out_panel).to_contain_text('失败 1 条')
                    report['checks'].append('reconciliation read-back shows server-side partial record (empty queue never used as proof)')
                    unlock = page.locator('[data-qunlock]')
                    expect(unlock).to_be_enabled()
                    unlock.click()
                    page.locator('#modal-ok').click()
                    expect(page.locator('#q-locks')).not_to_contain_text('结果未知')
                    page.screenshot(path=str(evidence / 'queue-reconciled.png'), full_page=True)
                    report['checks'].append('explicit unlock only after successful reconciliation read')

                    page.locator('#q-clear-target').fill(target)
                    page.locator('#q-clear').click()
                    page.locator('#modal-ok').click()
                    expect(page.locator('body')).to_contain_text('服务端已确认取消 1 条')
                    expect(page.locator('#q-summary')).to_contain_text('待执行 0 条')
                    assert page.evaluate("sessionStorage.getItem('wt.admin.qclear.locks')") is None
                    report['checks'].append('recovery: re-clear cancels remaining item; lock store clean')
                    page.screenshot(path=str(evidence / 'queue-recovered.png'), full_page=True)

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
            # 收尾只读断言（真实落库）：3 条全部 cancelled、每条恰 1 份 101018、
            # 聚合审计机读可解析。
            try:
                with sqlite3.connect(f'file:{db.as_posix()}?mode=ro', uri=True) as connection:
                    states = dict(connection.execute(
                        'SELECT command_id, state FROM commands').fetchall())
                    assert all(s == 'cancelled' for s in states.values()), states
                    receipts = connection.execute(
                        "SELECT command_id, count(*) FROM outbox "
                        "WHERE kind='exec_result' AND payload LIKE '%101018%' "
                        "GROUP BY command_id").fetchall()
                    assert len(receipts) == 3 and all(c == 1 for _, c in receipts), receipts
                    audits = [d for (d,) in connection.execute(
                        "SELECT detail FROM audit_log WHERE kind='admin_queue_cleared'")]
                    assert len(audits) == 2 and all(json.loads(d) for d in audits), audits
                    report['checks'].append('read-only SQLite: 3 cancelled, one 101018 receipt each, machine-readable clear audits')
            except Exception as error:
                report['status'] = 'FAIL'
                report['finalAssertError'] = str(error).replace(token, '[REDACTED]')
            (evidence / 'RESULT.json').write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding='utf-8')
    print(json.dumps({'status': report['status'], 'checks': report['checks'],
                      'evidence': str(evidence)}, ensure_ascii=False))
    return 0 if report['status'] == 'PASS' else 1


if __name__ == '__main__':
    raise SystemExit(main())
