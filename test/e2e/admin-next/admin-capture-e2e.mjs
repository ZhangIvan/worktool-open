// admin-capture E2E — the capture-observation page (admin-next Capture.tsx) with the feature ENABLED, clicked for real.
// No device needed. Companion of admin-actions-e2e.mjs (whose X1 only proves the disabled state under production flags).
//
// Why its own script and server instance: a grant requires a paired device with a current trusted owner (a robot
// binding) AND a registered type-11 receiver, so the server has to run with
//   -enable-query-retention -enable-robot-registry -enable-combined-d2-registry -enable-message-observations
//   -message-observation-policy incoming-text-snapshot-24h-v1
// which is the X11 combined deployment — a different runtime from the production-default one the 86 cases of
// admin-actions-e2e.mjs run against (see run-admin-capture-e2e.sh).
//
// Preconditions are created through the API in the very order the server enforces them, and every refusal is read
// back: paired device → context 409 (no robot owner) → robot registered + bound → context 409 (no type-11 receiver)
// → type-11 receiver bound to the in-process loopback receiver → context 200. Then in the UI: the grant template
// must equal that context, the operator fills the device-profile fields and clicks 创建授权 for real, and the grant
// is proven by GET /grants + policyState=ready + the audit trail. Negative paths (same scope again = overlap,
// placeholder left in place, unknown field) must be refused by the server and shown by the page. Then 撤销授权 in
// the UI → revoked=true, policyState back to approval_required, revoke audit.
import { chromium } from 'playwright';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';
import { createHash, randomBytes } from 'node:crypto';

const BASE = process.env.WT_BASE || 'http://127.0.0.1:8473';
const AT = process.env.WT_AT, APT = process.env.WT_APT, CB_PORT = Number(process.env.WT_CB_PORT || 18474);
const SRC = process.env.WT_SRC || path.resolve('../../../admin-next/src');
const OUT = process.env.WT_OUT || path.resolve('../../../local-private/evidence/2026-11-28/admin-capture');
const CB = `http://127.0.0.1:${CB_PORT}`;
const MODE = process.env.WT_MODE || 'capture'; // 'capture' (X11 combined, feature on) | 'disabled' (retention on, capture flag off)
const log = (...a) => console.log(...a);
if (!AT || !APT) { log('FATAL: 需要 WT_AT / WT_APT'); process.exit(2); }

// ---- routes / API paths from source (never hand-written) -----------------------------------------
const APP = fs.readFileSync(path.join(SRC, 'App.tsx'), 'utf8');
const ROUTES = Object.fromEntries([...APP.matchAll(/<Route path="([^"]+)" element={<(\w+)/g)].map((m) => [m[2], m[1]]));
const EP = fs.readFileSync(path.join(SRC, 'api/endpoints.ts'), 'utf8');
const B = /const B = '([^']+)'/.exec(EP)[1];
const pathOf = (name) => { const m = new RegExp("`\\$\\{B\\}/(" + name + ")[`?]").exec(EP); if (!m) throw new Error('endpoints.ts has no path for ' + name); return B + '/' + m[1]; };
const P = {
  pairingCodes: pathOf('pairing-codes'), devices: pathOf('devices'), robots: pathOf('robots'), callbacks: pathOf('callbacks'),
  observations: pathOf('message-observations'), grants: pathOf('message-observations/grants'), grantsContext: pathOf('message-observations/grants/context'),
  auditLogs: pathOf('logs/audit'),
};
const POLICY = 'incoming-text-snapshot-24h-v1';
log('route: Capture=' + ROUTES.Capture + '  api base: ' + B + '  mode: ' + MODE);

// ---- API helpers ------------------------------------------------------------------------------------
const api = async (p, method = 'GET', body = null, token = AT) => {
  const r = await fetch(BASE + p, { method, headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' }, body: body === null ? undefined : JSON.stringify(body) });
  const text = await r.text(); let json = null; try { json = JSON.parse(text); } catch {}
  return { status: r.status, json, text };
};
const pair = async (body) => {
  const r = await fetch(BASE + '/api/v2/pair', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
  const text = await r.text(); let json = null; try { json = JSON.parse(text); } catch {}
  return { status: r.status, json, text };
};
const wait = (ms) => new Promise((r) => setTimeout(r, ms));
const waitUntil = async (fn, timeoutMs, intervalMs = 400) => { const t0 = Date.now(); let v; while (Date.now() - t0 < timeoutMs) { v = await fn(); if (v) return v; await wait(intervalMs); } return await fn(); };
const canon = (v) => JSON.stringify(v, (_k, x) => (x && typeof x === 'object' && !Array.isArray(x)) ? Object.fromEntries(Object.keys(x).sort().map((k) => [k, x[k]])) : x);

// ---- loopback callback receiver (type-11 target; the server probes GET and expects 200 + application/json) --------
const cbHits = [];
const receiver = http.createServer((req, res) => {
  let data = ''; req.on('data', (c) => (data += c)); req.on('end', () => { cbHits.push({ method: req.method, url: req.url, body: data.slice(0, 200) }); res.writeHead(200, { 'Content-Type': 'application/json' }); res.end('{"ok":true}'); });
});
await new Promise((res, rej) => { receiver.once('error', rej); receiver.listen(CB_PORT, '127.0.0.1', res); });

// ---- results / browser --------------------------------------------------------------------------------
const results = [];
const check = (name, ok, detail = '') => { results.push({ name, ok, detail: String(detail).slice(0, 600) }); log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + String(detail).slice(0, 300) : ''}`); if (!ok) process.exitCode = 1; };
const browser = await chromium.launch({ headless: true, args: ['--no-sandbox'] });
const ctx = await browser.newContext({ viewport: { width: 1400, height: 950 } });
const page = await ctx.newPage();
const pageErrors = []; const consoleErrors = []; const badResponses = [];
page.on('pageerror', (e) => pageErrors.push(String(e.message || e).slice(0, 200)));
page.on('console', (m) => { if (m.type() === 'error' && !/^Failed to load resource:/.test(m.text())) consoleErrors.push(m.text().slice(0, 200)); });
page.on('response', (r) => { if (r.url().includes(B + '/') && r.status() >= 400) badResponses.push(`${r.status()} ${r.request().method()} ${r.url().replace(BASE, '')}`); });
page.on('dialog', (d) => void d.accept()); // 撤销授权的 confirm() 一律接受
// Request log for the capture endpoints: the policy badge lives in the observations read-back, so after a grant
// action the page must re-read it together with the grants list (not wait for the next 8s poll tick).
const netLog = [];
page.on('request', (r) => {
  const u = r.url(); const rel = u.replace(BASE, '');
  if (r.method() === 'GET' && /\/message-observations(\?|\/grants\?)/.test(rel)) netLog.push({ t: Date.now(), method: r.method(), url: rel });
  else if (r.method() !== 'GET' && /\/message-observations\/grants/.test(rel)) netLog.push({ t: Date.now(), method: r.method(), url: rel });
});
const shot = (n) => page.screenshot({ path: path.join(OUT, `capture-${n}.png`), fullPage: false });
const UI = BASE + '/admin/';
const go = async (route) => { await page.goto(UI + '#' + route, { waitUntil: 'networkidle' }); await wait(700); };
const text = () => page.evaluate(() => document.body.innerText);
const markToasts = () => page.evaluate(() => { document.querySelectorAll('.toast').forEach((e) => e.setAttribute('data-e2e-seen', '1')); });
const lastToast = async (re, ms = 12000) => waitUntil(async () => { const ts = await page.locator('.toast:not([data-e2e-seen])').allInnerTexts(); return ts.find((t) => re.test(t)) || ''; }, ms, 250);
const clickAwait = async (loc, re, ms = 12000) => { await markToasts(); await loc.click(); return lastToast(re, ms); };
const hex = (n) => randomBytes(n).toString('hex');
const sha256 = (s) => createHash('sha256').update(s).digest('hex');

// ---- flow A: capture enabled (X11 combined server) ----------------------------------------------------------
async function enabledFlow() {
    // ==================================================================================================
    // Y. preconditions through the API, in the order the server enforces them (each refusal read back)
    // ==================================================================================================
    const codeRes = await api(P.pairingCodes, 'POST', {});
    const code = codeRes.json?.pairingCode;
    const CAP = 'e2e-cap-' + Date.now().toString(36);
    const pr = await pair({ pairingCode: code, deviceId: CAP, deviceName: 'E2E 采集设备', ed25519PublicKey: hex(32), x25519EphemeralPublicKey: hex(32) });
    check('Y1 经接口签发配对码并配对一台永不上线的设备(201)', codeRes.status === 201 && /^\d{6}$/.test(code || '') && pr.status === 201 && pr.json?.deviceId === CAP, `status=${pr.status} ${pr.text.slice(0, 100)}`);
    const obsState = async () => (await api(P.observations + '?target=' + CAP)).json;
    const o0 = await obsState();
    check('Y2 观测读回:enabled=true、policyState=approval_required、items=[](旗标已开、尚无授权)', o0?.enabled === true && o0?.policyState === 'approval_required' && Array.isArray(o0?.items) && o0.items.length === 0 && o0?.snapshotSemantics === 'visible_incoming_text_not_new_message', JSON.stringify(o0));
    const ctx0 = await api(P.grantsContext + '?target=' + CAP);
    check('Y3 授权上下文:设备未绑定机器人 → 409 CAPTURE_APPROVAL_UNAVAILABLE', ctx0.status === 409 && ctx0.json?.error === 'CAPTURE_APPROVAL_UNAVAILABLE', `status=${ctx0.status} ${ctx0.text.slice(0, 100)}`);
    const robot = 'e2e-cap-robot';
    const reg = await api(P.robots, 'POST', { robotId: robot });
    const bind = await api(P.robots + '/' + robot + '/binding', 'POST', { deviceId: CAP });
    const robotsList = (await api(P.robots)).json;
    check('Y4 经接口登记机器人并绑定到该设备(201 + changed=true;机器人台账列出绑定)', reg.status === 201 && bind.status === 200 && bind.json?.changed === true && robotsList?.robots?.some((r) => r.robotId === robot && r.deviceId === CAP), `reg=${reg.status} bind=${bind.text.slice(0, 80)} list=${JSON.stringify(robotsList?.robots ?? [])}`);
    const ctx1 = await api(P.grantsContext + '?target=' + CAP);
    check('Y5 授权上下文:已绑定机器人但未登记 type-11 接收器 → 仍 409', ctx1.status === 409 && ctx1.json?.error === 'CAPTURE_APPROVAL_UNAVAILABLE', `status=${ctx1.status}`);
    const cbRes = await api(P.callbacks, 'POST', { robotId: robot, type: 11, callBackUrl: CB + '/cb11' });
    const cbs = (await api(P.callbacks)).json?.callbacks ?? [];
    const cbRow = cbs.find((b) => b.robotId === robot && b.type === 11);
    check('Y6 经接口为该机器人登记 type-11(消息)回调到回环接收器(服务端先 GET 探测)', cbRes.status === 200 && cbRow?.callbackUrl === CB + '/cb11' && cbRow?.enabled === true && cbHits.some((h) => h.method === 'GET' && h.url === '/cb11'), `status=${cbRes.status} row=${JSON.stringify(cbRow ?? {})} hits=${JSON.stringify(cbHits)}`);
    const ctx2 = await api(P.grantsContext + '?target=' + CAP);
    const context = ctx2.json;
    check('Y7 授权上下文 200:expectedOwner.robotId=已绑定机器人、expectedCallback{type11 行 id,version}、policy、maxValidUntil(≤24h)、supportedCaptureModes=[single_snapshot_v1]',
      ctx2.status === 200 && context?.expectedOwner?.robotId === robot && /^[0-9a-f]{64}$/.test(context?.expectedOwner?.realm || '') && /^[0-9a-f]{64}$/.test(context?.expectedOwner?.incarnation || '') && Number.isInteger(context?.expectedCallback?.id) && Number.isInteger(context?.expectedCallback?.version) && context?.policy === POLICY && context?.enabled === true && context?.maxValidUntil > Date.now() && context?.maxValidUntil <= Date.now() + 24 * 3600 * 1000 && canon(context?.supportedCaptureModes) === '["single_snapshot_v1"]',
      JSON.stringify(context));

    // ==================================================================================================
    // G. the capture page: template = context · policy badge · fill + click 创建授权 · read back · negatives · 撤销
    // ==================================================================================================
    const tNav = Date.now();
    await go(ROUTES.Capture);
    const grantPanel = page.locator('.panel', { has: page.locator('.panel-title', { hasText: '有效授权' }) });
    const grantBody = grantPanel.locator('textarea');
    const tplMs = await waitUntil(async () => (/expectedOwner/.test(await grantBody.inputValue()) ? Date.now() - tNav : 0), 20000, 200);
    // 阈值 20s：修复前上下文要等满 30s 轮询周期，任何 <30s 的阈值都能区分；10s 在慢宿主上偶发越界（2026-11-28 晚实测 10.2s，磁盘元数据 5~17ms/文件）。
    check('G0 进入采集页后授权模板 promptly 出现(设备作用域异步到达后各轮询立即重启;修复前上下文要等满 30s 周期,首轮 E2E 20s 内都没等到)', tplMs > 0 && tplMs < 20000, `template after ${tplMs} ms`);
    const tpl = JSON.parse(await grantBody.inputValue());
    const headText = await text();
    // maxValidUntil is "now + 24h" at each context call: the page's own poll happened after Y7 and before this fresh
    // read, so the template's validUntil (= the page's maxValidUntil) must sit between the two.
    const ctxFresh = (await api(P.grantsContext + '?target=' + CAP)).json;
    check('G1 授权模板由服务端上下文生成:expectedOwner/expectedCallback/policy 逐键等于接口读回;validUntil=上下文 maxValidUntil(两次读回之间);scopeKind/allow*/target 正确;captureMode=服务端列出的 single_snapshot_v1;页头设备作用域=该设备',
      canon(tpl.expectedOwner) === canon(context.expectedOwner) && canon(tpl.expectedCallback) === canon(context.expectedCallback) && tpl.policy === context.policy && tpl.validUntil >= context.maxValidUntil - 1000 && tpl.validUntil <= ctxFresh.maxValidUntil && tpl.target === CAP && tpl.scopeKind === 'display_title_class' && tpl.allowSameTitleRooms === true && tpl.allowVisibleSnapshots === true && tpl.captureMode === 'single_snapshot_v1' && new RegExp(CAP.slice(0, 12)).test(headText),
      `validUntil=${tpl.validUntil} api=[${context.maxValidUntil},${ctxFresh.maxValidUntil}] owner=${canon(tpl.expectedOwner)} cb=${canon(tpl.expectedCallback)}`);
    const badge = page.locator('[data-testid="capture-policy"]');
    await waitUntil(async () => (await badge.getAttribute('data-policy')) === 'approval_required', 15000);
    const badge0 = await badge.innerText();
    check('G2 页面显式显示策略状态 approval_required(服务端 policyState;此前只埋在观测 JSON 里)', /approval_required/.test(badge0) && /visible_incoming_text_not_new_message/.test(badge0), badge0.replace(/\n/g, ' | '));
    check('G2b 观测 JSON 块同为 approval_required;「创建授权」已可用(上下文已到);「撤销授权」在填入 grantId 前不可点',
      /"policyState":\s*"approval_required"/.test(await text()) && (await page.locator('[data-testid="capture-create"]').isEnabled()) && (await page.locator('[data-testid="capture-revoke"]').isDisabled()));
    await shot('01-approval-required');

    const stamp = Date.now().toString(36);
    const filled = {
      ...tpl,
      approvalRef: 'e2e-approval-' + stamp,
      validUntil: Date.now() + 2 * 3600 * 1000,
      profileId: 'e2e-profile-' + stamp,
      profileHash: sha256('e2e-profile-' + stamp),
      appVersion: '5.0.13(84802)',
      roomType: 2,
      title: 'E2E 采集会话 ' + stamp,
    };
    await grantBody.fill(JSON.stringify(filled, null, 2));
    const grantsList = async () => (await api(P.grants + '?target=' + CAP)).json?.items ?? [];
    const n0 = (await grantsList()).length;
    const createToast = await clickAwait(page.locator('[data-testid="capture-create"]'), /授权已创建|Approval not applied|scoped approval/);
    const grant = await waitUntil(async () => (await grantsList()).find((g) => g.approvalRef === filled.approvalRef), 8000);
    const gid = grant?.grantId;
    check('G3 真点「创建授权」→ 服务端 grants 列表新增该授权(32 位 hex grantId;target/profileId/appVersion/validUntil=填写值;revoked=false;captureMode=single_snapshot_v1;budgetSpent=false;scopeKind=display_title_class)',
      /授权已创建/.test(createToast) && !!gid && /^[0-9a-f]{32}$/.test(gid) && (await grantsList()).length === n0 + 1 && grant.target === CAP && grant.profileId === filled.profileId && grant.appVersion === filled.appVersion && grant.validUntil === filled.validUntil && grant.revoked === false && grant.captureMode === 'single_snapshot_v1' && grant.budgetSpent === false && grant.scopeKind === 'display_title_class' && grant.allowVisibleSnapshots === true && grant.allowSameTitleRooms === true,
      `${createToast} || ${JSON.stringify(grant ?? {})}`);
    const o1 = await obsState();
    check('G4 服务端 policyState:approval_required → ready(该设备已有可接受匹配快照的有效授权)', o1?.policyState === 'ready' && o1?.enabled === true && o1.items.length === 0, `policyState=${o1?.policyState}`);
    const auditOf = async (kind) => (await api(P.auditLogs + '?kind=' + kind)).json?.entries ?? [];
    const a0 = (await auditOf('message_observation_grant')).find((e) => e.subject === gid);
    let a0d = null; try { a0d = JSON.parse(a0?.detail ?? 'null'); } catch {}
    check('G5 授权入审计:kind=message_observation_grant、subject=grantId、detail{operation:approve-visible-snapshot,policy,actorScope:admin,approvalRef,captureMode}',
      !!a0d && a0d.operation === 'approve-visible-snapshot' && a0d.policy === POLICY && a0d.actorScope === 'admin' && a0d.approvalRef === filled.approvalRef && a0d.captureMode === 'single_snapshot_v1', String(a0?.detail));
    const grantsBlock = grantPanel.locator('pre.codeblock');
    // The POST that created the grant, and the first observations re-read after it (must follow immediately, not 8s later).
    const tPost = [...netLog].reverse().find((e) => e.method === 'POST' && e.url.endsWith('/message-observations/grants'))?.t ?? 0;
    const obsAfter = (t0) => netLog.find((e) => e.method === 'GET' && /\/message-observations\?/.test(e.url) && e.t > t0);
    const firstObs = await waitUntil(() => obsAfter(tPost), 12000, 200);
    check('G6a 创建动作后页面立即重读观测读回(与 grants 一起;修复前只刷 grants,policyState 要等下一个 8s 轮询)', !!firstObs && firstObs.t - tPost < 3000, firstObs ? `GET message-observations ${firstObs.t - tPost} ms after POST grants` : 'no observations re-read within 12s');
    const afterCreate = await waitUntil(async () => {
      const policy = await badge.getAttribute('data-policy');
      const block = await grantsBlock.innerText();
      return policy === 'ready' && new RegExp(`"grantId":\\s*"${gid}"`).test(block) && new RegExp(`"revoked":\\s*false`).test(block) ? { policy, block } : '';
    }, 12000);
    check('G6 页面策略状态随授权动作即时变 ready(与 grants 一起刷新;此前只刷 grants、徽记要等 8s 轮询);授权列表 JSON 含该 grantId 且 revoked=false',
      !!afterCreate, afterCreate ? (await badge.innerText()).replace(/\n/g, ' | ') : 'timeout');
    await waitUntil(async () => (await page.locator('[data-testid="capture-grant-created"]').count()) > 0, 8000);
    const createdText = await page.locator('[data-testid="capture-grant-created"]').innerText();
    check('G7 页面当场显示创建响应(grantId / 有效至 / captureMode;此前响应被丢弃,只能去列表里找)', createdText.includes(gid) && /single_snapshot_v1/.test(createdText) && /有效至 \d{4}-\d{2}-\d{2}/.test(createdText), createdText.replace(/\n/g, ' | '));
    await shot('02-ready');

    // Negative paths — each must be refused by the server, shown by the page, and leave the grant count unchanged.
    // 负例必须真的被服务端以对应状态码拒绝：只匹配 toast 文案的话，409 退化成 400 也全绿（2026-11-28 独立审计）。
    const refusedWith = (since, code) => {
      const hit = badResponses.slice(since).filter((x) => /message-observations\/grants$/.test(x));
      return hit.length === 1 && hit[0].startsWith(code + ' ');
    };
    const dupBefore = badResponses.length;
    const dupToast = await clickAwait(page.locator('[data-testid="capture-create"]'), /Approval not applied|scoped approval|授权已创建/);
    check('G8 负例:同范围再次提交(重叠)→ 服务端 409 CAPTURE_APPROVAL_REJECTED,界面显示服务端原因,授权数不变', /Approval not applied/.test(dupToast) && refusedWith(dupBefore, 409) && (await grantsList()).length === n0 + 1, dupToast);
    const placeholder = { ...filled, title: 'E2E 采集会话-占位 ' + stamp, profileHash: '<设备采集档案哈希>' };
    await grantBody.fill(JSON.stringify(placeholder, null, 2));
    const phBefore = badResponses.length;
    const phToast = await clickAwait(page.locator('[data-testid="capture-create"]'), /Approval not applied|scoped approval|授权已创建/);
    check('G9 负例:占位串未替换(profileHash 非法)→ 服务端 409,界面显示原因,授权数不变', /Approval not applied/.test(phToast) && refusedWith(phBefore, 409) && (await grantsList()).length === n0 + 1, phToast);
    const unknown = { ...filled, title: 'E2E 采集会话-未知字段 ' + stamp, extra: 1 };
    await grantBody.fill(JSON.stringify(unknown, null, 2));
    const ukBefore = badResponses.length;
    const ukToast = await clickAwait(page.locator('[data-testid="capture-create"]'), /Approval not applied|scoped approval|授权已创建/);
    check('G10 负例:多出未知字段 → 服务端 400 INVALID_APPROVAL(严格字段集),界面显示原因,授权数不变', /scoped approval/.test(ukToast) && refusedWith(ukBefore, 400) && (await grantsList()).length === n0 + 1, ukToast);
    await shot('03-negatives');

    // Revoke in the UI: type the grantId, click, accept the confirm dialog.
    await grantPanel.locator('input[placeholder^="grantId"]').fill(gid);
    const revToast = await clickAwait(page.locator('[data-testid="capture-revoke"]'), /已撤销|REVOKE_NOT_APPLIED/);
    const revoked = await waitUntil(async () => (await grantsList()).find((g) => g.grantId === gid)?.revoked === true, 8000);
    const o2 = await obsState();
    check('G11 界面「撤销授权」(确认弹窗)→ 服务端该授权 revoked=true', /已撤销/.test(revToast) && revoked === true, revToast);
    check('G12 撤销后服务端 policyState 回到 approval_required', o2?.policyState === 'approval_required' && o2?.enabled === true, `policyState=${o2?.policyState}`);
    const a1 = (await auditOf('message_observation_grant')).find((e) => e.subject === gid && /"operation":"revoke"/.test(e.detail));
    check('G13 撤销入审计(同 subject,detail{operation:revoke,body:erased})', !!a1 && /body":"erased"/.test(a1.detail), String(a1?.detail));
    const tDel = [...netLog].reverse().find((e) => e.method === 'DELETE' && /\/message-observations\/grants\//.test(e.url))?.t ?? 0;
    const firstObs2 = await waitUntil(() => obsAfter(tDel), 12000, 200);
    check('G13b 撤销动作后页面同样立即重读观测读回', !!firstObs2 && firstObs2.t - tDel < 3000, firstObs2 ? `GET message-observations ${firstObs2.t - tDel} ms after DELETE` : 'no observations re-read within 12s');
    const afterRevoke = await waitUntil(async () => {
      const policy = await badge.getAttribute('data-policy');
      const block = await grantsBlock.innerText();
      const notice = await page.locator('[data-testid="capture-grant-created"]').count();
      return policy === 'approval_required' && new RegExp(`"grantId":\\s*"${gid}"[\\s\\S]*?"revoked":\\s*true`).test(block) && notice === 0 ? { policy, block } : '';
    }, 12000);
    check('G14 页面策略状态回到 approval_required;授权列表 JSON 该授权 "revoked": true;创建提示已收起',
      !!afterRevoke && /"revoked": true/.test(afterRevoke.block), afterRevoke ? (await badge.innerText()).replace(/\n/g, ' | ') : 'timeout');
    await shot('04-revoked');
    const g2 = (await api(P.grants + '?target=' + CAP)).json;
    check('G15 服务端授权元数据在撤销后仍可读(Grant 文档:无标题/正文;grantId/approvalRef/validUntil 保留,revoked=true)', g2?.items?.length === 1 && g2.items[0].grantId === gid && g2.items[0].approvalRef === filled.approvalRef && g2.items[0].revoked === true && !('title' in g2.items[0]) && !('profileHash' in g2.items[0]), JSON.stringify(g2?.items?.[0] ?? {}));

    // ---- hygiene -------------------------------------------------------------------------------------
    check('Z1 全程无未捕获页面异常(pageerror)', pageErrors.length === 0, pageErrors.slice(0, 3).join(' | '));
    check('Z2 控制台无脚本错误(资源加载失败除外)', consoleErrors.length === 0, consoleErrors.slice(0, 3).join(' | '));
    const intended = (x) =>
      /^409 POST \/api\/v1\/admin\/message-observations\/grants$/.test(x) || // G8/G9 negative paths refused by the server
      /^400 POST \/api\/v1\/admin\/message-observations\/grants$/.test(x); // G10 unknown field refused at decode
    const unexpected = badResponses.filter((x) => !intended(x));
    check('Z3 全程无非预期的失败接口请求(仅刻意制造的两条 409 与一条 400)', unexpected.length === 0, unexpected.slice(0, 6).join(' | '));
}

// ---- flow B: retention on but -enable-message-observations off (all three capture endpoints answer 200) ------
// Before 2026-11-28 the page only recognised the 503 face as "off": here every call succeeded, the badge had no state,
// 创建授权 was merely grey with a tooltip blaming a missing owner/receiver, and the flag notice never showed.
async function disabledFlow() {
  const codeRes = await api(P.pairingCodes, 'POST', {});
  const CAP = 'e2e-capoff-' + Date.now().toString(36);
  const pr = await pair({ pairingCode: codeRes.json?.pairingCode, deviceId: CAP, deviceName: 'E2E 采集关态设备', ed25519PublicKey: hex(32), x25519EphemeralPublicKey: hex(32) });
  check('R1 经接口配对设备(201)取得作用域', pr.status === 201 && pr.json?.deviceId === CAP, `status=${pr.status}`);
  const o = (await api(P.observations + '?target=' + CAP)).json;
  const c = await api(P.grantsContext + '?target=' + CAP);
  const g = await api(P.grants + '?target=' + CAP);
  check('R2 服务端(留存开、采集旗标关):三个采集接口都是 200 而非 503——观测 enabled=false/policyState=disabled,上下文 enabled=false 且无 expectedOwner,grants items=[]',
    o?.enabled === false && o?.policyState === 'disabled' && c.status === 200 && c.json?.enabled === false && c.json?.expectedOwner === undefined && g.status === 200 && Array.isArray(g.json?.items) && g.json.items.length === 0, JSON.stringify({ o, c: c.json, g: g.json }));
  await go(ROUTES.Capture);
  const badge = page.locator('[data-testid="capture-policy"]');
  await waitUntil(async () => (await badge.getAttribute('data-policy')) === 'disabled', 15000);
  const btxt = await badge.innerText();
  const t = await text();
  check('R3 采集页:徽记 disabled + 「未启用采集观测」旗标提示(旗标名正确);「创建授权」与「撤销授权」都不可点,创建 tooltip 说明是未启用(此前说成缺归属/接收器);模板停在占位文案',
    /disabled/.test(btxt) && /未启用采集观测/.test(btxt) && /-enable-message-observations/.test(t) && /-enable-query-retention/.test(t) && (await page.locator('[data-testid="capture-create"]').isDisabled()) && (await page.locator('[data-testid="capture-create"]').getAttribute('title')) === '服务端未启用采集观测,无法建授权' && (await page.locator('[data-testid="capture-revoke"]').isDisabled()) && !/expectedOwner/.test(await page.locator('.panel', { has: page.locator('.panel-title', { hasText: '有效授权' }) }).locator('textarea').inputValue()),
    btxt.replace(/\n/g, ' | '));
  await shot('05-retention-only-disabled');
  const unexpected = badResponses.filter(() => true);
  check('R4 此态下浏览器侧没有任何失败接口请求(全部 200;此前靠 503 判断未启用,这里根本不会有 503)', unexpected.length === 0, unexpected.slice(0, 6).join(' | '));
}

try {
  // ---- login ------------------------------------------------------------------------------------------
  await page.goto(UI, { waitUntil: 'networkidle' });
  await page.waitForSelector('#tk-admin', { timeout: 15000 });
  await page.fill('#tk-admin', AT); await page.fill('#tk-approver', APT);
  await page.click('button.btn-primary');
  await page.waitForSelector('h2:has-text("调度总览")', { timeout: 15000 });
  check('Z0 管理令牌 + 审批令牌登录进入调度总览', true);

  if (MODE === 'disabled') await disabledFlow(); else await enabledFlow();
} catch (e) {
  check('FATAL 脚本中途异常', false, String(e && e.stack ? e.stack : e).slice(0, 600));
  try { await shot('99-fatal'); } catch {}
} finally {
  fs.mkdirSync(OUT, { recursive: true });
  const pass = results.filter((r) => r.ok).length;
  fs.writeFileSync(path.join(OUT, 'e2e-admin-capture' + (MODE === 'disabled' ? '-disabled' : '') + '.json'), JSON.stringify({ base: BASE, at: new Date().toISOString(), pass, total: results.length, results, pageErrors, consoleErrors, badResponses, cbHits: cbHits.length, server: (await api(B + '/server-version')).json }, null, 1));
  log(`\n${pass}/${results.length} passed → ${path.join(OUT, 'e2e-admin-capture' + (MODE === 'disabled' ? '-disabled' : '') + '.json')}`);
  await browser.close();
  receiver.close();
}
