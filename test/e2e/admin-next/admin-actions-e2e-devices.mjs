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

const DEV = 'e2e-rw-' + Date.now().toString(36);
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
