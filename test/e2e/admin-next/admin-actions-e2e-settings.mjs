// admin-actions-e2e-settings.mjs — real-click E2E for the Settings contract-gap sections:
//   W. L1 接收人白名单(选设备 target / 新增 / 读回 / 移除 / 读回)
//   E. 事件回调开关(pushEventCallback / pushImage 真切换 / 读回 / 还原)
//   B. 熔断器参数表单(越界禁用 / 五字段保存 / 读回 / 还原)
//   R. 配置三态收敛(guard / encryption / event_callbacks 三域各收敛一次 + 幂等重放)
//   Q. 查询留存策略(默认服务端 503 只读态 + 启用 -enable-query-retention 实例:模式切换读回 / 409 版本冲突提示 / 刷新后保存)
import { chromium } from 'playwright';
import { execFileSync, spawn } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

const BASE = process.env.WT_BASE || 'http://127.0.0.1:8471';
const AT = process.env.WT_AT;
const APT = process.env.WT_APT;
const SRC = process.env.WT_SRC || path.resolve('../../../admin-next/src');
const OUT = process.env.WT_OUT || path.resolve('../../../local-private/evidence/admin-settings');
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
  pairingCodes: B + '/pairing-codes',
  settings: B + '/settings',
  whitelist: B + '/whitelist',
  eventCallbacks: B + '/settings/event-callbacks',
  breaker: B + '/settings/breaker',
  queryRetention: B + '/settings/query-retention',
  auditLogs: B + '/logs/audit',
};

const apiAt = (base, token) => async (p, method = 'GET', body = null) => {
  const r = await fetch(base + p, {
    method,
    headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
    body: body === null ? undefined : JSON.stringify(body),
  });
  const text = await r.text();
  let json = null;
  try {
    json = JSON.parse(text);
  } catch {}
  return { status: r.status, json, text };
};
const api = apiAt(BASE, AT);
const pair = async (body) => {
  const r = await fetch(BASE + '/api/v2/pair', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
  const text = await r.text();
  let json = null;
  try {
    json = JSON.parse(text);
  } catch {}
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
const reconcileHttp = [];
page.on('pageerror', (e) => pageErrors.push(String(e.message || e).slice(0, 200)));
page.on('console', (m) => {
  if (m.type() === 'error' && !/^Failed to load resource:/.test(m.text())) consoleErrors.push(m.text().slice(0, 200));
});
page.on('response', async (r) => {
  const u = r.url();
  if (u.includes(B + '/')) {
    const rel = u.replace(/^https?:\/\/[^/]+/, '');
    if (r.status() >= 400) badResponses.push(`${r.status()} ${r.request().method()} ${rel}`);
    if (/\/settings\/[^/]+\/reconcile$/.test(rel) && r.request().method() === 'POST') {
      let body = null;
      try {
        body = await r.json();
      } catch {}
      reconcileHttp.push({ status: r.status(), rel, body });
    }
  }
});
page.on('dialog', (d) => void d.accept());

const shot = (n) => page.screenshot({ path: path.join(OUT, `settings-${n}.png`), fullPage: false });
const loginAt = async (base, adminToken, approverToken) => {
  await page.goto(base + '/admin/', { waitUntil: 'networkidle' });
  await page.waitForSelector('#tk-admin', { timeout: 15000 });
  await page.fill('#tk-admin', adminToken);
  if (approverToken) await page.fill('#tk-approver', approverToken);
  await page.click('button.btn-primary');
  await page.waitForSelector('h2:has-text("调度总览")', { timeout: 15000 });
};
const goAt = async (base, route) => {
  await page.goto(base + '/admin/#' + route, { waitUntil: 'networkidle' });
  await wait(600);
};
const markToasts = () =>
  page.evaluate(() => {
    document.querySelectorAll('.toast').forEach((e) => e.setAttribute('data-e2e-seen', '1'));
  });
const lastToast = async (re, ms = 12000) =>
  waitUntil(async () => {
    const ts = await page.locator('.toast:not([data-e2e-seen])').allInnerTexts();
    return ts.find((t) => re.test(t)) || '';
  }, ms, 250);
const clickAwait = async (loc, re, ms = 12000) => {
  await markToasts();
  await loc.click();
  return lastToast(re, ms);
};

let qrProc = null;

try {
  // ---- Z0: login + pair an offline device for whitelist scope -------------------------------------
  await loginAt(BASE, AT, APT);
  check('Z0 管理令牌登录成功', true);

  const codeRes = await api(P.pairingCodes, 'POST', {});
  const code = codeRes.json?.pairingCode;
  const DEV = 'e2e-set-' + Date.now().toString(36);
  const hex = (n) => randomBytes(n).toString('hex');
  const pr = await pair({
    pairingCode: code,
    deviceId: DEV,
    deviceName: '设置页 E2E 离线机',
    ed25519PublicKey: hex(32),
    x25519EphemeralPublicKey: hex(32),
  });
  check('W0 经公开配对接口建立离线设备(为白名单提供 target 作用域)', pr.status === 201 && pr.json?.deviceId === DEV, `status=${pr.status} dev=${DEV}`);

  await goAt(BASE, ROUTES.Settings);
  await page.waitForSelector('[data-testid="whitelist-panel"]', { timeout: 15000 });

  // ==================================================================================================
  // W. L1 接收人白名单(选设备 / 新增 / 读回 / 移除 / 读回)
  // ==================================================================================================
  const wlPanel = page.locator('[data-testid="whitelist-panel"]');
  const wlTargetReady = await waitUntil(async () => (await wlPanel.locator('[data-testid="whitelist-target"]').inputValue()) === DEV, 12000);
  check('W1 白名单设备下拉加载并自动选中刚配对设备', wlTargetReady === true, await wlPanel.locator('[data-testid="whitelist-target"]').inputValue());

  const REC = 'E2E核心接收群';
  await wlPanel.locator('[data-testid="whitelist-recipient-input"]').fill(REC);
  const wlAddToast = await clickAwait(wlPanel.locator('[data-testid="whitelist-add"]'), /已加入白名单|白名单操作失败|HTTP/);
  const wlSrvAfterAdd = await waitUntil(async () => {
    const r = await api(`${P.whitelist}?target=${encodeURIComponent(DEV)}`);
    return (r.json?.recipients ?? []).includes(REC) ? r.json : '';
  }, 8000);
  const wlUiAfterAdd = await waitUntil(async () => (await wlPanel.locator('[data-testid="whitelist-table"]').innerText()).includes(REC), 10000);
  const wlAddAudit = ((await api(P.auditLogs + '?kind=admin_whitelist_add')).json?.entries ?? [])[0];
  check(
    'W2 白名单新增:真填接收人并点击「新增」→ 服务端 GET ?target= 读回含该接收人、界面表格列出、审计落库',
    /已加入白名单/.test(wlAddToast) && !!wlSrvAfterAdd && wlUiAfterAdd === true && wlAddAudit?.subject === DEV && String(wlAddAudit?.detail ?? '').includes(REC),
    `toast=${wlAddToast} srv=${JSON.stringify(wlSrvAfterAdd)} audit=${JSON.stringify(wlAddAudit ?? {})}`,
  );
  await shot('01-whitelist-added');

  const wlDelBtn = wlPanel.locator(`[data-testid="whitelist-remove"][data-recipient="${REC}"]`);
  const wlDelToast = await clickAwait(wlDelBtn, /已移除白名单接收人|白名单操作失败|HTTP/);
  const wlSrvAfterDel = await waitUntil(async () => {
    const r = await api(`${P.whitelist}?target=${encodeURIComponent(DEV)}`);
    return !(r.json?.recipients ?? []).includes(REC) ? r.json : '';
  }, 8000);
  const wlUiAfterDel = await waitUntil(async () => !(await wlPanel.locator('[data-testid="whitelist-table"]').innerText()).includes(REC), 10000);
  const wlDelAudit = ((await api(P.auditLogs + '?kind=admin_whitelist_remove')).json?.entries ?? [])[0];
  check(
    'W3 白名单移除:真点「移除」(DELETE ?target=&recipient=)→ 服务端读回已清空、界面移除、审计落库',
    /已移除白名单接收人/.test(wlDelToast) && !!wlSrvAfterDel && wlUiAfterDel === true && wlDelAudit?.subject === DEV && String(wlDelAudit?.detail ?? '').includes(REC),
    `toast=${wlDelToast} srv=${JSON.stringify(wlSrvAfterDel)} audit=${JSON.stringify(wlDelAudit ?? {})}`,
  );

  // ==================================================================================================
  // E. 事件回调开关(pushEventCallback / pushImage 切换 + 服务端读回 + 恢复)
  // ==================================================================================================
  const evPanel = page.locator('[data-testid="event-callbacks-panel"]');
  const ev0 = (await api(P.settings)).json?.eventCallbacks ?? {};
  const swEvent = evPanel.locator('[data-testid="event-cb-push-event"]');
  const swImage = evPanel.locator('[data-testid="event-cb-push-image"]');
  await waitUntil(async () => !(await swEvent.isDisabled()), 10000);
  check(
    'E0 基线:事件回调开关与服务端默认一致(pushEventCallback=true, pushImage=false)',
    ev0.pushEventCallback === true && ev0.pushImage === false && (await swEvent.isChecked()) === true && (await swImage.isChecked()) === false,
    JSON.stringify(ev0),
  );

  const evToast1 = await clickAwait(swEvent, /事件回调总门已更新|失败|HTTP/);
  const ev1 = await waitUntil(async () => {
    const s = (await api(P.settings)).json?.eventCallbacks;
    return s?.pushEventCallback === false ? s : '';
  }, 8000);
  await waitUntil(async () => (await swEvent.isChecked()) === false, 8000);
  check(
    'E1 真切换 pushEventCallback 为关 → 服务端 GET /settings 读回 pushEventCallback=false 且 source=persisted',
    /已更新/.test(evToast1) && ev1?.pushEventCallback === false && ev1?.pushImage === false && ev1?.source === 'persisted',
    `${evToast1} || ${JSON.stringify(ev1)}`,
  );

  const evToast2 = await clickAwait(swImage, /图片回调独立门已更新|失败|HTTP/);
  const ev2 = await waitUntil(async () => {
    const s = (await api(P.settings)).json?.eventCallbacks;
    return s?.pushImage === true ? s : '';
  }, 8000);
  await waitUntil(async () => (await swImage.isChecked()) === true, 8000);
  const evAudit = ((await api(P.auditLogs + '?kind=admin_settings_event_callbacks')).json?.entries ?? [])[0];
  check(
    'E2 真切换 pushImage 为开 → 服务端读回 pushImage=true 且审计 admin_settings_event_callbacks 落库',
    /已更新/.test(evToast2) && ev2?.pushEventCallback === false && ev2?.pushImage === true && !!evAudit,
    `${evToast2} || ${JSON.stringify(ev2)} audit=${JSON.stringify(evAudit ?? {})}`,
  );
  await shot('02-event-callbacks');

  // 恢复默认开关(pushEventCallback=true, pushImage=false)
  await clickAwait(swEvent, /已更新/);
  await waitUntil(async () => (await api(P.settings)).json?.eventCallbacks?.pushEventCallback === true, 8000);
  await clickAwait(swImage, /已更新/);
  const evRestored = await waitUntil(async () => {
    const s = (await api(P.settings)).json?.eventCallbacks;
    return s?.pushEventCallback === true && s?.pushImage === false ? s : '';
  }, 8000);
  check('E3 还原事件回调开关为默认(true/false)读回一致', !!evRestored, JSON.stringify(evRestored));

  // ==================================================================================================
  // B. 熔断器参数表单(校验拦截 + 保存读回 + 恢复)
  // ==================================================================================================
  const brPanel = page.locator('[data-testid="breaker-panel"]');
  const br0 = (await api(P.settings)).json?.breaker ?? {};
  await waitUntil(async () => (await brPanel.locator('[data-testid="breaker-windowSeconds"]').inputValue()) === String(br0.windowSeconds), 10000);
  await brPanel.locator('[data-testid="breaker-windowSeconds"]').fill('5');
  const brErrVisible = await brPanel.locator('[data-testid="breaker-errors"]').isVisible();
  const brSaveDisabled = await brPanel.locator('[data-testid="breaker-save"]').isDisabled();
  check('B0 越界校验:windowSeconds=5(<10)行内提示错误并禁用保存按钮', brErrVisible && brSaveDisabled);

  const nextBr = { windowSeconds: 120, minSamples: 15, threshold: 0.6, cooldownSeconds: 45, closeSamples: 4 };
  await brPanel.locator('[data-testid="breaker-windowSeconds"]').fill(String(nextBr.windowSeconds));
  await brPanel.locator('[data-testid="breaker-minSamples"]').fill(String(nextBr.minSamples));
  await brPanel.locator('[data-testid="breaker-threshold"]').fill(String(nextBr.threshold));
  await brPanel.locator('[data-testid="breaker-cooldownSeconds"]').fill(String(nextBr.cooldownSeconds));
  await brPanel.locator('[data-testid="breaker-closeSamples"]').fill(String(nextBr.closeSamples));
  const brToast = await clickAwait(brPanel.locator('[data-testid="breaker-save"]'), /熔断参数已更新|失败|有误|HTTP/);
  const br1 = await waitUntil(async () => {
    const b = (await api(P.settings)).json?.breaker;
    return b?.windowSeconds === nextBr.windowSeconds && b?.minSamples === nextBr.minSamples ? b : '';
  }, 8000);
  const brAudit = ((await api(P.auditLogs + '?kind=admin_settings_breaker')).json?.entries ?? [])[0];
  check(
    'B1 熔断五参数真点保存 → 服务端 GET /settings 读回五字段完全一致且 source=persisted、审计落库',
    /熔断参数已更新/.test(brToast) &&
      br1?.windowSeconds === nextBr.windowSeconds &&
      br1?.minSamples === nextBr.minSamples &&
      Math.abs(Number(br1?.threshold) - nextBr.threshold) < 1e-6 &&
      br1?.cooldownSeconds === nextBr.cooldownSeconds &&
      br1?.closeSamples === nextBr.closeSamples &&
      br1?.source === 'persisted' &&
      !!brAudit,
    `${brToast} || ${JSON.stringify(br1)}`,
  );
  await shot('03-breaker-saved');

  // 恢复原值
  await brPanel.locator('[data-testid="breaker-windowSeconds"]').fill(String(br0.windowSeconds));
  await brPanel.locator('[data-testid="breaker-minSamples"]').fill(String(br0.minSamples));
  await brPanel.locator('[data-testid="breaker-threshold"]').fill(String(br0.threshold));
  await brPanel.locator('[data-testid="breaker-cooldownSeconds"]').fill(String(br0.cooldownSeconds));
  await brPanel.locator('[data-testid="breaker-closeSamples"]').fill(String(br0.closeSamples));
  await clickAwait(brPanel.locator('[data-testid="breaker-save"]'), /熔断参数已更新/);
  const brRestored = await waitUntil(async () => {
    const b = (await api(P.settings)).json?.breaker;
    return b?.windowSeconds === br0.windowSeconds && b?.closeSamples === br0.closeSamples ? b : '';
  }, 8000);
  check('B2 熔断参数恢复原值并读回核对', !!brRestored, JSON.stringify(brRestored));

  // ==================================================================================================
  // R. 配置三态收敛(guard / encryption / event_callbacks 三域各点一次 + 幂等重放)
  // ==================================================================================================
  const recPanel = page.locator('[data-testid="config-reconcile-panel"]');
  for (const domain of ['guard', 'encryption', 'event_callbacks']) {
    const beforeLen = reconcileHttp.length;
    const rToast = await clickAwait(recPanel.locator(`[data-testid="reconcile-btn-${domain}"]`), new RegExp(`${domain} 收敛`));
    const httpRow = await waitUntil(async () => (reconcileHttp.length > beforeLen ? reconcileHttp[reconcileHttp.length - 1] : ''), 8000);
    const cellText = await waitUntil(async () => {
      const t = await recPanel.locator(`[data-testid="reconcile-result-${domain}"]`).innerText();
      return /applied/.test(t) ? t : '';
    }, 8000);
    check(
      `R-${domain} 真点「执行收敛」→ POST /settings/${domain}/reconcile 返回 200 applied,界面结果列显示 applied`,
      /收敛已应用/.test(rToast) && httpRow?.status === 200 && httpRow?.body?.reconciled === true && httpRow?.body?.runtimeStatus === 'applied' && /applied/.test(cellText),
      `toast=${rToast} http=${JSON.stringify(httpRow?.body ?? {})} ui=${cellText.replace(/\n/g, ' ')}`,
    );
  }
  // 幂等重放验证(同版本再点一次 guard)
  const beforeReplay = reconcileHttp.length;
  await clickAwait(recPanel.locator('[data-testid="reconcile-btn-guard"]'), /guard 收敛已应用/);
  const replayRow = await waitUntil(async () => (reconcileHttp.length > beforeReplay ? reconcileHttp[reconcileHttp.length - 1] : ''), 8000);
  const replayCell = await recPanel.locator('[data-testid="reconcile-result-guard"]').innerText();
  check(
    'R-replay 同版本再次收敛 guard → 服务端返回 replay=true,界面仍如实展示 applied + 幂等重放',
    replayRow?.status === 200 && replayRow?.body?.replay === true && /applied/.test(replayCell) && /幂等重放/.test(replayCell),
    `http=${JSON.stringify(replayRow?.body ?? {})} ui=${replayCell.replace(/\n/g, ' ')}`,
  );
  await shot('04-config-reconcile');

  // ==================================================================================================
  // Q. 查询留存策略:
  //    Q0: 默认服务端未开启 -enable-query-retention → 503 只读未启用提示
  //    Q1..Q3: 拉起同一生产服务端二进制(-enable-query-retention)验证模式切换、409 版本冲突提示、刷新后再保存
  // ==================================================================================================
  const qrDisabledVisible = await waitUntil(async () => page.locator('[data-testid="query-retention-disabled"]').isVisible(), 8000);
  check(
    'Q0 默认服务端未开 -enable-query-retention:设置页如实展示只读未启用提示',
    qrDisabledVisible === true && /-enable-query-retention/.test(await page.locator('[data-testid="query-retention-disabled"]').innerText()),
  );

  const serverBin = findServerBinary();
  check('Q1 找到同源生产服务端二进制以启动 -enable-query-retention 实例', !!serverBin, String(serverBin));
  if (serverBin) {
    const qrPort = Number(process.env.WT_QR_PORT || 8472);
    const qrBase = `http://127.0.0.1:${qrPort}`;
    const qrWork = process.env.TMPDIR || '/tmp';
    const qrDb = path.join(qrWork, `e2e-qr-${Date.now()}.db`);
    const distDir = path.resolve(SRC, '../dist');
    const qrArgs = [
      '-listen', `127.0.0.1:${qrPort}`,
      '-db', qrDb,
      '-admin-ui', distDir,
      '-callback-secret', 'e2e-qr-secret',
      '-enable-query-retention',
    ];
    const tokOut = execFileSync(serverBin, [...qrArgs, '-issue-admin-token'], { encoding: 'utf8' });
    const qrAdminToken = (/^ADMIN_TOKEN=(.+)$/m.exec(tokOut) || [])[1]?.trim();
    if (!qrAdminToken) throw new Error('failed to issue admin token for query-retention instance');

    const qrLog = fs.openSync(path.join(OUT, 'server-qr.log'), 'a');
    qrProc = spawn(serverBin, qrArgs, { stdio: ['ignore', qrLog, qrLog] });
    const readyOk = await waitUntil(async () => {
      try {
        const r = await fetch(qrBase + '/readyz');
        return r.ok && /"readiness":"ready"/.test(await r.text());
      } catch {
        return false;
      }
    }, 15000, 250);
    check('Q1b 启用 -enable-query-retention 的第二服务端实例就绪', readyOk === true, qrBase);

    const qrApi = apiAt(qrBase, qrAdminToken);
    const qr0 = (await qrApi(P.queryRetention)).json ?? {};
    await loginAt(qrBase, qrAdminToken, '');
    await goAt(qrBase, ROUTES.Settings);
    const qrPanel = page.locator('[data-testid="query-retention-panel"]');
    await waitUntil(async () => (await qrPanel.locator('[data-testid="query-retention-version"]').count()) > 0, 12000);
    const v0Text = await qrPanel.locator('[data-testid="query-retention-version"]').innerText();
    const mode0Text = await qrPanel.locator('[data-testid="query-retention-mode-badge"]').innerText();
    const enabled0Text = await qrPanel.locator('[data-testid="query-retention-enabled"]').innerText();
    check(
      'Q2 查询留存块展示服务端真实 mode / version / enabled',
      v0Text === `v${qr0.version}` && mode0Text.includes(`模式 ${qr0.mode}`) && /已启用|已停用/.test(enabled0Text),
      `srv=${JSON.stringify(qr0)} ui=[${mode0Text}, ${v0Text}, ${enabled0Text}]`,
    );

    const mode1 = qr0.mode === 'A' ? 'B' : 'A';
    await qrPanel.locator('[data-testid="query-retention-mode"]').selectOption(mode1);
    const qrToast1 = await clickAwait(qrPanel.locator('[data-testid="query-retention-save"]'), /查询留存模式已更新|配置已被他人修改|失败/);
    const qr1 = await waitUntil(async () => {
      const c = (await qrApi(P.queryRetention)).json;
      return c?.mode === mode1 && c?.version === qr0.version + 1 ? c : '';
    }, 8000);
    const v1Shown = await waitUntil(async () => (await qrPanel.locator('[data-testid="query-retention-version"]').innerText()) === `v${qr0.version + 1}`, 8000);
    check(
      `Q3 真切换留存模式(${qr0.mode}→${mode1})并保存 → 服务端读回 mode=${mode1} 且 version 递增(${qr0.version}→${qr0.version + 1})`,
      /查询留存模式已更新/.test(qrToast1) && !!qr1 && v1Shown === true,
      `toast=${qrToast1} srv=${JSON.stringify(qr1)}`,
    );
    await shot('05-query-retention-saved');

    // 制造真实乐观锁版本冲突:页面仍持 version=qr1.version,由外部 API 先把版本推进 +1
    const otherMode = mode1 === 'A' ? 'B' : 'A';
    const extPut = await qrApi(P.queryRetention, 'PUT', { mode: otherMode, expectedVersion: qr1.version });
    check('Q4a 外部会话并发推进版本(模拟他人修改)', extPut.status === 200 && extPut.json?.version === qr1.version + 1, `${extPut.status} ${extPut.text.slice(0, 120)}`);

    // 页面不刷新,直接选回 mode1 并真点保存 → 必须 409 并提示「配置已被他人修改，请刷新」,不静默覆盖
    await qrPanel.locator('[data-testid="query-retention-mode"]').selectOption(mode1);
    const conflictToast = await clickAwait(qrPanel.locator('[data-testid="query-retention-save"]'), /配置已被他人修改，请刷新|已更新/);
    const conflictBox = await waitUntil(async () => {
      const loc = qrPanel.locator('[data-testid="query-retention-conflict"]');
      return (await loc.isVisible()) ? loc.innerText() : '';
    }, 8000);
    const srvAfterConflict = (await qrApi(P.queryRetention)).json;
    check(
      'Q4b 版本冲突时界面明确提示「配置已被他人修改，请刷新」,且服务端未被静默覆盖',
      /配置已被他人修改，请刷新/.test(conflictToast) &&
        /配置已被他人修改，请刷新/.test(conflictBox) &&
        srvAfterConflict?.mode === otherMode &&
        srvAfterConflict?.version === qr1.version + 1,
      `toast=${conflictToast} box=${conflictBox} srv=${JSON.stringify(srvAfterConflict)}`,
    );
    await shot('06-query-retention-conflict');

    // 真点「立即刷新」→ 拉回最新版本后再切换保存成功
    await qrPanel.locator('[data-testid="query-retention-conflict-refresh"]').click();
    await waitUntil(async () => (await qrPanel.locator('[data-testid="query-retention-version"]').innerText()) === `v${qr1.version + 1}`, 8000);
    await qrPanel.locator('[data-testid="query-retention-mode"]').selectOption(mode1);
    const qrToastAfterRefresh = await clickAwait(qrPanel.locator('[data-testid="query-retention-save"]'), /查询留存模式已更新|配置已被他人修改/);
    const qrFinal = await waitUntil(async () => {
      const c = (await qrApi(P.queryRetention)).json;
      return c?.mode === mode1 && c?.version === qr1.version + 2 ? c : '';
    }, 8000);
    check(
      'Q5 冲突后点击「立即刷新」获取最新 version,再次切换保存成功并读回核对',
      /查询留存模式已更新/.test(qrToastAfterRefresh) && !!qrFinal,
      `toast=${qrToastAfterRefresh} srv=${JSON.stringify(qrFinal)}`,
    );
  }

  // ---- Z1..Z3 hygiene -----------------------------------------------------------------------------
  check('Z1 全程无未捕获页面异常(pageerror)', pageErrors.length === 0, pageErrors.slice(0, 3).join(' | '));
  check('Z2 控制台无脚本错误(资源加载失败除外)', consoleErrors.length === 0, consoleErrors.slice(0, 3).join(' | '));
  const intended = (x) =>
    /^503 GET \/api\/v1\/admin\/settings\/query-retention$/.test(x) ||
    /^409 PUT \/api\/v1\/admin\/settings\/query-retention$/.test(x);
  const unexpected = badResponses.filter((x) => !intended(x));
  check('Z3 全程无非预期 4xx/5xx 接口请求(仅默认实例 query-retention 503 与刻意制造的版本冲突 409)', unexpected.length === 0, unexpected.slice(0, 6).join(' | '));
} catch (e) {
  check('FATAL 脚本中途异常', false, String(e && e.stack ? e.stack : e).slice(0, 600));
  try {
    await shot('99-fatal');
  } catch {}
} finally {
  if (qrProc) {
    try {
      qrProc.kill('SIGTERM');
    } catch {}
  }
  fs.mkdirSync(OUT, { recursive: true });
  const pass = results.filter((r) => r.ok).length;
  const outPath = path.join(OUT, 'e2e-admin-actions-settings.json');
  fs.writeFileSync(
    outPath,
    JSON.stringify({ base: BASE, at: new Date().toISOString(), pass, total: results.length, results, pageErrors, consoleErrors, badResponses }, null, 1),
  );
  log(`\n${pass}/${results.length} passed → ${outPath}`);
  await browser.close();
}
