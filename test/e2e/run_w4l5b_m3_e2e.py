# -*- coding: utf-8 -*-
"""W4 L5b (M3 admin face) browser E2E: cron create-with-timezone -> edit change
timezone -> local wall-clock preview verified against server next_fire, and
token rotate full chain (real handler -> HTTP -> DB read-back) + readonly face.

Real loopback browser -> BuildRevision-injected server build -> fresh SQLite.
Never a device E2E: no real devices, no external network (context route aborts
anything off-loopback), own subprocess, request log keeps method+path only.
Isolation discipline mirrors test/e2e/run_w3a_admin_browser_e2e.py.

Usage (cwd = repo root):
  python -I test/e2e/run_w4l5b_m3_e2e.py --scratch-dir <empty> --evidence-dir <empty> \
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
    """BuildRevision 注入构建（run_r3_visual_forensics.build_server 同款纪律）。"""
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

    def call(self, method, url, token, body=None):
        data = json.dumps(body).encode() if body is not None else None
        req = Request(url, data=data, method=method,
                      headers={"Authorization": "Bearer " + token,
                               **({"Content-Type": "application/json"} if data else {})})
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
            raise RuntimeError('git rev-parse failed')
        build_info = build_server(REPO, scratch / 'build' / 'server.exe', rev.stdout.strip())
    db = scratch / 'w4l5b-m3.db'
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

            # ---------- Seed (real handler path): robot token + readonly token ----------
            st, issued = http.call('POST', base + '/api/v1/admin/robots/robot-m3-e2e/openapi-tokens',
                                   token, {'tenant': 'default'})
            check('seed robot token issued via real handler', st == 201 and issued.get('token'), (st, issued.get('robotId')))
            st, issued_ro = http.call('POST', base + '/api/v1/admin/robots/robot-m3-ro/openapi-tokens',
                                      token, {'tenant': 'default', 'scope': 'readonly'})
            check('seed readonly token issued (scope=readonly)', st == 201 and issued_ro.get('token'), (st, issued_ro.get('scope')))
            robot_raw = issued['token']
            readonly_raw = issued_ro['token']
            old_prefix = hashlib.sha256(robot_raw.encode()).hexdigest()[:8]
            ro_prefix = hashlib.sha256(readonly_raw.encode()).hexdigest()[:8]

            # readonly face through real gate: GET tokens OK, admin write 403 READONLY_SCOPE
            st, _ = http.call('GET', base + '/api/v1/admin/tokens', readonly_raw)
            check('readonly GET /admin/tokens = 200 (frozen whitelist)', st == 200, st)
            st, body403 = http.call('POST', base + f'/api/v1/admin/tokens/{ro_prefix}/rotate', readonly_raw)
            check('readonly write (rotate) = 403 READONLY_SCOPE', st == 403 and body403.get('error') == 'READONLY_SCOPE', (st, body403.get('error')))
            st, _ = http.call('GET', base + '/api/v1/admin/devices', readonly_raw)
            check('readonly off-whitelist GET stays 401 fail-closed', st == 401, st)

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

                    # ---------- M3-2 Phase A: cron create with timezone (UI -> real handler) ----------
                    page.goto(base + '/admin/#/tasks-cron')
                    expect(page.locator('#cj-body')).to_contain_text('暂无定时任务')
                    page.locator('#cjr-name').fill('e2e-上海巡检')
                    page.locator('#cjr-target').fill('robot-m3-e2e')
                    page.locator('#cjr-type').fill('503')
                    page.locator('#cjr-expr').fill('0 9 * * *')
                    page.locator('#cjr-tz').select_option('Asia/Shanghai')
                    # 预览（保存前）：墙钟重标 + 取法说明
                    page.locator('#cjr-preview').click()
                    expect(page.locator('#cjr-preview-out')).to_contain_text('墙钟预览')
                    expect(page.locator('#cjr-preview-out')).to_contain_text('09:00（Shanghai 墙钟）')
                    page.locator('#cjr-preview-out').screenshot(path=str(evidence / 'l5b-01-preview-shanghai.png'))
                    page.locator('#cjr-create').click()
                    expect(page.locator('#modal-box')).to_contain_text('Asia/Shanghai')
                    expect(page.locator('#modal-box')).to_contain_text('立即启用')
                    page.locator('#modal-ok').click()
                    expect(page.locator('#cj-body')).to_contain_text('e2e-上海巡检', timeout=15000)
                    page.locator('#cj-refresh').click()
                    expect(page.locator('#cj-body')).to_contain_text('Asia/Shanghai')
                    expect(page.locator('#cj-body')).to_contain_text('09:00 +08:00')
                    page.locator('#cj-today').screenshot(path=str(evidence / 'l5b-02-created-shanghai.png'))
                    with db_connect(db) as conn:
                        row = conn.execute("SELECT timezone, next_fire_ms, enabled FROM cron_jobs WHERE name='e2e-上海巡检'").fetchone()
                    check('DB read-back: created with timezone=Asia/Shanghai enabled', row and row[0] == 'Asia/Shanghai' and row[2] == 1, row)
                    next_fire_ms = row[1]
                    # 权威墙钟断言：next_fire 按上海解释 = 墙钟 09:00 +08:00（本地墙钟由 UI 的服务端投影行呈现）
                    wall = datetime.fromtimestamp(next_fire_ms / 1000, tz=timezone.utc).astimezone(
                        zoneinfo_zone('Asia/Shanghai'))
                    check('next_fire wall clock in job tz is 09:00 (+08:00)', (wall.hour, wall.minute, wall.utcoffset().total_seconds()) == (9, 0, 8 * 3600), str(wall))
                    expect(page.locator('#cj-body')).to_contain_text('UTC+08:00')

                    # ---------- M3-2 Phase B: edit -> change timezone -> preview correct ----------
                    page.locator("[data-cjedit]").first.click()
                    expect(page.locator('#cjr-tz')).to_have_value('Asia/Shanghai')
                    expect(page.locator('#cjr-edit-band')).to_contain_text('服务端下次触发')
                    page.locator('#cjr-edit-band').screenshot(path=str(evidence / 'l5b-03-edit-band-before.png'))
                    page.locator('#cjr-tz').select_option('Asia/Tokyo')
                    page.locator('#cjr-preview').click()
                    expect(page.locator('#cjr-preview-out')).to_contain_text('Tokyo 墙钟')
                    page.locator('#cjr-create').click()
                    expect(page.locator('#modal-box')).to_contain_text('Asia/Tokyo')
                    page.locator('#modal-ok').click()
                    expect(page.locator('#cjr-edit-band')).to_contain_text('UTC+09:00', timeout=15000)
                    page.locator('#cjr-edit-band').screenshot(path=str(evidence / 'l5b-04-edit-band-after-put.png'))
                    with db_connect(db) as conn:
                        row2 = conn.execute("SELECT timezone, next_fire_ms FROM cron_jobs WHERE name='e2e-上海巡检'").fetchone()
                    check('DB read-back: timezone updated to Asia/Tokyo', row2[0] == 'Asia/Tokyo', row2)
                    wall2 = datetime.fromtimestamp(row2[1] / 1000, tz=timezone.utc).astimezone(zoneinfo_zone('Asia/Tokyo'))
                    check('PUT recalc: next_fire wall clock in Tokyo is 09:00 (+09:00)', (wall2.hour, wall2.minute, wall2.utcoffset().total_seconds()) == (9, 0, 9 * 3600), str(wall2))
                    # UI 预览正确性：编辑带显示的服务端墙钟 = DB next_fire 在 Tokyo 的墙钟
                    tokyo_text = f'{wall2.strftime("%Y-%m-%d %H:%M")} UTC+09:00'
                    expect(page.locator('#cjr-edit-band')).to_contain_text(tokyo_text)
                    page.locator('#cj-refresh').click()
                    expect(page.locator('#cj-body')).to_contain_text('Asia/Tokyo')
                    page.locator('#cj-body').screenshot(path=str(evidence / 'l5b-05-list-tokyo.png'))

                    # ---------- M3-3: token rotate full chain (UI -> real handler -> HTTP -> DB) ----------
                    page.goto(base + '/admin/#/int-api')
                    expect(page.locator('#tk-body')).to_contain_text(old_prefix)
                    expect(page.locator('#tk-body')).to_contain_text('readonly（只读）')
                    expect(page.locator('#tk-body')).to_contain_text('写操作 403 READONLY_SCOPE')
                    page.locator('#tk-body').screenshot(path=str(evidence / 'l5b-06-tokens-before-rotate.png'))
                    page.locator(f"[data-tkrot^='{old_prefix}']").click()  # 属性值含 |robotId 后缀，取前缀匹配
                    expect(page.locator('#modal-box')).to_contain_text('仅此一次显示')
                    page.locator('#modal-ok').click()
                    expect(page.locator('#tk-rotated')).to_contain_text('轮换链', timeout=15000)
                    expect(page.locator('#tk-rotated')).to_contain_text(f'{old_prefix}…（旧，已吊销）')
                    new_raw = page.locator('#tk-rotated .mono').last.inner_text().strip()
                    check('rotate receipt exposes new raw token exactly once', len(new_raw) >= 32 and new_raw != robot_raw, new_raw[:6] + '…')
                    page.locator('#tk-rotated').screenshot(path=str(evidence / 'l5b-07-rotate-receipt.png'))
                    new_hash = hashlib.sha256(new_raw.encode()).hexdigest()
                    with db_connect(db) as conn:
                        old_row = conn.execute('SELECT status FROM api_tokens WHERE token_hash=?', (hashlib.sha256(robot_raw.encode()).hexdigest(),)).fetchone()
                        new_row = conn.execute('SELECT status, rotated_from, scope FROM api_tokens WHERE token_hash=?', (new_hash,)).fetchone()
                    check('DB read-back: old row revoked', old_row and old_row[0] == 'revoked', old_row)
                    check('DB read-back: new row active with rotated_from=old[:8] and scope inherited',
                          new_row and new_row[0] == 'active' and new_row[1] == old_prefix and new_row[2] == 'robot', new_row)
                    # 列表读回：新行带「轮换自」链
                    expect(page.locator('#tk-body')).to_contain_text(f'轮换自 {old_prefix}')
                    page.locator('#tk-body').screenshot(path=str(evidence / 'l5b-08-tokens-after-rotate.png'))
                    # 旧原始值立即失效（真实鉴权路径复验）
                    st, _ = http.call('GET', base + '/api/v1/admin/tokens', robot_raw)
                    check('old raw token rejected (revoked) on admin face', st == 401, st)
                    st, _ = http.call('GET', base + '/api/v1/admin/tokens', new_raw)
                    check('robot-scope new token stays off admin face (401, scope inherited)', st == 401, st)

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


def zoneinfo_zone(name):
    import zoneinfo
    return zoneinfo.ZoneInfo(name)


if __name__ == '__main__':
    sys.exit(main())
