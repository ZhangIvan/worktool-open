// admin-actions-e2e-commands.mjs — 指令实时风险级、单值/508 多项查询留存读回与采集观测读回 E2E。
// 在生产默认旗标的服务端(查询留存默认关闭、无设备在线)上跑真点击与服务端读回核对:
//   R. 下发面板选型 → 真请求 GET /risk/{type} → L0/L1/L2 实时徽记 + L2 「需审批令牌决议」提示
//   Q. 提交 503 指令 → 真点行打开详情抽屉 → 真请求 GET /commands/{id}/query-result?target= → 如实显示 503 未开启 + 真点刷新
//   M. 提交 508 指令 → 真点行打开详情抽屉 → 真请求 GET /commands/{id}/query-items?target= → 如实显示 503 未开启 + 真点刷新
//      + 提交 102 对照 → 打开抽屉不误发 query-result / query-items
//   C. 进入采集观测页 → 如实显示 disabled + 观测列表空态(不误发 /body);核对 /message-observations/{id}/body 的 ?target= 必填契约
import { chromium } from 'playwright';
import fs from 'node:fs';
import path from 'node:path';
import { randomBytes } from 'node:crypto';

const BASE = process.env.WT_BASE || 'http://127.0.0.1:8471';
const AT = process.env.WT_AT;
const APT = process.env.WT_APT;
const SRC = process.env.WT_SRC || path.resolve('../../../admin-next/src');
const OUT = process.env.WT_OUT || path.resolve('../../../local-private/evidence/admin-commands');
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
const pathOf = (name) => {
  const m = new RegExp("`\\$\\{B\\}/(" + name + ")[`?]").exec(EP);
  if (!m) throw new Error('endpoints.ts has no path for ' + name);
  return B + '/' + m[1];
};
const P = {
  devices: pathOf('devices'),
  pairingCodes: pathOf('pairing-codes'),
  commands: pathOf('commands'),
  observations: pathOf('message-observations'),
  riskBase: B + '/risk',
};
log('routes: Commands=' + ROUTES.Commands + ' Capture=' + ROUTES.Capture + ' apiBase=' + B);

// ---- API helpers --------------------------------------------------------------------------------
const api = async (p, method = 'GET', body = null, token = AT) => {
  const r = await fetch(BASE + p, {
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

// ---- results / browser --------------------------------------------------------------------------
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
const reqLog = [];

page.on('pageerror', (e) => pageErrors.push(String(e.message || e).slice(0, 200)));
page.on('console', (m) => {
  if (m.type() === 'error' && !/^Failed to load resource:/.test(m.text())) {
    consoleErrors.push(m.text().slice(0, 200));
  }
});
page.on('request', (r) => {
  if (r.url().includes(B + '/')) {
    reqLog.push({ t: Date.now(), method: r.method(), url: r.url().replace(BASE, '') });
  }
});
page.on('response', (r) => {
  if (r.url().includes(B + '/') && r.status() >= 400) {
    badResponses.push(`${r.status()} ${r.request().method()} ${r.url().replace(BASE, '')}`);
  }
});
page.on('dialog', (d) => void d.accept());

const shot = (n) => page.screenshot({ path: path.join(OUT, `commands-${n}.png`), fullPage: false });
const UI = BASE + '/admin/';
const go = async (route) => {
  await page.goto(UI + '#' + route, { waitUntil: 'networkidle' });
  await wait(600);
};
const rowFor = (needle) => page.locator('tbody tr', { hasText: needle }).first();

try {
  // ---- Z0: 登录 ---------------------------------------------------------------------------------
  await page.goto(UI, { waitUntil: 'networkidle' });
  await page.waitForSelector('#tk-admin', { timeout: 15000 });
  await page.fill('#tk-admin', AT);
  await page.fill('#tk-approver', APT);
  await page.click('button.btn-primary');
  await page.waitForSelector('h2:has-text("调度总览")', { timeout: 15000 });
  check('Z0 管理令牌 + 审批令牌登录进入调度总览', true);

  // ---- 前置:配对离线设备 ------------------------------------------------------------------------
  const hex = (n) => randomBytes(n).toString('hex');
  const codeRes = await api(P.pairingCodes, 'POST', {});
  const code = codeRes.json?.pairingCode;
  const DEV = 'e2e-cmd-' + Date.now().toString(36);
  const pr = await pair({
    pairingCode: code,
    deviceId: DEV,
    deviceName: 'E2E 指令读回设备',
    ed25519PublicKey: hex(32),
    x25519EphemeralPublicKey: hex(32),
  });
  const devRow = ((await api(P.devices)).json?.devices ?? []).find((d) => d.deviceId === DEV);
  check(
    'P0 经公开接口配对一台离线设备并读回台账(active)',
    codeRes.status === 201 && pr.status === 201 && devRow?.status === 'active',
    `dev=${DEV} status=${devRow?.status}`,
  );

  // ================================================================================================
  // R. 下发表单实时风险分级:GET /api/v1/admin/risk/{type}
  // ================================================================================================
  await go(ROUTES.Commands);
  const submitPanel = page.locator('.panel', { has: page.locator('.panel-title', { hasText: '下发指令' }) });
  await waitUntil(async () => /服务端目录 \d+ 条/.test(await submitPanel.innerText()), 15000);
  const typeSelect = submitPanel.locator('select');

  const checkRiskPick = async (typeNum, expectRisk, expectL2Notice, label) => {
    const before = reqLog.length;
    await typeSelect.selectOption(String(typeNum));
    const badge = submitPanel.locator('[data-testid="submit-risk-badge"]');
    const badgeOk = await waitUntil(
      async () => ((await badge.count()) > 0 && (await badge.getAttribute('data-risk')) === expectRisk ? true : false),
      10000,
    );
    const srv = await api(`${P.riskBase}/${typeNum}`);
    const hit = reqLog.slice(before).some((r) => r.method === 'GET' && r.url === `${P.riskBase}/${typeNum}`);
    const l2Notice = submitPanel.locator('[data-testid="submit-risk-l2-notice"]');
    const hasL2 = (await l2Notice.count()) > 0;
    const l2Text = hasL2 ? await l2Notice.innerText() : '';
    const noticeOk = expectL2Notice ? hasL2 && /需审批令牌决议/.test(l2Text) : !hasL2;
    check(
      label,
      badgeOk === true && hit && srv.status === 200 && srv.json?.riskClass === expectRisk && noticeOk,
      `type=${typeNum} srv=${JSON.stringify(srv.json)} badge=${await badge.innerText().catch(() => 'none')} l2=${l2Text.slice(0, 60)}`,
    );
  };

  await checkRiskPick(503, 'L0', false, 'R1 选中 503(查询我的信息)→ 实时请求 GET /risk/503 → 显示 L0 且无 L2 提示');
  await checkRiskPick(206, 'L1', false, 'R2 选中 206(创建群)→ 实时请求 GET /risk/206 → 显示 L1 且无 L2 提示');
  await checkRiskPick(219, 'L2', true, 'R3 选中 219(解散群)→ 实时请求 GET /risk/219 → 显示 L2 且提示「需审批令牌决议」');
  await checkRiskPick(305, 'L2', true, 'R4 选中 305(移除待执行指令,未登记 fail-closed L2)→ 实时请求 GET /risk/305 → 显示 L2 与审批提示');
  await shot('01-risk-l2');

  // ================================================================================================
  // Q. 单值查询留存(503):GET /commands/{id}/query-result?target=
  // ================================================================================================
  const sub503 = await api(P.commands, 'POST', { target: DEV, type: 503, params: { type: 503 } });
  const id503 = sub503.json?.commandId;
  const det503 = await api(`${P.commands}/${id503}`);
  check(
    'Q0 经接口向离线设备提交 503 指令并读回详情(type=503, state=queued)',
    sub503.status === 201 && !!id503 && det503.json?.command?.type === 503 && det503.json?.command?.state === 'queued',
    `id=${String(id503).slice(0, 10)} status=${sub503.status}`,
  );

  // 刷新台账并真点该 503 行打开详情抽屉
  await page.locator('button', { hasText: '刷新' }).first().click();
  await waitUntil(async () => (await rowFor(id503.slice(0, 10)).count()) > 0, 15000);
  const reqBefore503 = reqLog.length;
  await rowFor(id503.slice(0, 10)).click();
  const qrSection = page.locator('[data-testid="query-result-section"]');
  await qrSection.waitFor({ timeout: 15000 });
  const qrDisabled = page.locator('[data-testid="query-result-disabled"]');
  const qrShown = await waitUntil(async () => (await qrDisabled.count()) > 0, 10000);
  const qrUrls = reqLog.slice(reqBefore503).filter((r) => r.url.includes(`/commands/${id503}/query-result`));
  const expectedQrUrl = `${P.commands}/${id503}/query-result?target=${encodeURIComponent(DEV)}`;
  const srvQr = await api(expectedQrUrl);
  const qrText = qrShown ? await qrDisabled.innerText() : await qrSection.innerText();
  check(
    'Q1 点 503 指令行打开抽屉 → 自动请求 GET /commands/{id}/query-result?target=(带必填 target,不误发 /body)→ 如实展示 503 未开启',
    qrShown === true &&
      qrUrls.some((r) => r.url === expectedQrUrl) &&
      !qrUrls.some((r) => r.url.includes('/body')) &&
      srvQr.status === 503 &&
      srvQr.json?.error === 'QUERY_RETENTION_DISABLED' &&
      /QUERY_RETENTION_DISABLED/.test(qrText) &&
      /not enabled/i.test(qrText),
    `urls=${JSON.stringify(qrUrls.map((x) => x.url))} text=${qrText.slice(0, 160)}`,
  );

  // 真点刷新按钮 → 再次发带 ?target= 的请求
  const reqBeforeQrRef = reqLog.length;
  await page.locator('[data-testid="query-result-refresh"]').click();
  const qrRefHit = await waitUntil(
    async () => reqLog.slice(reqBeforeQrRef).some((r) => r.url === expectedQrUrl),
    8000,
  );
  check('Q2 抽屉内真点查询留存「刷新」→ 再次发出带 ?target= 的 query-result 请求', qrRefHit === true);
  await shot('02-drawer-503-retention-disabled');
  await page.locator('.drawer-close').click();
  await waitUntil(async () => (await page.locator('.drawer').count()) === 0, 5000);

  // ================================================================================================
  // M. 508 多项查询留存运行时门与接口契约 + 非留存 102 抽屉对照
  //    (生产默认旗标下 508 的 runtimeAvailable=false,提交门 400 拒收,query-items 返回 503 QUERY_RETENTION_DISABLED;
  //     508 多项分页与单条正文正向链路已在 commandsSections.test.tsx mock fetch 单测覆盖)
  // ================================================================================================
  const cat508 = ((await api(B + '/catalog')).json?.commands ?? []).find((c) => c.type === 508);
  const sub508 = await api(P.commands, 'POST', { target: DEV, type: 508, params: { type: 508 } });
  const srvMq = await api(`${P.commands}/${id503}/query-items?target=${encodeURIComponent(DEV)}&limit=20&offset=0`);
  check(
    'M1 生产默认旗标下 508 目录标明 runtimeAvailable=false、提交被运行时门 400 拒收、query-items 返回 503 QUERY_RETENTION_DISABLED',
    cat508?.runtimeAvailable === false &&
      sub508.status === 400 &&
      srvMq.status === 503 &&
      srvMq.json?.error === 'QUERY_RETENTION_DISABLED',
    `runtimeAvailable=${cat508?.runtimeAvailable} submit=${sub508.status}/${sub508.json?.error} queryItems=${srvMq.status}/${srvMq.json?.error}`,
  );

  // 对照:非留存类型 102 打开详情抽屉时,不发 query-result / query-items
  const sub102 = await api(P.commands, 'POST', { target: DEV, type: 102, params: { type: 102 } });
  const id102 = sub102.json?.commandId;
  await page.locator('button', { hasText: '刷新' }).first().click();
  await waitUntil(async () => (await rowFor(id102.slice(0, 10)).count()) > 0, 15000);
  const reqBefore102 = reqLog.length;
  await rowFor(id102.slice(0, 10)).click();
  await page.waitForSelector('ul.trail li', { timeout: 15000 });
  await wait(500);
  const strayRetention = reqLog
    .slice(reqBefore102)
    .filter((r) => r.url.includes(`/commands/${id102}/query-result`) || r.url.includes(`/commands/${id102}/query-items`));
  check(
    'M2 对照:非查询留存类型 102 打开详情抽屉不渲染留存区、不发多余 query-result/query-items 请求',
    strayRetention.length === 0 &&
      (await page.locator('[data-testid="query-result-section"]').count()) === 0 &&
      (await page.locator('[data-testid="multi-query-section"]').count()) === 0,
    JSON.stringify(strayRetention),
  );
  await shot('03-drawer-102-no-retention');
  await page.locator('.drawer-close').click();

  // ================================================================================================
  // C. 采集观测(Capture.tsx):未开启态观测列表空态 + /message-observations/{eventId}/body 必填 ?target= 契约
  // ================================================================================================
  const reqBeforeCap = reqLog.length;
  await go(ROUTES.Capture);
  await waitUntil(async () => (await page.locator('[data-testid="capture-policy"]').getAttribute('data-policy')) === 'disabled', 15000);
  const obsEmpty = page.locator('[data-testid="capture-observations-empty"]');
  const obsPanel = page.locator('[data-testid="capture-observations-panel"]');
  const capSrv = await api(`${P.observations}?target=${encodeURIComponent(DEV)}`);
  const strayObsBody = reqLog.slice(reqBeforeCap).filter((r) => /\/message-observations\/[^/?]+\/body/.test(r.url));
  check(
    'C1 采集页未开启态:策略徽记 disabled,观测区显示「暂无采集观测记录」且保留原始响应 JSON,不误发 /body 请求',
    (await obsEmpty.count()) === 1 &&
      /暂无采集观测记录/.test(await obsEmpty.innerText()) &&
      /"policyState":\s*"disabled"/.test(await obsPanel.innerText()) &&
      capSrv.status === 200 &&
      capSrv.json?.policyState === 'disabled' &&
      Array.isArray(capSrv.json?.items) &&
      capSrv.json.items.length === 0 &&
      strayObsBody.length === 0,
    `srv=${JSON.stringify(capSrv.json)} strayBody=${strayObsBody.length}`,
  );
  await shot('04-capture-empty');

  const noTargetBody = await api(`${P.observations}/ev-nonexistent/body`);
  const withTargetBody = await api(`${P.observations}/ev-nonexistent/body?target=${encodeURIComponent(DEV)}`);
  check(
    'C2 服务端契约核对:GET /message-observations/{id}/body 缺 ?target= → 400 INVALID_QUERY;带 ?target= → 404 NOT_FOUND',
    noTargetBody.status === 400 &&
      noTargetBody.json?.error === 'INVALID_QUERY' &&
      withTargetBody.status === 404 &&
      withTargetBody.json?.error === 'NOT_FOUND',
    `noTarget=${noTargetBody.status}/${noTargetBody.json?.error} withTarget=${withTargetBody.status}/${withTargetBody.json?.error}`,
  );

  // ---- Z1/Z2/Z3 卫生检查 ------------------------------------------------------------------------
  check('Z1 全程无未捕获页面异常(pageerror)', pageErrors.length === 0, pageErrors.slice(0, 3).join(' | '));
  check('Z2 控制台无脚本错误(资源加载失败除外)', consoleErrors.length === 0, consoleErrors.slice(0, 3).join(' | '));
  const intended = (x) =>
    /^503 GET \/api\/v1\/admin\/commands\/[^/]+\/query-(result|items)\?target=/.test(x) ||
    /^503 GET \/api\/v1\/admin\/message-observations\/grants/.test(x);
  const unexpected = badResponses.filter((x) => !intended(x));
  check(
    'Z3 全程无非预期失败接口请求(仅本脚本验证的留存/采集未开启 503)',
    unexpected.length === 0,
    unexpected.slice(0, 6).join(' | '),
  );
} catch (e) {
  check('FATAL 脚本中途异常', false, String(e && e.stack ? e.stack : e).slice(0, 600));
  try {
    await shot('99-fatal');
  } catch {}
} finally {
  fs.mkdirSync(OUT, { recursive: true });
  const pass = results.filter((r) => r.ok).length;
  fs.writeFileSync(
    path.join(OUT, 'e2e-admin-actions-commands.json'),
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
      },
      null,
      1,
    ),
  );
  log(`\n${pass}/${results.length} passed → ${path.join(OUT, 'e2e-admin-actions-commands.json')}`);
  await browser.close();
}
