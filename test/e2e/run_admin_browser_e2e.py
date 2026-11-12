"""Real loopback browser -> compiled server -> fresh SQLite, never a device E2E.

Requires locally installed Python Playwright/browser. Keeps all evidence; never
uses a user's browser profile, existing database, credentials, or remote server.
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
    db = scratch / 'isolated-admin.db'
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
            '-admin-ui', str(root / 'admin'), '-enable-robot-registry']
    hidden = getattr(subprocess, 'CREATE_NO_WINDOW', 0)
    issue = subprocess.run(argv + ['-issue-admin-token'], cwd=scratch,
                           env=env, capture_output=True, text=True, encoding='utf-8', creationflags=hidden)
    # Never print token issuance stdout/stderr or include it in reports.
    if issue.returncode:
        raise RuntimeError('Isolated token issuance failed; credentials suppressed')
    token = next(line.split('=', 1)[1] for line in issue.stdout.splitlines()
                 if line.startswith('ADMIN_TOKEN='))
    report = {'scope': 'LOCAL_BROWSER_HTTP_SQLITE_ONLY', 'deviceE2E': 'NOT_RUN',
              'binarySha256': hashlib.sha256(binary.read_bytes()).hexdigest(),
              'adminSha256': hashlib.sha256((root/'admin/index.html').read_bytes()).hexdigest(),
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
            with sync_playwright() as p:
                browser = p.chromium.launch(headless=True)
                try:
                    context = browser.new_context(viewport={'width': 1440, 'height': 1000})
                    # No network escape or user browser/profile. No HAR, token or body capture.
                    context.route('**/*', lambda route: route.continue_()
                                  if urlsplit(route.request.url).netloc == f'127.0.0.1:{port}'
                                  else route.abort())
                    page = context.new_page()
                    page.on('request', lambda r: report['requests'].append(
                        {'method': r.method, 'path': urlsplit(r.url).path}))
                    page.goto(base + '/admin/#token=' + quote(token, safe=''))
                    page.wait_for_function("!location.hash.includes('token=')")
                    page.goto(base + '/admin/#/robots')
                    expect(page.locator('#rr-register')).to_be_enabled()
                    page.locator('#rr-id').fill('isolated-browser-robot')
                    page.locator('#rr-register').click()
                    expect(page.locator('#rr-list')).to_contain_text('isolated-browser-robot')
                    expect(page.locator('#rr-binding')).to_contain_text('未绑定设备')
                    expect(page.locator('#rr-bind')).to_be_disabled()
                    page.reload()
                    expect(page.locator('#rr-list')).to_contain_text('isolated-browser-robot')
                    report['checks'].append('robot registration survives page reload; no device binding')
                    page.screenshot(path=str(evidence/'robot-registry.png'), full_page=True)
                    page.goto(base + '/admin/#/tasks-queue')
                    expect(page.locator('#q-summary')).to_contain_text('待执行 0 条')
                    page.get_by_text('更多操作（清空指定目标的待执行指令）', exact=True).click()
                    page.locator('#q-clear-target').fill('isolated-empty-target')
                    page.locator('#q-clear').click()
                    with page.expect_response(lambda r: r.request.method == 'DELETE'
                                              and urlsplit(r.url).path == '/api/v1/admin/queue') as pending:
                        page.locator('#modal-ok').click()
                    response = pending.value
                    assert response.status == 200
                    body = response.json()
                    # P3-CANCEL-QUEUE 逐条部分成功契约：零排队 = attempted 0 的
                    # 自洽空结果（results/计数/commandIds 一致），不再是裸三字段。
                    assert body == {'target': 'isolated-empty-target', 'attempted': 0, 'cleared': 0,
                                    'skipped': 0, 'failed': 0, 'results': [], 'commandIds': [],
                                    'truncated': False}, body
                    expect(page.locator('body')).to_contain_text('服务端已确认取消 0 条')
                    deletes = [r for r in report['requests'] if r['method'] == 'DELETE']
                    assert len(deletes) == 1
                    report['checks'].append('single confirmed empty-target clear; exact per-item HTTP receipt and UI')
                    page.screenshot(path=str(evidence/'queue-confirmed.png'), full_page=True)
                    with sqlite3.connect(f'file:{db.as_posix()}?mode=ro', uri=True) as connection:
                        assert connection.execute('SELECT count(*) FROM commands').fetchone()[0] == 0
                        assert connection.execute('SELECT count(*) FROM command_events').fetchone()[0] == 0
                        assert connection.execute('SELECT robot_id FROM robot_registry_candidate').fetchall() == [('isolated-browser-robot',)]
                        assert connection.execute('SELECT count(*) FROM devices').fetchone()[0] == 0
                    report['checks'].append('read-only SQLite: exact registered robot, zero devices/bindings/commands/events')
                    assert sum(r['method'] == 'POST' and r['path'] == '/api/v1/admin/robots'
                               for r in report['requests']) == 1
                    assert not any(r['method'] == 'POST' and r['path'] != '/api/v1/admin/robots'
                                   for r in report['requests'])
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
            (evidence/'RESULT.json').write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding='utf-8')
    print(json.dumps({'status': report['status'], 'checks': report['checks'],
                      'evidence': str(evidence)}, ensure_ascii=False))
    return 0 if report['status'] == 'PASS' else 1


if __name__ == '__main__':
    raise SystemExit(main())
