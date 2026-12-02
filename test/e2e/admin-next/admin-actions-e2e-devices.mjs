// admin-actions-e2e-devices — Devices view contract-gap E2E (real clicks + server read-back, no real device needed).
//
// Covers the device/robot lane in admin-next/src/views/Devices.tsx against the production server binary (default flags):
//   1. Robot registry section (GET /robots under default flags without -enable-robot-registry):
//      proves the server returns 409 ROBOT_REGISTRY_DISABLED and the UI surfaces the verbatim message while disabling mutations.
//   2. Device runtime-window drawer (PUT /settings/device/{id}/runtime-window + POST /settings/device.{id}.runtime_window/reconcile):
//      - initial desired=0 state and 409 NOTHING_TO_RECONCILE surfaced verbatim when clicking reconcile before save
//      - client-side validation (0..1439 and startMinute < endMinute) disables save
//      - real click save -> server GET /settings deviceConfigs read-back + drawer close/reopen read-back
//      - real click reconcile on offline device -> 200 601 command queued, verified via GET /commands/{id} and GET /queue
//      - same-version reconcile replay (replay=true) surfaced verbatim
//      - paused device reconcile -> 409 DEVICE_PAUSED surfaced verbatim, then resume -> new version (desired=2) 601 dispatched.
import { chromium } from 'playwright';
import fs from 'node:fs';
import path from 'node:path';
import { randomBytes } from 'node:crypto';
import { execFileSync, spawn } from 'node:child_process';

const BASE = process.env.WT_BASE || 'http://127.0.0.1:8471';
const AT = process.env.WT_AT;
const APT = process.env.WT_APT;
const SRC = process.env.WT_SRC || path.resolve('../../../admin-next/src');
const OUT = process.env.WT_OUT || path.resolve('../../../local-private/evidence/admin-actions-devices');
const log = (...a) => console.log(...a);
if (!AT || !APT) {
  log('FATAL: 需要 WT_AT / WT_APT');
  process.exit(2);
}

// ---- routes / API paths from source -------------------------------------------------------------
const APP = fs.readFileSync(path.join(SRC, 'App.tsx'), 'utf8');
const ROUTES = Object.fromEntries([...APP.matchAll(/<Route path="([^"]+)" element={<(\w+)/g)].map((m) => [m[2], m[1]]));
const EP = fs.readFileSync(path.join(SRC, 'api/endpoints.ts'), 'utf8');
const B = /const B = '([^']+)'/.exec(EP)[1];
const P = {
  devices: B + '/devices',
  robots: B + '/robots',
  settings: B + '/settings',
  commands: B + '/commands',
  queue: B + '/queue',
  serverVersion: B + '/server-version',
};
log('routes: Devices=' + ROUTES.Devices + ' api base: ' + B);

// ---- API helpers ----------------------------------------------------------------------------------
const api = async (p, method = 'GET', body = null, token = AT) => {
  const r = await fetch(BASE + p, {
    method,
    headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
    body: body === null ? undefined : JSON.stringify(body),
  });
  const text = await r.text();
  let json = null;
  try { json = JSON.parse(text); } catch {}
  return { status: r.status, json, text };
};
const pair = async (body) => {
  const r = await fetch(BASE + '/api/v2/pair', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
  const text = await r.text();
  let json = null;
  try { json = JSON.parse(text); } catch {}
  return { status: r.status, json, text };
};
const wait = (ms) => new Promise((r) => setTimeout(r, ms));
const waitUntil = async (fn, timeoutMs, intervalMs = 300) => {
  const t0 = Date.now();
  let v;
  while (Date.now() - t0 < timeoutMs) {
    v = await fn();
    if (v) return v;
    await wait(intervalMs);
  }
  return await fn();
};

// ---- results / browser ----------------------------------------------------------------------------
const results = [];
const check = (name, ok, detail = '') => {
  results.push({ name, ok, detail: String(detail).slice(0, 600) });
  log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + String(detail).slice(0, 300) : ''}`);
  if (!ok) process.exitCode = 1;
};

const browser = await chromium.launch({ headless: true, args: ['--no-sandbox'] });
const ctx = await browser.newContext({ viewport: { width: 1400, height: 950 } });
const page = await ctx.newPage();
const pageErrors = [];
const consoleErrors = [];
const badResponses = [];
page.on('pageerror', (e) => pageErrors.push(String(e.message || e).slice(0, 200)));
page.on('console', (m) => {
  if (m.type() === 'error' && !/^Failed to load resource:/.test(m.text())) consoleErrors.push(m.text().slice(0, 200));
});
page.on('response', (r) => {
  if (r.url().includes(B + '/') && r.status() >= 400) {
    badResponses.push(`${r.status()} ${r.request().method()} ${r.url().replace(BASE, '')}`);
  }
});
page.on('dialog', (d) => void d.accept());

const shot = (n) => page.screenshot({ path: path.join(OUT, `actions-devices-${n}.png`), fullPage: false });
const UI = BASE + '/admin/';
const go = async (route) => {
  await page.goto(UI + '#' + route, { waitUntil: 'networkidle' });
  await wait(500);
};
const markToasts = () =>
  page.evaluate(() => {
    document.querySelectorAll('.toast').forEach((e) => e.setAttribute('data-e2e-seen', '1'));
  });
const lastToast = async (re, ms = 12000) =>
  waitUntil(async () => {
    const ts = await page.locator('.toast:not([data-e2e-seen])').allInnerTexts();
    return ts.find((t) => re.test(t)) || '';
  }, ms, 200);
const clickAwait = async (loc, re, ms = 12000) => {
  await markToasts();
  await loc.click();
  return lastToast(re, ms);
};
const rowFor = (needle) => page.locator('tbody tr', { hasText: needle }).first();


// 第二实例用:同源生产服务端二进制(容器里在 /src/bin/*/worktool-open-server)
function findServerBinary() {
  if (process.env.WT_SERVER_BIN && fs.existsSync(process.env.WT_SERVER_BIN)) return process.env.WT_SERVER_BIN;
  const repoRoot = path.resolve(SRC, '../..');
  const binDir = path.join(repoRoot, 'bin');
  if (fs.existsSync(binDir)) {
    for (const entry of fs.readdirSync(binDir)) {
      const candidate = path.join(binDir, entry, 'worktool-open-server');
      if (fs.existsSync(candidate)) return candidate;
    }
  }
  return null;
}
const apiAt = (base, token) => async (p, method = 'GET', body = null) => {
  const r = await fetch(base + p, {
    method,
    headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
    body: body === null ? undefined : JSON.stringify(body),
  });
  const text = await r.text();
  let json = null;
  try { json = JSON.parse(text); } catch {}
  return { status: r.status, json, text };
};
const loginAt = async (base, adminToken) => {
  await page.goto(base + '/admin/', { waitUntil: 'networkidle' });
  await page.waitForSelector('#tk-admin', { timeout: 15000 });
  await page.fill('#tk-admin', adminToken);
  await page.click('button.btn-primary');
  await page.waitForSelector('h2:has-text("调度总览")', { timeout: 15000 });
};
const goAt = async (base, route) => {
  await page.goto(base + '/admin/#' + route, { waitUntil: 'networkidle' });
  await wait(600);
};

const DEV = 'e2e-rw-' + Date.now().toString(36);
let rbProc = null;
const DOMAIN = `device.${DEV}.runtime_window`;

try {
  // ---- login --------------------------------------------------------------------------------------
  await page.goto(UI, { waitUntil: 'networkidle' });
  await page.waitForSelector('#tk-admin', { timeout: 15000 });
  await page.fill('#tk-admin', AT);
  await page.fill('#tk-approver', APT);
  await page.click('button.btn-primary');
  await page.waitForSelector('h2:has-text("调度总览")', { timeout: 15000 });
  check('D0 管理令牌 + 审批令牌登录进入调度总览', true);

  // ---- pair an offline device through UI pairing code + public /api/v2/pair -----------------------
  await go(ROUTES.Devices);
  await page.locator('button', { hasText: '签发配对码' }).click();
  await page.waitForSelector('.paircode', { timeout: 10000 });
  const code = (await page.locator('.paircode').innerText()).trim();
  const hex = (n) => randomBytes(n).toString('hex');
  const pr = await pair({
    pairingCode: code,
    deviceId: DEV,
    deviceName: 'E2E 运行时段离线机',
    ed25519PublicKey: hex(32),
    x25519EphemeralPublicKey: hex(32),
  });
  check(
    'D1 签发配对码并经公开配对接口建立离线设备',
    pr.status === 201 && pr.json?.deviceId === DEV,
    `status=${pr.status} id=${DEV}`,
  );
  await page.locator('button', { hasText: '刷新' }).first().click();
  await waitUntil(async () => (await rowFor(DEV.slice(0, 14)).count()) > 0, 15000);
  check('D1b 设备台账渲染该离线设备行', (await rowFor(DEV.slice(0, 14)).count()) > 0);

  // ---- Robot registry (default server flags: -enable-robot-registry is OFF) -----------------------
  const srvRobots = await api(P.robots);
  const regDisabledLoc = page.locator('[data-testid="robot-registry-disabled"]');
  await regDisabledLoc.waitFor({ timeout: 12000 });
  const regNoticeText = await regDisabledLoc.innerText();
  const regInputDisabled = await page.locator('[data-testid="robot-register-input"]').isDisabled();
  const regBtnDisabled = await page.locator('[data-testid="robot-register-btn"]').isDisabled();
  check(
    'R1 默认旗标下 GET /robots 返回 409 ROBOT_REGISTRY_DISABLED,界面展示服务端原话并禁用登记操作',
    srvRobots.status === 409 &&
      srvRobots.json?.error === 'ROBOT_REGISTRY_DISABLED' &&
      regNoticeText.includes('ROBOT_REGISTRY_DISABLED') &&
      regNoticeText.includes(srvRobots.json?.message ?? '') &&
      regNoticeText.includes('-enable-robot-registry') &&
      regInputDisabled &&
      regBtnDisabled,
    `status=${srvRobots.status} msg=${srvRobots.json?.message} notice=${regNoticeText.replace(/\n/g, ' | ').slice(0, 180)}`,
  );
  await shot('01-robots-disabled');

  // ---- Runtime window drawer: open, negative reconcile, validation, save + read-back, reconcile ---
  const serverDeviceConfig = async () => {
    const s = await api(P.settings);
    const list = s.json?.deviceConfigs ?? [];
    return list.find((x) => x.domain === DOMAIN) ?? null;
  };
  const devRowApi = async () => (await api(P.devices)).json?.devices?.find((d) => d.deviceId === DEV) ?? null;

  await rowFor(DEV.slice(0, 14)).click();
  const rwPanel = page.locator('[data-testid="runtime-window-panel"]');
  await rwPanel.waitFor({ timeout: 12000 });
  await waitUntil(async () => /desired=0/.test(await rwPanel.locator('[data-testid="rw-config-state"]').innerText()), 10000);
  check(
    'W0 点设备行打开抽屉:「运行时段」面板加载完成且初始 desired=0',
    /desired=0/.test(await rwPanel.locator('[data-testid="rw-config-state"]').innerText()),
    await rwPanel.locator('[data-testid="rw-config-state"]').innerText(),
  );

  // W1: reconcile before save -> 409 NOTHING_TO_RECONCILE surfaced verbatim
  const tNothing = await clickAwait(rwPanel.locator('[data-testid="rw-reconcile"]'), /NOTHING_TO_RECONCILE|下发/);
  await rwPanel.locator('[data-testid="rw-reconcile-result"]').waitFor({ timeout: 10000 });
  const nothingText = await rwPanel.locator('[data-testid="rw-reconcile-result"]').innerText();
  check(
    'W1 未保存时真点「下发到设备」→ 服务端 409 NOTHING_TO_RECONCILE,界面如实展示原话',
    /NOTHING_TO_RECONCILE/.test(tNothing) && /NOTHING_TO_RECONCILE/.test(nothingText) && /desired=0/.test(nothingText),
    nothingText.replace(/\n/g, ' | ').slice(0, 180),
  );

  // W2: validation (start == end and > 1439; start > end is a cross-midnight window the server accepts)
  await rwPanel.locator('[data-testid="rw-start"]').fill('900');
  await rwPanel.locator('[data-testid="rw-end"]').fill('900');
  const errOrder = await rwPanel.locator('[data-testid="rw-validation-error"]').innerText();
  const disOrder = await rwPanel.locator('[data-testid="rw-save"]').isDisabled();
  await rwPanel.locator('[data-testid="rw-start"]').fill('480');
  await rwPanel.locator('[data-testid="rw-end"]').fill('1440');
  const errRange = await rwPanel.locator('[data-testid="rw-validation-error"]').innerText();
  const disRange = await rwPanel.locator('[data-testid="rw-save"]').isDisabled();
  check(
    'W2 起止分钟校验(start==end 与超 1439):界面标红提示并禁用「保存运行时段」,服务端零写入',
    /不能相同/.test(errOrder) &&
      disOrder &&
      /0\.\.1439/.test(errRange) &&
      disRange &&
      (await serverDeviceConfig()) === null,
    `order=${errOrder} | range=${errRange}`,
  );

  // W2b: cross-midnight window (start > end) is accepted by the server; UI labels it and saves (audit M2)
  await rwPanel.locator('[data-testid="rw-start"]').fill('1320');
  await rwPanel.locator('[data-testid="rw-end"]').fill('360');
  const crossLabel = await rwPanel.innerText();
  const crossEnabled = !(await rwPanel.locator('[data-testid="rw-save"]').isDisabled());
  check('W2b 跨零点窗(22:00→06:00)不再被前端误禁:界面标「跨零点」且可保存', /跨零点/.test(crossLabel) && crossEnabled, crossLabel.replace(/\n/g, ' | ').slice(0, 160));
  await rwPanel.locator('[data-testid="rw-start"]').fill('540');
  await rwPanel.locator('[data-testid="rw-end"]').fill('1080');

  // W3: save valid runtime window -> server read-back via GET /settings
  await rwPanel.locator('[data-testid="rw-enabled"]').check();
  await rwPanel.locator('[data-testid="rw-start"]').fill('540');
  await rwPanel.locator('[data-testid="rw-end"]').fill('1080');
  const saveToast1 = await clickAwait(rwPanel.locator('[data-testid="rw-save"]'), /运行时段已保存/);
  const cfg1 = await waitUntil(async () => {
    const c = await serverDeviceConfig();
    return c?.configState?.versions?.desired === 1 ? c : '';
  }, 8000);
  await waitUntil(async () => /desired=1/.test(await rwPanel.locator('[data-testid="rw-config-state"]').innerText()), 10000);
  const saveNotifyText = await rwPanel.locator('[data-testid="rw-save-result"]').innerText();
  check(
    'W3 真点「保存运行时段」(enabled=true,540..1080)→ 服务端 GET /settings 读回一致且 desired=1,界面刷新三态与 307 联动',
    /运行时段已保存/.test(saveToast1) &&
      cfg1?.runtimeWindow?.enabled === true &&
      cfg1?.runtimeWindow?.startMinute === 540 &&
      cfg1?.runtimeWindow?.endMinute === 1080 &&
      cfg1?.configState?.versions?.desired === 1 &&
      cfg1?.configState?.versions?.persisted === 0 &&
      /dispatched=true/.test(saveNotifyText),
    `cfg=${JSON.stringify(cfg1)} notify=${saveNotifyText}`,
  );
  await shot('02-runtime-window-saved');

  // W3b: close drawer and reopen -> proves values are read back from server, not stale local state
  await page.locator('.drawer-close').click();
  await waitUntil(async () => (await page.locator('.drawer').count()) === 0, 5000);
  await rowFor(DEV.slice(0, 14)).click();
  await rwPanel.waitFor({ timeout: 10000 });
  await waitUntil(async () => /desired=1/.test(await rwPanel.locator('[data-testid="rw-config-state"]').innerText()), 10000);
  const reopenedEnabled = await rwPanel.locator('[data-testid="rw-enabled"]').isChecked();
  const reopenedStart = await rwPanel.locator('[data-testid="rw-start"]').inputValue();
  const reopenedEnd = await rwPanel.locator('[data-testid="rw-end"]').inputValue();
  check(
    'W3b 关闭抽屉后重开:从服务端 GET /settings 读回并回填 enabled=true / 540 / 1080',
    reopenedEnabled === true && reopenedStart === '540' && reopenedEnd === '1080',
    `enabled=${reopenedEnabled} start=${reopenedStart} end=${reopenedEnd}`,
  );

  // W4: reconcile on offline device -> 200 dispatched 601, read back from /commands/{id} and /queue
  const recToast1 = await clickAwait(rwPanel.locator('[data-testid="rw-reconcile"]'), /已下发到设备\(601\)|重放/);
  const recBox = rwPanel.locator('[data-testid="rw-reconcile-result"]');
  await waitUntil(async () => /"commandType": 601/.test(await recBox.innerText()), 10000);
  const recJson1 = JSON.parse(await recBox.locator('pre.codeblock').innerText());
  const recText1 = await recBox.innerText();
  const cmd1 = (await api(P.commands + '/' + recJson1.commandId)).json?.command ?? null;
  const cmd1Payload = cmd1?.payload ? JSON.parse(cmd1.payload) : null;
  const queueRows1 = ((await api(P.queue)).json?.queue ?? []).filter((q) => q.commandId === recJson1.commandId);
  check(
    'W4 离线设备真点「下发到设备」→ 200 排队 601 指令,界面如实展示 commandId 与「下发≠生效」,服务端指令详情与队列读回一致',
    /已下发到设备/.test(recToast1) &&
      recJson1.dispatched === true &&
      recJson1.replay === false &&
      recJson1.commandType === 601 &&
      recText1.includes('下发≠生效') &&
      cmd1?.type === 601 &&
      cmd1?.state === 'queued' &&
      cmd1?.target === DEV &&
      cmd1Payload?.version === 1 &&
      cmd1Payload?.runtimeWindow?.enabled === true &&
      cmd1Payload?.runtimeWindow?.startMinute === 540 &&
      cmd1Payload?.runtimeWindow?.endMinute === 1080 &&
      queueRows1.length === 1,
    `cmdId=${recJson1.commandId} state=${cmd1?.state} payload=${JSON.stringify(cmd1Payload)}`,
  );
  await shot('03-runtime-window-reconciled');

  // W5: same-version reconcile -> idempotent replay=true with same commandId
  const recToastReplay = await clickAwait(rwPanel.locator('[data-testid="rw-reconcile"]'), /重放\(601\)/);
  await waitUntil(async () => /"replay": true/.test(await recBox.innerText()), 10000);
  const recJsonReplay = JSON.parse(await recBox.locator('pre.codeblock').innerText());
  check(
    'W5 同版本再次真点「下发到设备」→ 服务端幂等重放(replay=true,同 commandId),界面如实展示',
    /重放/.test(recToastReplay) && recJsonReplay.replay === true && recJsonReplay.commandId === recJson1.commandId,
    `replay=${recJsonReplay.replay} cmdId=${recJsonReplay.commandId}`,
  );

  // W6: save v2 -> pause device -> reconcile 409 DEVICE_PAUSED -> resume -> reconcile v2 200 new commandId
  await rwPanel.locator('[data-testid="rw-enabled"]').uncheck();
  await rwPanel.locator('[data-testid="rw-start"]').fill('600');
  await rwPanel.locator('[data-testid="rw-end"]').fill('1200');
  await clickAwait(rwPanel.locator('[data-testid="rw-save"]'), /运行时段已保存/);
  const cfg2 = await waitUntil(async () => {
    const c = await serverDeviceConfig();
    return c?.configState?.versions?.desired === 2 ? c : '';
  }, 8000);
  await clickAwait(page.locator('.drawer button', { hasText: '暂停调度' }), /已暂停/);
  await waitUntil(async () => (await devRowApi())?.status === 'paused', 8000);
  const pauseRecToast = await clickAwait(rwPanel.locator('[data-testid="rw-reconcile"]'), /DEVICE_PAUSED/);
  const pauseRecText = await recBox.innerText();
  check(
    'W6a 设备暂停后真点「下发到设备」→ 服务端 409 DEVICE_PAUSED,界面如实展示原话',
    cfg2?.runtimeWindow?.enabled === false &&
      cfg2?.runtimeWindow?.startMinute === 600 &&
      cfg2?.runtimeWindow?.endMinute === 1200 &&
      /DEVICE_PAUSED/.test(pauseRecToast) &&
      /DEVICE_PAUSED/.test(pauseRecText),
    pauseRecText.replace(/\n/g, ' | ').slice(0, 160),
  );
  await clickAwait(page.locator('.drawer button', { hasText: '恢复调度' }), /已恢复/);
  await waitUntil(async () => (await devRowApi())?.status === 'active', 8000);
  const recToast2 = await clickAwait(rwPanel.locator('[data-testid="rw-reconcile"]'), /已下发到设备\(601\)/);
  await waitUntil(async () => /"desired": 2/.test(await recBox.innerText()), 10000);
  const recJson2 = JSON.parse(await recBox.locator('pre.codeblock').innerText());
  const cmd2 = (await api(P.commands + '/' + recJson2.commandId)).json?.command ?? null;
  const cmd2Payload = cmd2?.payload ? JSON.parse(cmd2.payload) : null;
  check(
    'W6b 恢复调度后真点「下发到设备」→ desired=2 下发新 601 指令(新 commandId,服务端读回 version=2 / 600..1200)',
    /已下发到设备/.test(recToast2) &&
      recJson2.commandId &&
      recJson2.commandId !== recJson1.commandId &&
      cmd2?.type === 601 &&
      cmd2Payload?.version === 2 &&
      cmd2Payload?.runtimeWindow?.enabled === false &&
      cmd2Payload?.runtimeWindow?.startMinute === 600 &&
      cmd2Payload?.runtimeWindow?.endMinute === 1200,
    `cmd2=${recJson2.commandId} payload=${JSON.stringify(cmd2Payload)}`,
  );
  await shot('04-runtime-window-v2-reconciled');

  // ---- hygiene -------------------------------------------------------------------------------------

  // ---- RB: robot registry positive path on a second instance started with -enable-robot-registry --
  const serverBin = findServerBinary();
  check('RB0 找到同源生产服务端二进制以启动 -enable-robot-registry 实例', !!serverBin, String(serverBin));
  if (serverBin) {
    const rbPort = Number(process.env.WT_RB_PORT || 8473);
    const rbBase = `http://127.0.0.1:${rbPort}`;
    const rbDb = path.join(process.env.TMPDIR || '/tmp', `e2e-rb-${Date.now()}.db`);
    const rbArgs = ['-listen', `127.0.0.1:${rbPort}`, '-db', rbDb, '-admin-ui', path.resolve(SRC, '../dist'), '-callback-secret', 'e2e-rb-secret', '-enable-robot-registry'];
    const tokOut = execFileSync(serverBin, [...rbArgs, '-issue-admin-token'], { encoding: 'utf8' });
    const rbToken = (/^ADMIN_TOKEN=(.+)$/m.exec(tokOut) || [])[1]?.trim();
    if (!rbToken) throw new Error('failed to issue admin token for registry instance');
    const rbLog = fs.openSync(path.join(OUT, 'server-rb.log'), 'a');
    rbProc = spawn(serverBin, rbArgs, { stdio: ['ignore', rbLog, rbLog] });
    const readyOk = await waitUntil(async () => {
      try { const r = await fetch(rbBase + '/readyz'); return r.ok && /"readiness":"ready"/.test(await r.text()); } catch { return false; }
    }, 15000, 250);
    check('RB1 启用 -enable-robot-registry 的第二服务端实例就绪', readyOk === true, rbBase);
    const rbApi = apiAt(rbBase, rbToken);
    const rb0 = await rbApi('/api/v1/admin/robots');
    check('RB2 注册表开启态 GET /robots 返回 200 且初始为空', rb0.status === 200 && Array.isArray(rb0.json?.robots) && rb0.json.robots.length === 0, `status=${rb0.status} count=${rb0.json?.count}`);
    // 离线设备(供绑定)
    const RBDEV = 'e2e-rb-' + Date.now().toString(36);
    const codeR = await rbApi('/api/v1/admin/pairing-codes', 'POST', {});
    const rbPair = await fetch(rbBase + '/api/v2/pair', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ pairingCode: codeR.json?.pairingCode, deviceId: RBDEV, deviceName: 'E2E 注册表离线机', ed25519PublicKey: randomBytes(32).toString('hex'), x25519EphemeralPublicKey: randomBytes(32).toString('hex') }) });
    check('RB3 第二实例经公开配对接口建立离线设备', rbPair.status === 201 && rbApi !== null, `status=${rbPair.status}`);
    // 登录第二实例管理台 → 设备页 → 机器人注册表
    await loginAt(rbBase, rbToken);
    await goAt(rbBase, ROUTES.Devices);
    const robotsPanel = page.locator('[data-testid="robots-panel"]');
    await waitUntil(async () => (await robotsPanel.locator('[data-testid="robot-register-input"]').count()) > 0, 15000);
    const RBID = 'e2e-robot-' + Date.now().toString(36);
    await robotsPanel.locator('[data-testid="robot-register-input"]').fill(RBID);
    await clickAwait(robotsPanel.locator('[data-testid="robot-register-btn"]'), /已登记|登记成功/);
    const rbAfterReg = await waitUntil(async () => { const r = await rbApi('/api/v1/admin/robots'); return r.json?.robots?.some((x) => x.robotId === RBID) ? r.json : ''; }, 8000);
    check('RB4 界面登记机器人 → 服务端 GET /robots 含该 robotId 且未绑定设备', !!rbAfterReg && rbAfterReg.robots.find((x) => x.robotId === RBID)?.deviceId === '', `robots=${JSON.stringify((rbAfterReg?.robots || []).map((x) => [x.robotId, x.deviceId]))}`);
    await robotsPanel.locator(`[data-testid="robot-bind-select-${RBID}"]`).selectOption(RBDEV);
    await clickAwait(robotsPanel.locator(`[data-testid="robot-bind-btn-${RBID}"]`), /已绑定|绑定成功/);
    const rbAfterBind = await waitUntil(async () => { const r = await rbApi('/api/v1/admin/robots'); return r.json?.robots?.find((x) => x.robotId === RBID)?.deviceId === RBDEV ? r.json : ''; }, 8000);
    check('RB5 界面绑定到离线设备 → 服务端读回 deviceId 一致', !!rbAfterBind, JSON.stringify((rbAfterBind?.robots || []).find((x) => x.robotId === RBID)));
    // 令牌:签发(只显示一次)→ 收起 → 服务端只见哈希 → 吊销
    await robotsPanel.locator(`[data-testid="robot-tokens-btn-${RBID}"]`).click();
    const tokensPanel = page.locator('[data-testid="robot-tokens-panel"]');
    await waitUntil(async () => (await tokensPanel.locator('[data-testid="robot-token-issue"]').count()) > 0, 10000);
    await clickAwait(tokensPanel.locator('[data-testid="robot-token-issue"]'), /已签发|签发成功/);
    await waitUntil(async () => (await page.locator('[data-testid="issued-robot-token"]').count()) > 0, 10000);
    const shown = (await page.locator('[data-testid="issued-robot-token"]').innerText()).trim();
    const toksAfterIssue = await rbApi(`/api/v1/admin/robots/${RBID}/openapi-tokens`);
    const tokRows = toksAfterIssue.json?.tokens ?? toksAfterIssue.json?.items ?? [];
    check('RB6 界面签发令牌:原文当场显示一次;服务端列表只有 hashPrefix、不含原文', shown.length >= 16 && toksAfterIssue.status === 200 && tokRows.length === 1 && typeof tokRows[0]?.hashPrefix === 'string' && !JSON.stringify(tokRows).includes(shown), `shown=${shown.slice(0, 6)}… status=${toksAfterIssue.status} text=${(toksAfterIssue.text || '').slice(0, 200)}`);
    await page.locator('[data-testid="issued-robot-token-dismiss"]').click();
    const goneAfterDismiss = (await page.locator('[data-testid="issued-robot-token"]').count()) === 0;
    await robotsPanel.locator(`[data-testid="robot-tokens-btn-${RBID}"]`).click();
    await wait(500);
    await robotsPanel.locator(`[data-testid="robot-tokens-btn-${RBID}"]`).click();
    const goneAfterReopen = (await page.locator('[data-testid="issued-robot-token"]').count()) === 0;
    check('RB7 原文「我已保存,收起」与重开面板后都不再显示', goneAfterDismiss && goneAfterReopen, `dismiss=${goneAfterDismiss} reopen=${goneAfterReopen}`);
    await clickAwait(tokensPanel.locator('[data-testid="robot-token-revoke"]'), /已吊销|吊销/);
    const toksAfterRevoke = await waitUntil(async () => { const r = await rbApi(`/api/v1/admin/robots/${RBID}/openapi-tokens`); const rows = r.json?.tokens ?? r.json?.items ?? []; return rows.length === 1 && (rows[0].revoked === true || rows[0].status === 'revoked') ? r.json : ''; }, 8000);
    check('RB8 界面吊销 → 服务端该令牌标记 revoked', !!toksAfterRevoke, JSON.stringify(((toksAfterRevoke?.tokens) || (toksAfterRevoke?.items) || []).map((t) => [t.hashPrefix, t.status, t.revoked])));
    // 解绑(确认弹窗由 page.on('dialog') 自动接受)
    await clickAwait(robotsPanel.locator(`[data-testid="robot-unbind-btn-${RBID}"]`), /已解绑|解绑/);
    const rbAfterUnbind = await waitUntil(async () => { const r = await rbApi('/api/v1/admin/robots'); return r.json?.robots?.find((x) => x.robotId === RBID)?.deviceId === '' ? r.json : ''; }, 8000);
    check('RB9 界面解绑 → 服务端读回 deviceId 为空', !!rbAfterUnbind, JSON.stringify((rbAfterUnbind?.robots || []).find((x) => x.robotId === RBID)));
    await shot('90-robots-enabled');
    // 回到主实例页面,后续卫生检查基于同一 page
    await goAt(BASE, ROUTES.Devices);
  }

  check('Z1 全程无未捕获页面异常(pageerror)', pageErrors.length === 0, pageErrors.slice(0, 3).join(' | '));
  check('Z2 控制台无脚本错误(资源加载失败除外)', consoleErrors.length === 0, consoleErrors.slice(0, 3).join(' | '));
  const intended = (x) =>
    x === `409 GET ${P.robots}` || // default server flags without -enable-robot-registry (R1)
    x === `409 POST ${B}/settings/${DOMAIN}/reconcile`; // W1 (NOTHING_TO_RECONCILE) & W6a (DEVICE_PAUSED)
  const unexpected = badResponses.filter((x) => !intended(x));
  check(
    'Z3 全程无非预期失败接口请求(仅默认关闭的 GET /robots 409 与刻意验证的 reconcile 409)',
    unexpected.length === 0,
    unexpected.slice(0, 6).join(' | '),
  );
} catch (e) {
  check('FATAL 脚本中途异常', false, String(e && e.stack ? e.stack : e).slice(0, 600));
  try { await shot('99-fatal'); } catch {}
} finally {
  if (rbProc) {
    try { rbProc.kill('SIGTERM'); } catch {}
  }
  fs.mkdirSync(OUT, { recursive: true });
  const pass = results.filter((r) => r.ok).length;
  fs.writeFileSync(
    path.join(OUT, 'e2e-admin-actions-devices.json'),
    JSON.stringify(
      {
        base: BASE,
        at: new Date().toISOString(),
        pass,
        total: results.length,
        results,
        pageErrors,
        consoleErrors,
        badResponses,
        server: (await api(P.serverVersion)).json,
      },
      null,
      1,
    ),
  );
  log(`\n${pass}/${results.length} passed → ${path.join(OUT, 'e2e-admin-actions-devices.json')}`);
  await browser.close();
}
