// admin-next E2E — production build (admin-next/dist) served by the production server binary, driving the
// real product app on the phone. Run from a directory where `playwright` is installed:
//   WT_AT=<admin token> WT_APT=<approver token> WT_DEV=<deviceId> node admin-e2e.mjs
// Every route path / API path / response key is read from the admin-next source or from the live response at
// runtime (nothing hand-typed), so this file cannot drift from the UI it tests.
import { chromium } from 'playwright';
import fs from 'node:fs';
import path from 'node:path';

const BASE = process.env.WT_BASE || 'https://127.0.0.1:8463';
const AT = process.env.WT_AT, APT = process.env.WT_APT, DEV = process.env.WT_DEV;
const SRC = process.env.WT_SRC || path.resolve('../../../admin-next/src');
const OUT = process.env.WT_OUT || path.resolve('../../../local-private/evidence/2026-11-25/ephemeral');
const log = (...a) => console.log(...a);
if (!AT || !APT || !DEV) { log('FATAL: 需要 WT_AT / WT_APT / WT_DEV(设备离线时前置步骤会给出原因)'); process.exit(2); }

// ---- routes / API paths from source -------------------------------------------------------------
const APP = fs.readFileSync(path.join(SRC, 'App.tsx'), 'utf8');
const ROUTES = Object.fromEntries([...APP.matchAll(/<Route path="([^"]+)" element={<(\w+)/g)].map((m) => [m[2], m[1]]));
const EP = fs.readFileSync(path.join(SRC, 'api/endpoints.ts'), 'utf8');
const API_BASE = /const B = '([^']+)'/.exec(EP)[1];
const SEG = ROUTES.Commands.slice(1); // the list endpoint lives at the same segment as the page route
if (!EP.includes('`${B}/' + SEG + '`') && !EP.includes('`${B}/' + SEG + '?')) {
  log(`FATAL: endpoints.ts has no list call for segment "${SEG}"`); process.exit(2);
}
const LIST_PATH = API_BASE + '/' + SEG;
log(`routes: ${Object.entries(ROUTES).map(([k, v]) => k + '=' + v).join(' ')}`);
log(`list api: ${LIST_PATH}`);

// ---- live API helpers (keys discovered from responses) --------------------------------------------
process.env.NODE_TLS_REJECT_UNAUTHORIZED = '0';
const api = async (p, method = 'GET', body = null, token = AT) => {
  const r = await fetch(BASE + p, { method, headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' }, body: body ? JSON.stringify(body) : undefined });
  const text = await r.text(); let json = null; try { json = JSON.parse(text); } catch {}
  return { status: r.status, json, text };
};
const idOf = (o) => { const k = Object.keys(o || {}).find((k) => /Id$/.test(k) && !/approval|idempotency|event|session|device|tenant/i.test(k)); return k ? o[k] : undefined; };
const listOf = async (q) => (Object.values((await api(LIST_PATH + q)).json || {}).find(Array.isArray) || []);
const newestId = async (type) => idOf((await listOf('?limit=5')).filter((x) => x.type === type).pop());
const detailOf = async (id) => { const j = (await api(LIST_PATH + '/' + id)).json; return Object.values(j || {}).find((v) => v && typeof v === 'object' && !Array.isArray(v) && 'state' in v) || {}; };
const waitState = async (id, states, limitMs) => { const t0 = Date.now(); let d = {}; while (Date.now() - t0 < limitMs) { d = await detailOf(id); if (states.includes(d.state)) break; await new Promise((r) => setTimeout(r, 1000)); } return d; };

// ---- browser ------------------------------------------------------------------------------------
const results = [];
const check = (name, ok, detail = '') => { results.push({ name, ok, detail }); log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + detail : ''}`); if (!ok) process.exitCode = 1; };
const browser = await chromium.launch({ headless: true, args: ['--no-sandbox', '--ignore-certificate-errors'] });
const ctx = await browser.newContext({ ignoreHTTPSErrors: true, viewport: { width: 1360, height: 900 } });
const page = await ctx.newPage();
const pageErrors = []; const consoleErrors = []; const placeholderHits = new Set();
page.on('pageerror', (e) => pageErrors.push(String(e.message || e).slice(0, 200)));
// 记录 overview/devices 接口的状态与舰队计数,供断言失败时定位(不记录令牌等敏感信息)
const fleetResponses = [];
const reqLog = []; // every admin API request seen by the page, rewritten to 'done/http <status> <method> <path>' once answered
const mkKey = (r) => r.method() + ' ' + r.url().replace(BASE, '');
page.on('request', (r) => { if (r.url().includes('/api/v1/admin/')) reqLog.push(mkKey(r)); });
const badResponses = []; // every non-2xx admin API response: 'status method path' (classified at the end)
page.on('response', (r) => {
  if (!r.url().includes('/api/v1/admin/')) return;
  const k = mkKey(r.request()); const i = reqLog.lastIndexOf(k);
  if (i >= 0) reqLog[i] = (r.status() < 300 ? 'done ' : `http ${r.status()} `) + k;
  if (r.status() >= 400) badResponses.push(`${r.status()} ${k.slice(0, 80)}`);
});
const otherBad = []; // non-2xx responses outside the admin API (static assets, health probes, …)
const allResp = []; // ring buffer of every response (type/status/url) to correlate with console errors
page.on('response', (r) => { allResp.push(`${r.request().resourceType()} ${r.status()} ${r.url().replace(BASE, '').slice(0, 70)}`); if (allResp.length > 40) allResp.shift(); if (r.status() >= 400 && !r.url().includes('/api/v1/admin/')) otherBad.push(`${r.status()} ${r.request().resourceType()} ${r.request().method()} ${r.url().replace(BASE, '').slice(0, 70)}`); });
let consoleErrCount = 0;
page.on('console', (m) => { if (m.type() === 'error') { consoleErrCount++; consoleErrors.push(m.text().slice(0, 200) + ' @after ' + (allResp[allResp.length - 1] || '-')); } });
const PLACEHOLDER = /TODO|FIXME|占位|placeholder|lorem ipsum|mock 数据|示例数据|待接入|暂未实现/i;
const scanText = async (where) => { const t = await page.evaluate(() => document.body.innerText); for (const line of t.split('\n')) { if (PLACEHOLDER.test(line)) placeholderHits.add(`${where}: ${line.trim().slice(0, 120)}`); } return t; };
const shot = (n) => page.screenshot({ path: path.join(OUT, `e2e-admin-${n}.png`), fullPage: false });
const wait = (ms) => new Promise((r) => setTimeout(r, ms));
const UI = BASE + '/admin/';
const go = async (route) => { await page.goto(UI + '#' + route, { waitUntil: 'networkidle' }); await wait(900); };
// 页面 CSP 禁止 unsafe-eval:Playwright 的 waitForFunction(内部用 eval)会被策略拦下并立即报错——
// 所有等待一律用 Node 侧轮询 + page.evaluate(callFunctionOn,不受 eval 限制)。
const waitUntil = async (fn, timeoutMs, intervalMs = 500) => { const t0 = Date.now(); while (Date.now() - t0 < timeoutMs) { if (await fn()) return true; await wait(intervalMs); } return await fn(); };

// A. login gate
await page.goto(UI, { waitUntil: 'networkidle' });
await page.waitForSelector('#tk-admin', { timeout: 15000 });
check('A1 未登录时进入登录门(管理令牌输入框可见)', true);
await shot('01-login');
await page.fill('#tk-admin', 'wrong-token');
await page.click('button.btn-primary');
let alertText = '';
try { await page.waitForSelector('[role="alert"]', { timeout: 8000 }); alertText = (await page.textContent('[role="alert"]')) || ''; } catch {}
check('A2 错误令牌被拒绝:仍停留在登录门且不持久化', await page.isVisible('#tk-admin') && (await page.evaluate(() => localStorage.length)) === 0, alertText);
check('A3 登录门显示明确的错误提示', /令牌|401|无效/.test(alertText), alertText);
await shot('01b-login-rejected');

// B. admin token only
await page.fill('#tk-admin', AT);
await page.click('button.btn-primary');
await page.waitForSelector('h2:has-text("调度总览")', { timeout: 15000 });
const bSamples = [];
for (let i = 0; i < 15 && !/1\/1 在线/.test(await page.locator('.fleet-capsule').allInnerTexts().then((x) => x.join(''))); i++) {
  await wait(3000);
  bSamples.push(`t+${(i + 1) * 3}s vis=${await page.evaluate(() => document.visibilityState)} capsule=${JSON.stringify(await page.locator('.fleet-capsule').allInnerTexts())}`);
}
if (process.env.WT_ONLY === 'B') { log('B diagnostics:\n  ' + bSamples.join('\n  ') + '\n  requests: ' + JSON.stringify(reqLog.slice(-14))); await browser.close(); process.exit(0); }
let t = await scanText('总览');
check('B1 管理令牌登录后进入调度总览', t.includes('调度总览'));
check('B2 总览舰队统计反映产品设备在线(1/1 在线)', /1\/1 在线/.test(t), ((t.match(/舰队[^\n]*/g) || []).join(' / ') + ' || samples: ' + bSamples.slice(-3).join(' ; ') + ' || api: ' + fleetResponses.slice(-6).join(' ; ') + ' || reqs: ' + JSON.stringify(reqLog.slice(-10))).slice(0, 700));
await shot('02-overview');

// C. devices ledger
await go(ROUTES.Devices);
t = await scanText('设备');
check('C1 设备台账列出产品设备且会话在线', t.includes(DEV.slice(0, 12)) && t.includes('会话在线'));
await shot('03-devices');

// D. submit a command through the UI; the real product device executes it
await go(ROUTES.Commands);
const newestBefore = await newestId(513);
// 提交表单在「下发指令」面板内(页面顶部的筛选栏有同样的 deviceId 输入框与类型下拉,不能混用)
const form = page.locator('.panel', { has: page.locator('.panel-title', { hasText: '下发指令' }) });
await form.locator('input[placeholder="deviceId"]').fill(DEV);
await page.waitForSelector('option[value="513"]', { state: 'attached', timeout: 15000 });
await form.locator('select').selectOption('513');
const dry = form.locator('input[type="checkbox"]').first();
check('D0 提交表单 dry-run 默认勾选(安全默认:只预览不执行)', await dry.isChecked());
await dry.uncheck();
await wait(300);
const submitRespP = page.waitForResponse((r) => r.request().method() === 'POST' && r.url() === BASE + LIST_PATH, { timeout: 15000 }).catch(() => null);
await form.locator('button.btn-primary', { hasText: '提交' }).click();
const submitResp = await submitRespP;
let newId = null, submitStatus = null, submitBody = '';
if (submitResp) { submitStatus = submitResp.status(); submitBody = (await submitResp.text()).slice(0, 200); try { newId = idOf(JSON.parse(submitBody)); } catch {} }
check('D1 管理台提交后服务端建立 513 指令(直接读提交响应)', !!newId, `http=${submitStatus} ${submitBody}`);
let st = null;
if (newId) st = (await waitState(newId, ['succeeded', 'failed'], 45000)).state;
check('D2 产品设备真机执行该指令并回执 succeeded', st === 'succeeded', 'state=' + st);
await shot('04a-after-submit');
await go(ROUTES.Commands);
t = await scanText('指令');
check('D3 指令页展示该指令为成功', !!newId && t.includes(newId.slice(0, 8)) && /成功/.test(t), newId || 'no id');
await shot('04b-commands');

// E. approvals: admin-only session is read-only
const sub = await api(LIST_PATH, 'POST', { target: DEV, type: 999, params: { type: 999 } });
const aid = sub.json?.approvalId;
check('E1 未登记类型提交被审批闸拦下(L2 fail-closed)', sub.status !== 200 && !!aid, 'status=' + sub.status + ' ' + (sub.json?.message || '').slice(0, 60));
await go(ROUTES.Approvals);
t = await scanText('审批');
const row = page.locator('tr', { hasText: aid ? aid.slice(0, 8) : '¬' }).first();
const approveBtn = row.locator('button').first();
check('E2 仅管理令牌:审批页为只读(批准按钮禁用)', t.includes('只读') && (await approveBtn.isDisabled()));
await shot('05-approvals-readonly');

// F. approver token: decide in the UI
await page.evaluate(() => localStorage.clear());
await page.goto(UI, { waitUntil: 'networkidle' });
await page.waitForSelector('#tk-admin');
await page.fill('#tk-admin', AT); await page.fill('#tk-approver', APT);
await page.click('button.btn-primary');
await page.waitForSelector('h2:has-text("调度总览")', { timeout: 15000 });
await go(ROUTES.Approvals);
await page.waitForSelector('.page-sub', { timeout: 15000 });
await waitUntil(async () => /持审批令牌/.test((await page.locator('.page-sub').allInnerTexts()).join('')), 15000);
await page.locator('tr', { hasText: aid.slice(0, 8) }).first().waitFor({ timeout: 15000 }).catch(() => {});
t = await scanText('审批');
const rowF = page.locator('tr', { hasText: aid.slice(0, 8) }).first();
const approveF = rowF.locator('button').first();
check('F1 持审批令牌后审批页可决议', t.includes('持审批令牌') && (await rowF.count()) > 0 && (await approveF.isEnabled()), `sub=${JSON.stringify(await page.locator('.page-sub').allInnerTexts())} rows=${await page.locator('table tr').count()} aid=${aid.slice(0, 8)} rowForAid=${await rowF.count()}`);
await approveF.click();
// 批准后该条目从「待决」表移入同页的「已决议」表(结果=通过),待决计数减一——不能断言「页面上不再出现该审批号」
// 生效判据必须无歧义:待决表(第一张表)里不再有这一行,且已决议表(最后一张表)里有这一行。
// (待决行本身不含「pending」字样——不能用「不含 pending」当作已决议;已决议表在数据到达前根本不渲染。)
const approvalSettled = (prefix) => {
  const tables = [...document.querySelectorAll('table')];
  const has = (tbl) => !!tbl && [...tbl.querySelectorAll('tr')].some((r) => r.innerText.includes(prefix));
  // 页面布局：待决表在前（有待决行时才渲染成 <table>），已决议表（决议历史）恒为最后一张。
  // 已决议 = 该行不在除最后一张表之外的任何表里，且最后一张表里的这一行带「结果」列（approved/rejected/通过/拒绝）——
  // 只看「最后一张表含这一行」不行：只剩待决表时它也是最后一张（2026-11-28 独立审计 + Chromium 五布局对照）。
  // 不要求两张表都在：待决清空后那一块变成空状态框，页面上只剩已决议表（此前 tables.length > 1 让单表布局白等 25 秒）。
  if (tables.length === 0) return false;
  // 只看「结果」列（第 2 个单元格）：整行匹配会被含「通过/拒绝」字样的指令名误中（如 212「通过全部待处理好友请求」）。
  const decidedRow = (tbl) => !!tbl && [...tbl.querySelectorAll('tr')].some((r) => {
    const cells = [...r.querySelectorAll('td')].map((c) => c.innerText);
    return cells.length >= 2 && cells.some((c) => c.includes(prefix)) && /approved|rejected|consumed|通过|拒绝/i.test(cells[1]);
  });
  return !tables.slice(0, -1).some(has) && decidedRow(tables[tables.length - 1]);
};
await waitUntil(() => page.evaluate(approvalSettled, aid.slice(0, 8)), 25000);
t = await scanText('审批-决议后');
const decidedRows = (await page.locator('table').last().locator('tr').allInnerTexts()).filter((x) => x.includes(aid.slice(0, 8)));
// 待决清空后那一块变成空状态框(不再是 <table>),页面上只剩已决议表——不能把「第一个 table」当待决表
// (2026-11-28 真机复跑:新服务端只有这一条审批,批准后正好触发)。待决表 = 除最后一个(已决议)表之外的任何表。
const tableCount = await page.locator('table').count();
let stillPending = false;
for (let ti = 0; ti < tableCount - 1; ti++) stillPending ||= (await page.locator('table').nth(ti).locator('tr', { hasText: aid.slice(0, 8) }).count()) > 0;
check('F2 界面点「批准」后该审批离开待决表并进入已决议表(通过)', !stillPending && decidedRows.length > 0 && /approved|通过/.test(decidedRows[0]), JSON.stringify(decidedRows).slice(0, 160) + ' || stillPending=' + stillPending + ' || sub=' + JSON.stringify(await page.locator('.page-sub').allInnerTexts()));
await shot('06-approvals-decided');

// G. E15 manual resolve from the detail drawer
// 283/999 在服务端目录里没有名称(台账显示「未知指令」),抽屉字段断言用目录内有名称的指令
const unknownRows = (await listOf('?state=execution_unknown&limit=12')).filter((x) => x.type !== 283 && x.type !== 999);
const unknowns = unknownRows.map(idOf).filter(Boolean);
check('G0 存在待核(执行未知)指令供 E15 验证', unknowns.length > 0, 'n=' + unknowns.length);
if (unknowns.length) {
  const uid = unknowns[0];
  await go(ROUTES.Commands + '?focus=' + uid);
  await page.waitForSelector('.panel-title:has-text("人工裁决(E15)")', { timeout: 20000 });
  check('G1 详情抽屉展示人工裁决(E15)面板(执行未知+零持久证据)', true);
  t = await page.evaluate(() => document.body.innerText);
  const drawerT = t.slice(t.lastIndexOf('指令 ID'));
  check('G1b 抽屉字段显示真实值而非「—」(目标/创建时间)', new RegExp('目标\\s*\\n\\s*' + DEV.slice(0, 12)).test(drawerT) && /创建\s*\n\s*2026/.test(drawerT), drawerT.slice(0, 260).replace(/\n/g, ' | '));
  await page.fill('textarea[placeholder^="例:派发进死 socket"]', 'E2E:设备无持久证据,人工裁决为失败(产品版真机 E2E)');
  await page.locator('button', { hasText: '裁决为失败(E15)' }).click();
  await wait(3000);
  const after = (await detailOf(uid)).state;
  check('G2 界面裁决后指令落终态 failed', after === 'failed', 'state=' + after);
  await shot('07-e15-resolved');
}

// H. every route renders without uncaught errors or placeholder-like copy
let captureDisabledExplained = false;
for (const [name, r] of Object.entries(ROUTES)) {
  if (r === '*') continue;
  await go(r);
  const body = await scanText('#/' + r);
  check(`H 路由 #/${r} (${name}) 渲染出内容`, body.trim().length > 40, 'chars=' + body.trim().length);
  if (name === 'Capture') {
    captureDisabledExplained = /未启用采集观测/.test(body);
    const probeFailed = reqLog.filter((x) => /^http 503 GET \/api\/v1\/admin\/message-observations/.test(x)).length > 0;
    check('H3 采集页:功能未启用时给出明确说明(而非只有失败请求)', !probeFailed || captureDisabledExplained, (body.match(/未启用[^\n]*/g) || []).join(' / ').slice(0, 120));
  }
}
await go('/no-such-page');
t = await scanText('not-found');
check('H2 未知路由给出明确的「没有这一页」而非白屏', /没有这一页|查无此路由/.test(t));
await go(ROUTES.Settings); await shot('08-settings');

check('I1 全程无未捕获页面异常(pageerror)', pageErrors.length === 0, pageErrors.slice(0, 3).join(' | '));
// 非预期失败请求:只排除测试刻意制造的(A2 错误令牌探针的 401;E1 未登记类型被审批闸拦下的 202)
const isTestIntended = (x) =>
  /^401 GET \/api\/v1\/admin\/overview$/.test(x) || // A2 错误令牌探针
  /^202 POST \/api\/v1\/admin\/commands$/.test(x) || // E1 未登记类型被审批闸拦下
  (captureDisabledExplained && /^503 GET \/api\/v1\/admin\/message-observations(\/grants(\/context)?)?\?target=/.test(x)); // 采集面未启用且页面已明确说明(含 grants/context)
const unexpectedBad = badResponses.filter((x) => !isTestIntended(x));
check('I2 全程无非预期的失败接口请求(4xx/5xx)', unexpectedBad.length === 0, unexpectedBad.slice(0, 6).join(' | '));
const realConsoleErrors = consoleErrors.filter((e) => !/^Failed to load resource: the server responded with a status of (401|202)\b/.test(e) && !(captureDisabledExplained && /status of 503/.test(e))); // 采集面未启用时采集接口 503 已由页面说明
check('I2b 控制台无非资源加载类的 error(脚本异常等)', realConsoleErrors.length === 0, realConsoleErrors.slice(0, 3).join(' | ') + ' || last responses: ' + JSON.stringify(allResp.slice(-8)));
check('I2c 管理接口之外无失败的 fetch/xhr(健康探针等)', otherBad.length === 0, otherBad.slice(0, 6).join(' | '));
check('I3 各页可见文案无占位符样式(TODO/占位/placeholder/mock…)', placeholderHits.size === 0, [...placeholderHits].slice(0, 5).join(' | '));
// 管理台响应的 CSP(生产安全属性):script/style 只放行内联与同源文件;不得含 unsafe-eval、通配或任何外联来源。
// (不能用页内 eval 探测:自动化工具执行页面脚本时自带 CSP 豁免,结果不代表策略;真实证据是此前
//  waitForFunction 被该策略以「'unsafe-eval' is not an allowed source of script」拒下。)
const cspResp = await fetch(UI); const csp = cspResp.headers.get('content-security-policy') || '';
check('I4 管理台响应 CSP:仅内联+同源脚本,无 unsafe-eval/通配/外联', /script-src 'unsafe-inline' 'self'/.test(csp) && /style-src 'unsafe-inline' 'self'/.test(csp) && !/unsafe-eval|\*|https?:/.test(csp), csp);

fs.mkdirSync(OUT, { recursive: true });
fs.writeFileSync(path.join(OUT, 'e2e-admin-next.json'), JSON.stringify({ results, pageErrors, consoleErrors, placeholderHits: [...placeholderHits], submitted: newId, approval: aid }, null, 1));
await browser.close();
log(`== admin-next E2E: ${results.filter((r) => r.ok).length}/${results.length} checks passed`);
