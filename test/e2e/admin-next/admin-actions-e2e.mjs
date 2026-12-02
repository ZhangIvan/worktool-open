// admin-actions E2E — the secondary pages of admin-next, clicked for real. No device needed.
//
// What it covers (everything here was only *rendered* by admin-e2e.mjs before 2026-11-27; the actions were never
// clicked, which is how a queue table that read a non-existent key and a callback form that could only 400 survived):
//   devices (pairing code TTL / pause / resume / unbind) · queue (rows / priority / remove / clear / clears record)
//   callbacks (bind / probe / update / delete / probe-failure path) · cron (preview / create / disable / enable / delete)
//   batches (submit / cancel) · logs (edge column / audit subject / authenticated export jsonl + csv)
//   settings (guard round trip / token rotation shows the new token / breaker reset) · approvals (command column, reject)
//   console-direct catalog types 102/301/302/305/306/307 (pick in the send panel, type params, click submit, read the server back;
//   305 is L2 → pending approval, rejected in the UI; 305 without originalContent is refused at submit)
//   detail drawer (real edge names) · capture (disabled ⇒ read-only notice)
//   + N 通讯加密开关 (2026-11-28): real click 开启/关闭 on the settings page, proven by GET /settings + the audit
//     trail AND by real v2 WebSocket sessions opened from this script (accepted when off, refused with
//     "encryption policy unavailable or unmet" when on), then restored to off.
//   + F SR-11 外链资源域名白名单 (2026-11-29, R15-FILE-DOMAIN): on the settings page type two domains, really click
//     「保存白名单」(= PUT /settings/file-domains, whole-list replace), read the server back (list + audit), remove one line
//     and save again, an invalid domain (https://…) is flagged inline and the save is disabled while a direct PUT proves
//     the server's own 400 + zero write; finally a fileUrl command submitted through the API is queued while the domain is
//     registered and refused with FILE_DOMAIN_NOT_ALLOWED after the list is cleared (restored to empty).
//
// Preconditions are created through the public API, not through the UI under test: a never-connecting device is paired
// through POST /api/v2/pair (so the device ledger has a row and the pages get a target scope), queued commands are
// submitted for that offline device, a batch is created, a robot token is issued. Every UI action is then proven by
// reading the server back through the API.
//
// Run it with run-admin-actions-e2e.sh (starts the production server binary with production-default flags and
// -admin-ui pointing at a fresh admin-next/dist). Route paths and API paths are read from the admin-next source.
import { chromium } from 'playwright';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';
import { createHash, createHmac, generateKeyPairSync, randomBytes, randomUUID } from 'node:crypto';

const BASE = process.env.WT_BASE || 'http://127.0.0.1:8471';
const AT = process.env.WT_AT, APT = process.env.WT_APT, CB_PORT = Number(process.env.WT_CB_PORT || 18464);
const SRC = process.env.WT_SRC || path.resolve('../../../admin-next/src');
const OUT = process.env.WT_OUT || path.resolve('../../../local-private/evidence/2026-11-27/admin-actions');
const CB = `http://127.0.0.1:${CB_PORT}`;
const log = (...a) => console.log(...a);
if (!AT || !APT) { log('FATAL: 需要 WT_AT / WT_APT'); process.exit(2); }

// ---- routes / API paths from source -------------------------------------------------------------
const APP = fs.readFileSync(path.join(SRC, 'App.tsx'), 'utf8');
const ROUTES = Object.fromEntries([...APP.matchAll(/<Route path="([^"]+)" element={<(\w+)/g)].map((m) => [m[2], m[1]]));
const EP = fs.readFileSync(path.join(SRC, 'api/endpoints.ts'), 'utf8');
const B = /const B = '([^']+)'/.exec(EP)[1];
const pathOf = (name) => { const m = new RegExp("`\\$\\{B\\}/(" + name + ")[`?]").exec(EP); if (!m) throw new Error('endpoints.ts has no path for ' + name); return B + '/' + m[1]; };
const P = {
  overview: B + '/overview', devices: pathOf('devices'), pairingCodes: pathOf('pairing-codes'), commands: pathOf('commands'),
  queue: pathOf('queue'), queueClears: pathOf('queue/clears'), approvals: pathOf('approvals'), cronJobs: pathOf('cron-jobs'),
  batches: pathOf('batches'), callbacks: pathOf('callbacks'), execLogs: pathOf('logs/executions'), auditLogs: pathOf('logs/audit'),
  tokens: pathOf('tokens'), settings: pathOf('settings'), observations: pathOf('message-observations'),
  fileDomains: pathOf('settings/file-domains'),
};
log('routes: ' + Object.entries(ROUTES).map(([k, v]) => k + '=' + v).join(' '));
log('api base: ' + B);

// ---- API helpers ----------------------------------------------------------------------------------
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
// Canonical JSON (keys sorted recursively): the server marshals {type, ...params} as a Go map (sorted keys), the page typed the JSON
// in another order — key order is not part of the payload contract, so compare canonical forms, not raw strings.
const canon = (v) => JSON.stringify(v, (_k, x) => (x && typeof x === 'object' && !Array.isArray(x)) ? Object.fromEntries(Object.keys(x).sort().map((k) => [k, x[k]])) : x);

// ---- minimal v2 spec client for the encryption probe (spec §5.2.2/§5.4.1; same formulas as test/e2e/run_cross_e2e.py) ----
// Frames are built here with node:crypto; the WebSocket itself is opened inside the browser page (see v2Probe below).
// Only what the encryption switch acts on: a hello (empty payload, HMAC over sha256("")) with a chosen
// capabilities.encryptTypeMax, and optionally one plaintext business frame (socketType 3, encryptType 0, HMAC valid)
// sent after hello_ack. Result: {helloAck: boolean, close:{code,reason}|null, timeout}.
const EMPTY_SHA256 = 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855';
const POLICY_REASON = 'encryption policy unavailable or unmet';
const frameMeta = (tokenHex, commandId, seq, digest, tokenVersion) => {
  const ts = Date.now(), nonce = randomBytes(16).toString('hex'), eventId = randomUUID();
  const hmac = createHmac('sha256', Buffer.from(tokenHex, 'hex')).update(`${commandId}|${eventId}|${seq}|${ts}|${nonce}|${digest}`, 'utf8').digest('hex');
  return { ver: 2, ts, nonce, hmac, seq, eventId, commandId, tokenVersion };
};
const WS_BASE = BASE.replace(/^http/, 'ws');
const rawPublicHex = (publicKey) => publicKey.export({ type: 'spki', format: 'der' }).subarray(-32).toString('hex');

// ---- loopback callback receiver (the server probes GET and expects 200 + application/json) --------
const cbHits = [];
const receiver = http.createServer((req, res) => {
  let data = ''; req.on('data', (c) => (data += c)); req.on('end', () => { cbHits.push({ method: req.method, url: req.url, body: data.slice(0, 200) }); res.writeHead(200, { 'Content-Type': 'application/json' }); res.end('{"ok":true}'); });
});
await new Promise((res, rej) => { receiver.once('error', rej); receiver.listen(CB_PORT, '127.0.0.1', res); });

// ---- results / browser ----------------------------------------------------------------------------
const results = [];
const check = (name, ok, detail = '') => { results.push({ name, ok, detail: String(detail).slice(0, 600) }); log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + String(detail).slice(0, 300) : ''}`); if (!ok) process.exitCode = 1; };
const browser = await chromium.launch({ headless: true, args: ['--no-sandbox'] });
const ctx = await browser.newContext({ viewport: { width: 1400, height: 950 }, acceptDownloads: true });
const page = await ctx.newPage();
const pageErrors = []; const consoleErrors = []; const badResponses = [];
page.on('pageerror', (e) => pageErrors.push(String(e.message || e).slice(0, 200)));
page.on('console', (m) => { if (m.type() === 'error' && !/^Failed to load resource:/.test(m.text())) consoleErrors.push(m.text().slice(0, 200)); });
page.on('response', (r) => { if (r.url().includes(B + '/') && r.status() >= 400) badResponses.push(`${r.status()} ${r.request().method()} ${r.url().replace(BASE, '')}`); });
// confirm() 一律接受;prompt() 只在「驳回理由」出现,给固定理由(断言它进了审计)。
page.on('dialog', (d) => { if (d.type() === 'prompt') void d.accept('E2E 驳回:离线设备上的 L2 演练'); else void d.accept(); });
const shot = (n) => page.screenshot({ path: path.join(OUT, `actions-${n}.png`), fullPage: false });
const UI = BASE + '/admin/';
const go = async (route) => { await page.goto(UI + '#' + route, { waitUntil: 'networkidle' }); await wait(700); };
const text = () => page.evaluate(() => document.body.innerText);
// toast 会停留 4.2 s:动作前给已有 toast 打标,之后只认**新出现**且匹配的那一条(首轮曾把上一个动作的提示当成本次结果)。
const markToasts = () => page.evaluate(() => { document.querySelectorAll('.toast').forEach((e) => e.setAttribute('data-e2e-seen', '1')); });
const lastToast = async (re, ms = 12000) => waitUntil(async () => { const ts = await page.locator('.toast:not([data-e2e-seen])').allInnerTexts(); return ts.find((t) => re.test(t)) || ''; }, ms, 250);
const clickAwait = async (loc, re, ms = 12000) => { await markToasts(); await loc.click(); return lastToast(re, ms); };
const rowFor = (needle) => page.locator('tbody tr', { hasText: needle }).first();
const DEV_PREFIX = 'e2e-offline-';
// The WebSocket runs INSIDE the browser page (Chromium's client), not in Node: the server's closeWith only writes the
// close frame and relies on the peer to close (the Android/OkHttp client does), and Node's undici WebSocket defers its
// 'close' event until the server drops TCP — so the refusal is never surfaced there. Chromium fires 'close' on the
// close frame, with the server's code and reason, which is exactly what the N section asserts.
const v2Probe = (deviceId, tokenHex, wsPath, encryptTypeMax, plaintextBusiness, tokenVersion = 1) => {
  const helloFrame = JSON.stringify({ type: 'hello', deviceId, tokenVersion, lastEpoch: 0, lastReceivedSeq: 0,
    capabilities: { clientVersion: 'admin-e2e/1.0', encryptTypeMax, commands: [] }, meta: frameMeta(tokenHex, '', 1, EMPTY_SHA256, tokenVersion) });
  let businessFrame = null;
  if (plaintextBusiness) {
    const item = { type: 513, errorCode: 0, errorReason: '', runTime: '2026-11-28 12:00:00', timeCost: 1, successList: [], failList: [], metaJson: '{"dispatchId":"e2e-encryption-probe"}' };
    const list = JSON.parse(canon([item])); // sent bytes are already canonical, so the server re-canonicalizes to the same digest
    const digest = createHash('sha256').update(canon(list), 'utf8').digest('hex');
    const d = new Date(), p = (n) => String(n).padStart(2, '0');
    const messageId = `${d.getUTCFullYear()}-${p(d.getUTCMonth() + 1)}-${p(d.getUTCDate())}#${p(d.getUTCHours())}:${p(d.getUTCMinutes())}:${p(d.getUTCSeconds())}#${randomUUID()}`;
    businessFrame = JSON.stringify({ socketType: 3, messageId, meta: frameMeta(tokenHex, '', 2, digest, tokenVersion), apiSend: 1, encryptType: 0, list });
  }
  return page.evaluate(({ url, hello, business }) => new Promise((resolve) => {
    const out = { helloAck: false, close: null, timeout: false };
    const ws = new WebSocket(url);
    const timer = setTimeout(() => { out.timeout = true; try { ws.close(); } catch {} resolve(out); }, 10000);
    ws.addEventListener('open', () => ws.send(hello));
    ws.addEventListener('message', (ev) => {
      let m = null; try { m = JSON.parse(ev.data); } catch {}
      if (!m || m.type !== 'hello_ack' || out.helloAck) return;
      out.helloAck = true;
      if (business) ws.send(business); else { try { ws.close(); } catch {} }
    });
    ws.addEventListener('close', (ev) => { clearTimeout(timer); out.close = { code: ev.code, reason: ev.reason }; resolve(out); });
    ws.addEventListener('error', () => {});
  }), { url: WS_BASE + wsPath, hello: helloFrame, business: businessFrame });
};

try {
  // ---- login (admin + approver) -------------------------------------------------------------------
  await page.goto(UI, { waitUntil: 'networkidle' });
  await page.waitForSelector('#tk-admin', { timeout: 15000 });
  await page.fill('#tk-admin', AT); await page.fill('#tk-approver', APT);
  await page.click('button.btn-primary');
  await page.waitForSelector('h2:has-text("调度总览")', { timeout: 15000 });
  check('Z0 管理令牌 + 审批令牌登录进入调度总览', true);

  // ==================================================================================================
  // P. devices: pairing code TTL, then pause / resume / unbind on a device paired through the public API
  // ==================================================================================================
  await go(ROUTES.Devices);
  await page.locator('button', { hasText: '签发配对码' }).click();
  await page.waitForSelector('.paircode', { timeout: 10000 });
  const pairingText = await page.locator('.notice', { has: page.locator('.paircode') }).innerText();
  const code = (await page.locator('.paircode').innerText()).trim();
  check('P1 签发配对码:界面显示 6 位配对码', /^\d{6}$/.test(code), code);
  check('P2 配对码有效期来自服务端 ttlSeconds(此前读不存在的 expiresInMs,后缀永不显示)', /有效期 600s/.test(pairingText), pairingText.replace(/\n/g, ' | ').slice(0, 160));
  const settingsProbe = await api(P.settings);
  check('P2b 服务端设置快照可读(guard 三字段默认值在)', settingsProbe.status === 200 && Number.isInteger(settingsProbe.json?.guard?.l1MaxPerTx), `status=${settingsProbe.status} guard=${JSON.stringify(settingsProbe.json?.guard ?? {})}`);
  const hex = (n) => randomBytes(n).toString('hex');
  const DEV = DEV_PREFIX + Date.now().toString(36);
  const pr = await pair({ pairingCode: code, deviceId: DEV, deviceName: 'E2E 离线设备', ed25519PublicKey: hex(32), x25519EphemeralPublicKey: hex(32) });
  check('P3 用界面签发的配对码经公开配对接口建立设备行(201;该设备永不上线)', pr.status === 201 && pr.json?.deviceId === DEV, `status=${pr.status} ${pr.text.slice(0, 120)}`);
  const devRow = async () => (await api(P.devices)).json?.devices?.find((d) => d.deviceId === DEV);
  check('P3b 服务端设备台账含该设备且状态 active', (await devRow())?.status === 'active');
  await waitUntil(async () => (await rowFor(DEV.slice(0, 14)).count()) > 0, 20000);
  await waitUntil(async () => (await text()).includes(DEV.slice(0, 14)), 20000);
  check('P3c 设备台账页面列出该设备(离线)', (await rowFor(DEV.slice(0, 14)).count()) > 0);
  await shot('01-devices');
  await clickAwait(rowFor(DEV.slice(0, 14)).locator('button', { hasText: '暂停' }), /已暂停/);
  await waitUntil(async () => (await devRow())?.status === 'paused', 8000);
  // 暂停是服务端异步落库：等到状态翻成 paused 再断言（2026-12-02 容器复跑：点击后立刻读会抢在落库前 → 假红）
  const pausedOk = await waitUntil(async () => (await devRow())?.status === 'paused' ? 'paused' : '', 8000);
  check('P4 界面「暂停」→ 服务端设备状态 paused', pausedOk === 'paused');
  await waitUntil(async () => (await rowFor(DEV.slice(0, 14)).locator('button', { hasText: '恢复' }).count()) > 0, 10000);
  await clickAwait(rowFor(DEV.slice(0, 14)).locator('button', { hasText: '恢复' }), /已恢复/);
  await waitUntil(async () => (await devRow())?.status === 'active', 8000);
  check('P5 界面「恢复」→ 服务端设备状态 active', (await devRow())?.status === 'active');
  await waitUntil(async () => (await rowFor(DEV.slice(0, 14)).locator('button', { hasText: '解绑' }).count()) > 0, 10000);
  const unbound = await clickAwait(rowFor(DEV.slice(0, 14)).locator('button', { hasText: '解绑' }), /已解绑/);
  check('P6 界面「解绑」(确认弹窗)→ 服务端返回成功', /已解绑/.test(unbound), unbound);

  // ==================================================================================================
  // Q. queue: three queued commands for the offline device → rows / priority / remove / clear / clears record
  // ==================================================================================================
  const submit = async (type, params) => { const r = await api(P.commands, 'POST', { target: DEV, type, params }); return r; };
  const qids = [];
  for (let i = 0; i < 3; i++) { const r = await submit(102, { type: 102 }); if (r.status === 201 && r.json?.commandId) qids.push(r.json.commandId); }
  const queueState = async () => (await api(P.queue)).json?.queue?.filter((x) => x.target === DEV).map((x) => x.commandId) ?? [];
  check('Q0 经接口向离线设备提交 3 条指令,均入队', qids.length === 3 && (await queueState()).length === 3, `ids=${qids.map((x) => x.slice(0, 8)).join(',')} queue=${(await queueState()).length}`);
  await go(ROUTES.Queue);
  await waitUntil(async () => (await page.locator('tbody tr').count()) === 3, 15000);
  let qt = await text();
  check('Q1 队列页列出这 3 条排队指令(列表键 queue;此前读 rows → 表格恒空)', qids.every((id) => qt.includes(id.slice(0, 10))) && (await page.locator('tbody tr').count()) === 3, `rows=${await page.locator('tbody tr').count()}`);
  // 设备作用域(舰队列表 → target)晚于队列表到达:等到页头出现作用域且按钮真正可点再断言(2026-11-29 实测
  // 第二轮紧跟行数就断言会抢在作用域解析前读到 disabled → 假红;首轮同一代码是绿的)。
  const qScopeOk = await waitUntil(async () => new RegExp(DEV.slice(0, 12)).test(await text()) && (await page.locator('button', { hasText: '清空队列' }).isEnabled()), 15000);
  qt = await text();
  check('Q1b 页头显示设备作用域,清空按钮可用', qScopeOk === true && new RegExp(DEV.slice(0, 12)).test(qt) && (await page.locator('button', { hasText: '清空队列' }).isEnabled()));
  await shot('02-queue');
  const third = qids[2];
  await clickAwait(rowFor(third.slice(0, 10)).locator('button', { hasText: '插队' }), /已请求插队/);
  const afterPriority = await waitUntil(async () => { const q = (await api(P.queue)).json?.queue?.filter((x) => x.target === DEV) ?? []; return q[0]?.commandId === third ? q : ''; }, 8000);
  check('Q2 界面「插队」→ 服务端该指令排到队首(position=1)', !!afterPriority && afterPriority[0].position === 1, JSON.stringify((afterPriority || []).map((x) => [x.commandId.slice(0, 8), x.position])));
  await waitUntil(async () => (await page.locator('tbody tr').first().innerText()).includes(third.slice(0, 10)), 15000);
  check('Q2b 队列表格随之重排(该行到首行)', (await page.locator('tbody tr').first().innerText()).includes(third.slice(0, 10)));
  await clickAwait(rowFor(third.slice(0, 10)).locator('button', { hasText: '移除' }), /已移除/);
  await waitUntil(async () => !(await queueState()).includes(third), 8000);
  check('Q3 界面「移除」→ 服务端队列不再含该指令', !(await queueState()).includes(third) && (await api(P.commands + '/' + third)).json?.command?.state !== 'queued', `state=${(await api(P.commands + '/' + third)).json?.command?.state}`);
  await waitUntil(async () => (await page.locator('tbody tr').count()) === 2, 15000);
  const cleared = await clickAwait(page.locator('button', { hasText: '清空队列' }), /已清空/);
  await waitUntil(async () => (await queueState()).length === 0, 8000);
  check('Q4 界面「清空队列」(带作用域 target,确认弹窗)→ 服务端该目标队列清空', (await queueState()).length === 0, cleared);
  const statesAfterClear = await Promise.all(qids.slice(0, 2).map(async (id) => (await api(P.commands + '/' + id)).json?.command?.state));
  check('Q4b 被清空的指令在服务端离开 queued 态(逐条原子取消)', statesAfterClear.every((s) => s && s !== 'queued'), JSON.stringify(statesAfterClear));
  await waitUntil(async () => /无排队指令/.test(await text()), 15000);
  const clears = (await api(P.queueClears + '?target=' + DEV)).json;
  check('Q5 清队记录可按 target 读回:clearedCount=2', (clears?.count ?? 0) >= 1 && clears.clears.some((c) => c.clearedCount === 2), JSON.stringify(clears).slice(0, 200));
  await waitUntil(async () => /clearedCount/.test(await text()), 15000);
  check('Q5b 队列页的清队记录面板显示该记录', /clearedCount/.test(await text()));
  await shot('03-queue-cleared');

  // ==================================================================================================
  // C. callbacks: bind / probe / update / delete against the in-process loopback receiver
  // ==================================================================================================
  await go(ROUTES.Callbacks);
  const form = page.locator('.panel', { has: page.locator('.panel-title', { hasText: '投递目标绑定' }) });
  const robot = 'e2e-robot';
  await form.locator('input[placeholder="robotId"]').fill(robot);
  await form.locator('input[placeholder^="http://127.0.0.1:9000"]').fill(CB + '/cb');
  const cbList = async () => (await api(P.callbacks)).json?.callbacks ?? [];
  const boundToast = await clickAwait(form.locator('button', { hasText: '新增绑定' }), /回调绑定已新增|回调绑定已更新/);
  await waitUntil(async () => (await cbList()).some((b) => b.robotId === robot && b.callbackUrl === CB + '/cb'), 8000);
  check('C1 界面「新增绑定」{robotId,type,callBackUrl} → 服务端回调绑定落库(此前请求体不符必 400)', /已新增/.test(boundToast) && (await cbList()).some((b) => b.robotId === robot && b.type === 1 && b.callbackUrl === CB + '/cb'), boundToast + ' || ' + JSON.stringify(await cbList()).slice(0, 200));
  check('C1b 服务端在绑定前探测了目标(GET,接收器收到)', cbHits.some((h) => h.method === 'GET' && h.url === '/cb'), JSON.stringify(cbHits).slice(0, 120));
  await waitUntil(async () => (await rowFor(robot).count()) > 0, 10000);
  check('C1c 已绑定表格列出该绑定', (await rowFor(robot).count()) > 0);
  const probeToast = await clickAwait(form.locator('button', { hasText: '发探测' }), /探测通过|探测未通过|探测失败/);
  await waitUntil(async () => /"reachable":\s*true/.test(await text()), 8000);
  check('C2 界面「发探测」(带 {callBackUrl})→ 服务端判定目标可绑定(此前无请求体必 400)', /探测通过/.test(probeToast) && /"reachable":\s*true/.test(await text()), probeToast);
  await rowFor(robot).locator('button', { hasText: '载入修改' }).click();
  await form.locator('input[placeholder^="http://127.0.0.1:9000"]').fill(CB + '/cb2');
  const updToast = await clickAwait(form.locator('button', { hasText: '更新绑定' }), /回调绑定已更新|回调绑定已新增/);
  await waitUntil(async () => (await cbList()).some((b) => b.robotId === robot && b.callbackUrl === CB + '/cb2'), 8000);
  check('C3 界面「更新绑定」(PUT,仅更新已存在)→ 服务端 URL 改为 /cb2', /已更新/.test(updToast) && (await cbList()).some((b) => b.robotId === robot && b.callbackUrl === CB + '/cb2'), updToast + ' || ' + JSON.stringify((await cbList()).filter((b) => b.robotId === robot)).slice(0, 160));
  // negative path: a dead port must be refused by the server probe, and the page must show the server's reason
  await form.locator('input[placeholder^="http://127.0.0.1:9000"]').fill('http://127.0.0.1:1/dead');
  const negToast = await clickAwait(form.locator('button', { hasText: '更新绑定' }), /探测|未通过|400|PROBE/);
  check('C4 探测不过的地址被服务端拒绝(PROBE_FAILED),界面显示原因且不改库', /PROBE_FAILED|探测|未通过/.test(negToast) && (await cbList()).some((b) => b.robotId === robot && b.callbackUrl === CB + '/cb2'), negToast);
  await shot('04-callbacks');
  await clickAwait(rowFor(robot).locator('button', { hasText: '删除' }), /已删除/);
  check('C5 界面「删除」(?robotId=&type=)→ 服务端绑定消失', !(await cbList()).some((b) => b.robotId === robot), JSON.stringify(await cbList()).slice(0, 120));

  // ==================================================================================================
  // R. cron: preview (expr) / create (target + type) / disable / enable / delete
  // ==================================================================================================
  await go(ROUTES.Cron);
  const wb = page.locator('.panel', { has: page.locator('.panel-title', { hasText: '表达式工作台' }) });
  // Fresh document load (hash navigation keeps the module cache alive). The default must be an entry of the server
  // catalog and the same one every time: it used to be 102, which the admin catalog does not even list, so the dropdown
  // showed its first entry (201 停止任务回首页) while the form would have submitted 102.
  const catTypes = new Set(((await api(B + '/catalog')).json?.commands ?? []).map((c) => c.type));
  await page.goto('about:blank');
  await go(ROUTES.Cron);
  const freshType = Number(await wb.locator('select').inputValue());
  check('R0 整页首次加载时工作台默认指令在服务端目录内且固定(513 查询设备资源;下拉显示即提交值)', catTypes.has(freshType) && freshType === 513, 'select=' + freshType + ' inCatalog=' + catTypes.has(freshType));
  await wb.locator('input').nth(2).fill(DEV);
  await wb.locator('button', { hasText: '预览触发' }).click();
  await waitUntil(async () => /"cronExpr":\s*"0 9 \* \* 1-5"/.test(await text()), 10000);
  const previewBlock = await wb.locator('pre.codeblock').innerText();
  check('R1 界面「预览触发」(?expr=)→ 服务端返回 5 次触发时刻(此前传 cronExpr 必 400)', /"count":\s*5/.test(previewBlock) && (previewBlock.match(/"previewUtc"/) || []).length === 1, previewBlock.replace(/\n/g, ' ').slice(0, 160));
  const jobsBefore = ((await api(P.cronJobs)).json?.jobs ?? []).length;
  const createToast = await clickAwait(wb.locator('button', { hasText: '创建任务' }), /已创建/);
  const job = await waitUntil(async () => ((await api(P.cronJobs)).json?.jobs ?? []).find((j) => j.target === DEV), 8000);
  const pickedType = Number(await wb.locator('select').inputValue());
  check('R2 界面「创建任务」(name/target/type/params/cronExpr/timezone)→ 服务端建立任务(此前缺 target 且带未定义字段必 400)', !!job && job.type === pickedType && /已创建/.test(createToast) && ((await api(P.cronJobs)).json?.jobs?.length ?? 0) === jobsBefore + 1, createToast + ' || ' + JSON.stringify(job || {}).slice(0, 200));
  await waitUntil(async () => (await rowFor(job.name).count()) > 0, 12000);
  check('R2b 任务表格列出该任务(名称/表达式/目标)', (await rowFor(job.name).innerText()).includes('0 9 * * 1-5'));
  await shot('05-cron');
  await clickAwait(rowFor(job.name).locator('button', { hasText: '停用' }), /已停用/);
  await waitUntil(async () => ((await api(P.cronJobs)).json?.jobs?.find((j) => j.jobId === job.jobId)?.enabled) === false, 8000);
  check('R3 界面「停用」→ 服务端任务 enabled=false', ((await api(P.cronJobs)).json?.jobs?.find((j) => j.jobId === job.jobId)?.enabled) === false);
  await waitUntil(async () => (await rowFor(job.name).locator('button', { hasText: '启用' }).count()) > 0, 12000);
  await clickAwait(rowFor(job.name).locator('button', { hasText: '启用' }), /已启用/);
  await waitUntil(async () => ((await api(P.cronJobs)).json?.jobs?.find((j) => j.jobId === job.jobId)?.enabled) === true, 8000);
  check('R4 界面「启用」→ 服务端任务 enabled=true', ((await api(P.cronJobs)).json?.jobs?.find((j) => j.jobId === job.jobId)?.enabled) === true);
  await clickAwait(rowFor(job.name).locator('button', { hasText: '删除' }), /已删除/);
  const gone = await api(P.cronJobs + '/' + job.jobId, 'DELETE');
  check('R5 界面「删除」→ 服务端任务不存在(再删返回 404)', gone.status === 404, `status=${gone.status}`);
  await waitUntil(async () => (await rowFor(job.name).count()) === 0, 12000);

  // ==================================================================================================
  // B. batches: created through the API, submitted and cancelled in the UI
  // ==================================================================================================
  const batchRes = await api(P.batches, 'POST', { note: 'E2E 离线批次', rows: [{ childKey: 'r1', target: DEV, type: 102, params: { type: 102 } }] });
  const batchId = batchRes.json?.batchId;
  check('B0 经接口建一个 1 行批次(open)', (batchRes.status === 201 || batchRes.status === 200) && !!batchId, `status=${batchRes.status} ${batchRes.text.slice(0, 120)}`);
  await go(ROUTES.Batches);
  await waitUntil(async () => (await rowFor(batchId).count()) > 0, 12000);
  const brow = await rowFor(batchId).innerText();
  check('B1 批次表格显示名称(note)、状态(open=待提交)、行数与操作按钮(此前按钮按 draft 渲染永不出现)', /E2E 离线批次/.test(brow) && /待提交/.test(brow) && (await rowFor(batchId).locator('button', { hasText: '提交' }).count()) === 1, brow.replace(/\n/g, ' | ').slice(0, 160));
  await shot('06-batches-open');
  await clickAwait(rowFor(batchId).locator('button', { hasText: '提交' }), /已提交/);
  const batchAfterSubmit = await waitUntil(async () => { const l = ((await api(P.batches)).json?.batches ?? []).find((b) => b.batchId === batchId); return l?.status === 'submitted' ? l : ''; }, 8000);
  const rowCmd = (await api(P.batches + '/' + batchId)).json?.rows?.[0];
  check('B2 界面「提交」→ 服务端批次转 submitted,行指令入队', !!batchAfterSubmit && rowCmd?.commandId && (await api(P.commands + '/' + rowCmd.commandId)).json?.command?.state === 'queued', JSON.stringify(batchAfterSubmit || {}) + ' row=' + JSON.stringify(rowCmd || {}).slice(0, 120));
  await waitUntil(async () => /已提交/.test(await rowFor(batchId).innerText()) && (await rowFor(batchId).locator('button', { hasText: '提交' }).count()) === 0, 12000);
  check('B2b 批次表格显示「已提交」且不再提供提交按钮', /已提交/.test(await rowFor(batchId).innerText()));
  await clickAwait(rowFor(batchId).locator('button', { hasText: '取消' }), /已取消/);
  const rowAfterCancel = await waitUntil(async () => { const c = (await api(P.commands + '/' + rowCmd.commandId)).json?.command?.state; return c && c !== 'queued' ? c : ''; }, 8000);
  check('B3 界面「取消」(submitted 态仍可取消)→ 排队中的行指令被取消', !!rowAfterCancel, 'state=' + rowAfterCancel);
  await shot('07-batches-submitted');

  // ==================================================================================================
  // L. logs: edge / transition columns, audit subject column, authenticated export
  // ==================================================================================================
  await go(ROUTES.Logs);
  await waitUntil(async () => (await page.locator('tbody tr').count()) > 0, 15000);
  const edgeCells = await page.locator('tbody tr td:nth-child(5)').allInnerTexts();
  const moveCells = await page.locator('tbody tr td:nth-child(6)').allInnerTexts();
  check('L1 执行轨迹「边沿」列显示真实边沿名(E01…;此前显示「—」)', edgeCells.length > 0 && edgeCells.filter((c) => /^E\d+/.test(c.trim())).length >= Math.min(3, edgeCells.length), JSON.stringify(edgeCells.slice(0, 5)));
  check('L2 「状态迁移」列显示 from → to(两段都非空)', moveCells.filter((c) => /.+→.+/.test(c) && !/—\s*→|→\s*—/.test(c)).length >= Math.min(3, moveCells.length), JSON.stringify(moveCells.slice(0, 5)));
  await shot('08-logs-exec');
  await page.locator('button', { hasText: '系统审计台账' }).click();
  await waitUntil(async () => (await page.locator('tbody tr').count()) > 0, 15000);
  const subjCells = await page.locator('tbody tr td:nth-child(3)').allInnerTexts();
  check('L3 审计「操作者 / 对象」列显示 subject(此前读 actor 恒「—」)', subjCells.filter((c) => c.trim() && c.trim() !== '—').length >= Math.min(3, subjCells.length), JSON.stringify(subjCells.slice(0, 6)));
  const dlP = page.waitForEvent('download', { timeout: 15000 });
  await page.locator('button', { hasText: '导出 jsonl' }).click();
  const dl = await dlP;
  const jsonl = fs.readFileSync(await dl.path(), 'utf8');
  const firstLine = JSON.parse(jsonl.split('\n')[0]);
  check('L4 界面「导出 jsonl」下载成功且带鉴权(此前 <a href> 无令牌恒 401):首行含 id/kind/subject/detail/atMs', jsonl.length > 20 && ['id', 'kind', 'subject', 'detail', 'atMs'].every((k) => k in firstLine), `suggested=${dl.suggestedFilename()} bytes=${jsonl.length} lines=${jsonl.split('\n').filter(Boolean).length}`);
  fs.writeFileSync(path.join(OUT, 'audit-export.jsonl'), jsonl);
  const dlP2 = page.waitForEvent('download', { timeout: 15000 });
  await page.locator('button', { hasText: '导出 csv' }).click();
  const dl2 = await dlP2;
  const csv = fs.readFileSync(await dl2.path(), 'utf8');
  check('L5 界面「导出 csv」下载成功:表头 id,kind,subject,detail,atMs 且至少一行数据', csv.startsWith('id,kind,subject,detail,atMs\n') && csv.split('\n').filter(Boolean).length >= 2, csv.slice(0, 120).replace(/\n/g, ' ⏎ '));
  fs.writeFileSync(path.join(OUT, 'audit-export.csv'), csv);
  await shot('09-logs-audit');

  // ==================================================================================================
  // S. settings: guard round trip (three fields only), token rotation shows the new token, breaker reset
  // ==================================================================================================
  await go(ROUTES.Settings);
  const guardPanel = page.locator('.panel', { has: page.locator('.panel-title', { hasText: 'guard 限流策略' }) });
  await waitUntil(async () => /l1MaxPerTx/.test(await guardPanel.locator('textarea').inputValue()), 12000);
  const draft0 = JSON.parse(await guardPanel.locator('textarea').inputValue());
  const orig = await api(P.settings);
  const origGuard = orig.json?.guard ?? {};
  check('S1 guard 编辑框只含可编辑三字段(不含服务端维护的 source/configState;此前整对象回传必 400)', JSON.stringify(Object.keys(draft0).sort()) === JSON.stringify(['l1MaxPerTx', 'l1WindowSeconds', 'whitelistDefaultDeny']) && draft0.l1MaxPerTx === origGuard.l1MaxPerTx, JSON.stringify(draft0) + ' server=' + JSON.stringify(origGuard));
  const next = origGuard.l1MaxPerTx === 11 ? 12 : 11;
  await guardPanel.locator('textarea').fill(JSON.stringify({ ...draft0, l1MaxPerTx: next }, null, 2));
  const gToast = await clickAwait(guardPanel.locator('button', { hasText: '保存 guard' }), /guard 策略已更新|必|400/);
  await waitUntil(async () => (await api(P.settings)).json?.guard?.l1MaxPerTx === next, 8000);
  const guardAfter = (await api(P.settings)).json?.guard ?? {};
  check('S2 界面「保存 guard」→ 服务端 l1MaxPerTx 生效且来源为 persisted', /已更新/.test(gToast) && guardAfter.l1MaxPerTx === next && guardAfter.source === 'persisted', gToast + ' || ' + JSON.stringify(guardAfter));
  await waitUntil(async () => JSON.parse(await guardPanel.locator('textarea').inputValue()).l1MaxPerTx === next, 12000);
  await guardPanel.locator('textarea').fill(JSON.stringify({ l1WindowSeconds: guardAfter.l1WindowSeconds, l1MaxPerTx: origGuard.l1MaxPerTx, whitelistDefaultDeny: guardAfter.whitelistDefaultDeny }, null, 2));
  await clickAwait(guardPanel.locator('button', { hasText: '保存 guard' }), /guard 策略已更新/);
  await waitUntil(async () => (await api(P.settings)).json?.guard?.l1MaxPerTx === origGuard.l1MaxPerTx, 8000);
  check('S2b 恢复原值(不把测试值留在库里)', (await api(P.settings)).json?.guard?.l1MaxPerTx === origGuard.l1MaxPerTx);
  const tokPanel = page.locator('.panel', { has: page.locator('.panel-title', { hasText: 'API 令牌' }) });
  await tokPanel.locator('input.fb-input').fill('abc123');
  check('S3 令牌轮换:不足 8 位 hex 的前缀不可点(服务端要求 8..64 位)', await tokPanel.locator('button', { hasText: '轮换' }).isDisabled());
  const issued = await api(B + '/robots/' + robot + '/openapi-tokens', 'POST', {});
  check('S4 经接口签发一枚 robot 令牌(供轮换;admin/approver 令牌不得经此轮换)', issued.status === 200 || issued.status === 201, `status=${issued.status}`);
  const tokRow = await waitUntil(async () => ((await api(P.tokens)).json?.tokens ?? []).find((t) => t.robotId === robot && t.status === 'active'), 8000);
  await tokPanel.locator('input.fb-input').fill(tokRow.hashPrefix8);
  await tokPanel.locator('button', { hasText: '轮换' }).click();
  await page.waitForSelector('[data-testid="rotated-token"]', { timeout: 12000 });
  const shown = (await page.locator('[data-testid="rotated-token"]').innerText()).trim();
  const afterRot = (await api(P.tokens)).json?.tokens ?? [];
  check('S5 界面轮换后当场显示新令牌原文(仅此一次;此前响应被丢弃 → 新令牌丢失),旧前缀不再有效', /^[0-9a-f]{64}$/.test(shown) && afterRot.some((t) => t.rotatedFrom === tokRow.hashPrefix8 && t.status === 'active') && !afterRot.some((t) => t.hashPrefix8 === tokRow.hashPrefix8 && t.valid === true), `shown=${shown.slice(0, 8)}… rows=${JSON.stringify(afterRot.filter((t) => t.robotId === robot).map((t) => [t.hashPrefix8, t.status, t.valid, t.rotatedFrom]))}`);
  await shot('10-settings-rotated');
  const br = await clickAwait(page.locator('.panel', { has: page.locator('.panel-title', { hasText: '熔断器' }) }).locator('button', { hasText: '人工复位' }), /熔断已人工复位/);
  check('S6 界面「人工复位」熔断器 → 服务端确认', /熔断已人工复位/.test(br), br);

  // ==================================================================================================
  // N. 通讯加密开关(FR-43):PUT /settings/encryption {enabled} — persisted admin_settings comm_encryption_enabled + audit
  //    admin_settings_encryption (encryption_required=1|0); GET /settings projects it as encryption.{enabled,enforced}.
  //    Semantics (gateway/encryption_policy.go enforceEncryption, read per hello and per business frame): when required,
  //    a session must declare v2 AES-GCM capability (encryptTypeMax>=2) or hello is refused, and every business frame must
  //    be encryptType=2 or the session is closed with "encryption policy unavailable or unmet"; when off, capability
  //    negotiation stays. It does NOT touch callback delivery (HTTP + HMAC/TLS, unrelated path).
  //    Proven by: server read-back + audit, AND real v2 WebSocket sessions opened from this script against a probe
  //    device paired with real ed25519/x25519 keys (same frame formulas as test/e2e/run_cross_e2e.py). Restored to off.
  // ==================================================================================================
  const encPanel = page.locator('.panel', { has: page.locator('.panel-title', { hasText: '通讯加密' }) });
  const encryptionOf = async () => (await api(P.settings)).json?.encryption ?? {};
  const encAudit = async () => (await api(P.auditLogs + '?kind=admin_settings_encryption')).json?.entries ?? [];
  const enc0 = await encryptionOf();
  check('N0 基线:服务端加密开关为关(生产默认),设置页「通讯加密」块显示同值,且尚无加密审计行',
    enc0.enabled === false && enc0.enforced === false && /"enabled": false/.test(await encPanel.locator('pre').innerText()) && (await encAudit()).length === 0, JSON.stringify(enc0));
  const ed = generateKeyPairSync('ed25519'), x = generateKeyPairSync('x25519');
  const ENC = 'e2e-enc-' + Date.now().toString(36);
  const encCode = (await api(P.pairingCodes, 'POST', {})).json?.pairingCode;
  const encPair = await pair({ pairingCode: encCode, deviceId: ENC, deviceName: 'E2E 加密探针', ed25519PublicKey: rawPublicHex(ed.publicKey), x25519EphemeralPublicKey: rawPublicHex(x.publicKey) });
  const encToken = encPair.json?.deviceToken, encTokenVersion = encPair.json?.tokenVersion;
  const newSession = async () => (await fetch(BASE + '/api/v2/device-sessions', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ deviceId: ENC }) })).json();
  check('N0b 经公开配对接口为加密探针配对设备(真实 ed25519/x25519 公钥;201,deviceToken 64 hex,tokenVersion=1),可建 v2 会话',
    encPair.status === 201 && /^[0-9a-f]{64}$/.test(encToken || '') && encTokenVersion === 1 && /^\/api\/v2\/device-sessions\//.test((await newSession()).wsPath || ''), `status=${encPair.status} token=${String(encToken).slice(0, 6)}…`);
  const probeOff1 = await v2Probe(ENC, encToken, (await newSession()).wsPath, 0, false, encTokenVersion);
  check('N1 开关关:不声明 AES-GCM 能力(encryptTypeMax=0)的会话 hello 被接受(hello_ack;能力协商保留)', probeOff1.helloAck === true && !probeOff1.timeout, JSON.stringify(probeOff1));
  const onToast = await clickAwait(encPanel.locator('button', { hasText: /^开启$/ }), /已请求开启加密|HTTP_|SETTINGS|HTTP \d/);
  const encOn = await waitUntil(async () => { const e = await encryptionOf(); return e.enabled === true ? e : ''; }, 8000);
  const aOn = (await encAudit())[0];
  check('N2 真点「开启」→ 服务端 GET /settings encryption.enabled=enforced=true;审计 admin_settings_encryption 最新一行 detail=encryption_required=1',
    /已请求开启加密/.test(onToast) && encOn?.enabled === true && encOn?.enforced === true && aOn?.detail === 'encryption_required=1', `${onToast} || ${JSON.stringify(encOn || {})} audit=${JSON.stringify(aOn ?? {})}`);
  // waitUntil 超时只返回 false、不抛——此前恒传 true 是永真断言（2026-11-28 独立审计）。
  const encShown = await waitUntil(async () => /"enabled": true/.test(await encPanel.locator('pre').innerText()) && /"enforced": true/.test(await encPanel.locator('pre').innerText()), 12000);
  check('N2b 设置页「通讯加密」块随刷新显示 enabled=true / enforced=true', encShown === true, (await encPanel.locator('pre').innerText().catch(() => '')).slice(0, 200));
  await shot('10b-encryption-on');
  const probeOn0 = await v2Probe(ENC, encToken, (await newSession()).wsPath, 0, false, encTokenVersion);
  check('N3 开关开:无 AES-GCM 能力的会话在 hello 即被拒(关闭码 4400 + 原因「encryption policy unavailable or unmet」,无 hello_ack)——网关真的按开关要求 v2 AES-GCM 能力',
    !probeOn0.helloAck && probeOn0.close?.code === 4400 && probeOn0.close.reason === POLICY_REASON, JSON.stringify(probeOn0));
  const probeOn1 = await v2Probe(ENC, encToken, (await newSession()).wsPath, 2, true, encTokenVersion);
  check('N4 开关开:声明 encryptTypeMax=2 的会话 hello_ack 正常,但随后的明文业务帧(HMAC 有效、其它校验全过)被拒(4400 同原因)——「拒绝明文业务帧」',
    probeOn1.helloAck === true && probeOn1.close?.code === 4400 && probeOn1.close.reason === POLICY_REASON, JSON.stringify(probeOn1));
  const offToast = await clickAwait(encPanel.locator('button', { hasText: /^关闭$/ }), /已请求关闭加密|HTTP_|SETTINGS|HTTP \d/); // confirm() accepted by the dialog handler
  const encOff = await waitUntil(async () => { const e = await encryptionOf(); return e.enabled === false ? e : ''; }, 8000);
  const aOff = (await encAudit())[0];
  check('N5 真点「关闭」(确认弹窗)→ 服务端 encryption.enabled=false(恢复原值)且审计最新一行 encryption_required=0',
    /已请求关闭加密/.test(offToast) && encOff?.enabled === false && encOff?.enforced === false && aOff?.detail === 'encryption_required=0', `${offToast} || ${JSON.stringify(encOff || {})} audit=${JSON.stringify(aOff ?? {})}`);
  const probeOff2 = await v2Probe(ENC, encToken, (await newSession()).wsPath, 0, false, encTokenVersion);
  check('N6 切回后:无 AES-GCM 能力的会话 hello 再次被接受(hello_ack)——开关可逆,不把测试值留在库里', probeOff2.helloAck === true && encOff?.enabled === false, JSON.stringify(probeOff2));

  // ==================================================================================================
  // F. SR-11 外链资源域名白名单(R15-FILE-DOMAIN):此前只有表、没有管理面——生产上带 fileUrl 的指令全拒且无法放行。
  //    设置页「外链资源域名白名单」块:逐行输入 → 真点「保存白名单」= PUT /settings/file-domains 整体替换(幂等)
  //    → 服务端 GET 读回 + 审计 file_domain_allowlist;删一行再保存(确认弹窗)→ 读回;非法域名(含 https://)界面
  //    即时标红并禁用保存,直接 PUT 证明服务端自己的 400 零写入;最后经接口提交带 fileUrl 的 218:登记时入队、
  //    清空后 403 FILE_DOMAIN_NOT_ALLOWED——证明门真的随这张表放行/拒收。结束时白名单为空(还原)。
  // ==================================================================================================
  const FD = P.fileDomains;
  const fdGet = async () => (await api(FD)).json ?? {};
  const fdAudit = async () => (await api(P.auditLogs + '?kind=file_domain_allowlist')).json?.entries ?? [];
  const fdSubmit = (fileUrl) => api(P.commands, 'POST', { target: DEV, type: 218, params: { type: 218, objectName: 'e2e.pdf', fileUrl, fileType: 'pdf' } });
  await go(ROUTES.Settings);
  const fdPanel = page.locator('[data-testid="file-domains-panel"]');
  await waitUntil(async () => /\/64/.test(await fdPanel.locator('[data-testid="file-domains-count"]').innerText()), 12000);
  const fd0 = await fdGet();
  const fdAudit0 = (await fdAudit()).length;
  check('F0 基线:服务端 GET /settings/file-domains 可读且为空数组,设置页块计数与服务端一致',
    Array.isArray(fd0.domains) && new RegExp(`^${fd0.domains.length}/64$`).test(await fdPanel.locator('[data-testid="file-domains-count"]').innerText()), JSON.stringify(fd0));
  const D1 = 'e2e-cdn.example.com', D2 = 'e2e-static.example.net';
  // 大写 + 首尾空白:界面逐行 trim/小写后提交(服务端保持严格,只收小写)。
  await fdPanel.locator('[data-testid="file-domains-text"]').fill(`${D2}\n  ${D1.toUpperCase()}  \n\n`);
  const fdToast1 = await clickAwait(fdPanel.locator('[data-testid="file-domains-save"]'), /白名单已保存|白名单无变化|未保存|HTTP/);
  const fd1 = await waitUntil(async () => { const x = await fdGet(); return (x.domains ?? []).length === 2 ? x : ''; }, 8000);
  const fdDomains1 = (fd1.domains ?? []).map((d) => d.domain);
  // 界面表格随 refresh() 异步重绘:等到 2 行且含该域名再断言(此前紧跟服务端读回就数行 → 竞态)。
  const fdUi1 = await waitUntil(async () => (await fdPanel.locator('[data-testid="file-domains-table"] tbody tr').count()) === 2 && /e2e-cdn\.example\.com/.test(await fdPanel.locator('[data-testid="file-domains-table"]').innerText()), 12000);
  check('F1 填两行域名 → 真点「保存白名单」→ 服务端 GET 读回恰为两域名(按域名排序、已小写、addedBy=admin、addedAtMs>0),界面表格列出',
    /白名单已保存\(新增 2,移除 0\)/.test(fdToast1) && fdDomains1.join() === [D1, D2].sort().join() && fd1.domains.every((d) => d.addedBy === 'admin' && d.addedAtMs > 0) && fdUi1 === true,
    fdToast1 + ' || ' + JSON.stringify(fd1) + (fdUi1 ? '' : ' || 表格未跟上 rows=' + (await fdPanel.locator('[data-testid="file-domains-table"] tbody tr').count())));
  const fdA1 = await fdAudit();
  const fdA1d = fdA1[0] ? JSON.parse(fdA1[0].detail) : null;
  check('F1b 审计 file_domain_allowlist 落一行(subject=domains;detail 含 added 两域名/removed 空/actor=admin/管理令牌派生 by)',
    fdA1.length === fdAudit0 + 1 && fdA1[0].subject === 'domains' && (fdA1d.added ?? []).length === 2 && (fdA1d.removed ?? []).length === 0 && fdA1d.actor === 'admin' && /^admin-token:[0-9a-f]{16}/.test(fdA1d.by ?? ''), JSON.stringify(fdA1[0] ?? {}));
  await shot('10c-file-domains');
  // 删一行再保存:有移除 → confirm()(脚本 dialog 处理器一律接受)。
  await waitUntil(async () => (await fdPanel.locator('[data-testid="file-domains-text"]').inputValue()).split('\n').filter(Boolean).length === 2, 12000);
  await fdPanel.locator('[data-testid="file-domains-text"]').fill(`${D1}\n`);
  const fdToast2 = await clickAwait(fdPanel.locator('[data-testid="file-domains-save"]'), /白名单已保存|白名单无变化|未保存|HTTP/);
  const fd2 = await waitUntil(async () => { const x = await fdGet(); return (x.domains ?? []).length === 1 ? x : ''; }, 8000);
  const fdA2d = JSON.parse(((await fdAudit())[0] ?? {}).detail ?? '{}');
  const fdUi2 = await waitUntil(async () => (await fdPanel.locator('[data-testid="file-domains-table"] tbody tr').count()) === 1, 12000);
  check('F2 删一行再保存(确认弹窗)→ 服务端读回只剩该域名;界面表格 1 行;审计 removed=[被删域名]',
    /白名单已保存\(新增 0,移除 1\)/.test(fdToast2) && fd2.domains[0].domain === D1 && fdUi2 === true && (fdA2d.removed ?? []).join() === D2, fdToast2 + ' || ' + JSON.stringify(fd2) + ' audit=' + JSON.stringify(fdA2d));
  // 非法域名(含 https://):界面即时标红、保存禁用(不发请求);绕过界面直接 PUT → 服务端 400 且零写入。
  await fdPanel.locator('[data-testid="file-domains-text"]').fill(`${D1}\nhttps://bad.example.com/x.pdf`);
  const fdErr = await fdPanel.locator('[data-testid="file-domains-errors"]').innerText();
  check('F3 非法域名(含 https://):界面标出第 2 行原因并禁用「保存白名单」,服务端列表不变',
    /第 2 行「https:\/\/bad\.example\.com\/x\.pdf」/.test(fdErr) && /小写域名/.test(fdErr) && await fdPanel.locator('[data-testid="file-domains-save"]').isDisabled() && (await fdGet()).domains.length === 1, fdErr.slice(0, 160));
  const fdBad = await api(FD, 'PUT', { domains: [D1, 'https://bad.example.com/x.pdf'] });
  check('F3b 绕过界面直接 PUT 非法域名 → 服务端 400 INVALID_FILE_DOMAIN 且零写入(列表不变、无新审计)',
    fdBad.status === 400 && fdBad.json?.error === 'INVALID_FILE_DOMAIN' && (await fdGet()).domains.length === 1 && (await fdAudit()).length === fdAudit0 + 2, `${fdBad.status} ${fdBad.text.slice(0, 120)}`);
  await fdPanel.locator('[data-testid="file-domains-reset"]').click();
  // 门随表放行/拒收:经接口提交带 fileUrl 的 218(同一条 scheduler.Submit 管线)。
  const fdPass = await fdSubmit(`https://${D1}/e2e.pdf`);
  check('F4 域名在表:经接口提交带该 fileUrl 的 218 → 201 queued(门按表放行,不是假阳性)',
    fdPass.status === 201 && fdPass.json?.state === 'queued', `${fdPass.status} ${fdPass.text.slice(0, 120)}`);
  await fdPanel.locator('[data-testid="file-domains-text"]').fill('');
  const fdToast3 = await clickAwait(fdPanel.locator('[data-testid="file-domains-save"]'), /白名单已保存|白名单无变化|未保存|HTTP/);
  const fd3 = await waitUntil(async () => { const x = await fdGet(); return (x.domains ?? []).length === 0 ? x : ''; }, 8000);
  const fdUi3 = await waitUntil(async () => /尚未登记任何域名/.test(await fdPanel.locator('[data-testid="file-domains-table"]').innerText()), 12000);
  const fdDeny = await fdSubmit(`https://${D1}/e2e-2.pdf`);
  check('F5 清空(空文本框保存,确认弹窗)→ 服务端读回 [],界面回空态;再提交同域 fileUrl → 403 FILE_DOMAIN_NOT_ALLOWED(表空即全拒;白名单还原为空)',
    /白名单已保存\(新增 0,移除 1\)/.test(fdToast3) && fd3.domains.length === 0 && fdUi3 === true && fdDeny.status === 403 && fdDeny.json?.error === 'FILE_DOMAIN_NOT_ALLOWED', fdToast3 + ' || ' + `${fdDeny.status} ${fdDeny.text.slice(0, 120)}`);

  // ==================================================================================================
  // A. approvals: the approver must see which command is being approved; reject path through the UI
  // ==================================================================================================
  const l2 = await api(P.commands, 'POST', { target: DEV, type: 219, params: { type: 219, groupName: 'e2e-演练群' } });
  const aid = l2.json?.approvalId;
  check('A0 经接口提交一条 L2(解散群,离线设备)→ 202 待审批', l2.status === 202 && !!aid, `status=${l2.status} ${l2.text.slice(0, 120)}`);
  await go(ROUTES.Approvals);
  await rowFor(aid.slice(0, 10)).waitFor({ timeout: 15000 });
  const arow = await rowFor(aid.slice(0, 10)).innerText();
  check('A1 待决表显示在批的指令(类型名 + 编号 + 目标;此前读不存在的 command 对象恒「—」)', /解散群/.test(arow) && /219/.test(arow) && new RegExp(DEV.slice(0, 10)).test(arow), arow.replace(/\n/g, ' | ').slice(0, 200));
  await shot('11-approvals-pending');
  await clickAwait(rowFor(aid.slice(0, 10)).locator('button', { hasText: '驳回' }), /已驳回/);
  const rejected = ((await api(P.approvals + '?status=rejected')).json?.approvals ?? []).find((a) => a.approvalId === aid);
  check('A2 界面「驳回」(理由经 prompt 填写)→ 服务端审批为 rejected 且理由入档', rejected?.status === 'rejected' && /E2E 驳回/.test(rejected?.reason ?? ''), JSON.stringify(rejected || {}).slice(0, 200));
  await waitUntil(async () => { const tables = page.locator('table'); const n = await tables.count(); return n > 1 && (await tables.last().locator('tr', { hasText: aid.slice(0, 10) }).count()) > 0 && (await tables.first().locator('tr', { hasText: aid.slice(0, 10) }).count()) === 0; }, 30000);
  check('A2b 该审批离开待决表并进入「决议历史」(显示指令与驳回)', /解散群/.test(await page.locator('table').last().locator('tr', { hasText: aid.slice(0, 10) }).innerText()));
  await shot('12-approvals-rejected');

  // ==================================================================================================
  // K. console-direct catalog types 102/301/302/305/306/307 (2026-11-28): they were executable on the device and accepted by the
  //    server, but the admin catalog did not list them, so the send panel could not even pick them. For each type: pick it in the
  //    dropdown (a real <select> change pre-fills the catalog example), type the params, uncheck dry-run, click 提交, then read the
  //    server back. L0 types must land as queued commands of the right type with the typed payload; 305 (deliberately unregistered →
  //    L2 fail-closed) must land as a pending approval with NO command, and is rejected in the UI (L2 is never approved here).
  //    Negative path: 305 without originalContent is refused by the server at submit time (fail-fast added with the catalog entries).
  // ==================================================================================================
  const cat6 = [102, 301, 302, 305, 306, 307];
  const catalog6 = (await api(B + '/catalog')).json?.commands ?? [];
  const entry6 = (t) => catalog6.find((c) => c.type === t);
  check('K0 服务端目录含 6 个管理台直提型且分级=risk-levels.json 口径(102/301/302/306/307=L0,305=L2;此前仅 53 条发不出去)',
    cat6.every((t) => entry6(t)) && [102, 301, 302, 306, 307].every((t) => entry6(t)?.risk === 'L0') && entry6(305)?.risk === 'L2' && catalog6.length === 59,
    'len=' + catalog6.length + ' ' + cat6.map((t) => t + ':' + (entry6(t)?.risk ?? '—')).join(' '));
  const submitPanel = () => page.locator('.panel', { has: page.locator('.panel-title', { hasText: '下发指令' }) });
  const openSendPanel = async () => {
    await go(ROUTES.Commands);
    await waitUntil(async () => /服务端目录 \d+ 条/.test(await submitPanel().innerText()), 15000);
    await submitPanel().locator('input[placeholder="deviceId"]').fill(DEV);
    const dryBox = submitPanel().locator('input[type=checkbox]');
    if (await dryBox.isChecked()) await dryBox.uncheck(); // real click: the default is dry-run=true
    return !(await dryBox.isChecked());
  };
  check('K1 下发面板:取消 dry-run 勾选(真点)后为未勾选', await openSendPanel());
  const typeSelect = submitPanel().locator('select');
  const optionValues = await typeSelect.locator('option').evaluateAll((os) => os.map((o) => o.value));
  check('K2 下拉含 6 型(目录驱动;此前目录无此 6 型 → 下拉开不出)', cat6.every((t) => optionValues.includes(String(t))), optionValues.length + ' options');
  // Pick each type: the real <select> change must pre-fill the catalog example (what a user sees before editing).
  const prefills = {};
  for (const t of cat6) {
    await typeSelect.selectOption(String(t));
    prefills[t] = await submitPanel().locator('textarea').inputValue();
  }
  check('K3 真选中各型 → 参数框预填=目录 example(6 型逐条解析相等)', cat6.every((t) => { try { return JSON.stringify(JSON.parse(prefills[t])) === JSON.stringify(JSON.parse(entry6(t).example)); } catch { return false; } }),
    cat6.map((t) => t + '=' + prefills[t].replace(/\s+/g, '')).join(' '));
  await shot('12c-send-panel-305-prefill');
  const typed = { 102: { type: 102, errorCode: 1001, errorReason: 'E2E 控制台提示' }, 301: { type: 301 }, 302: { type: 302 }, 306: { type: 306, showMessageHistory: 'true' }, 307: { type: 307 } };
  const created = {};
  for (const t of [102, 301, 302, 306, 307]) {
    await typeSelect.selectOption(String(t));
    await submitPanel().locator('textarea').fill(JSON.stringify(typed[t], null, 2));
    const toast = await clickAwait(submitPanel().locator('button.btn-primary', { hasText: /^提交$/ }), /已提交/);
    let block = null; try { block = JSON.parse(await submitPanel().locator('pre.codeblock').innerText()); } catch {}
    const id = block?.commandId;
    const d = (await api(P.commands + '/' + id)).json?.command ?? {};
    let payloadOk = false; try { const pl = JSON.parse(d.payload); payloadOk = canon(pl) === canon(typed[t]); } catch {}
    created[t] = id;
    check(`K4 真选中 ${t} → 填参 → 真点提交 → 界面显示 queued → 服务端读回 type=${t}/state=queued/riskClass=L0/dryRun=false/载荷逐键一致`,
      /已提交/.test(toast) && block?.state === 'queued' && d.type === t && d.state === 'queued' && d.riskClass === 'L0' && d.dryRun === false && payloadOk,
      `id=${String(id).slice(0, 8)} toast=${toast} state=${d.state} risk=${d.riskClass} payload=${String(d.payload).slice(0, 90)}`);
  }
  const listByType = async (t) => (await api(P.commands + '?type=' + t + '&target=' + DEV + '&limit=50')).json?.commands ?? [];
  const ledgerOk = (await Promise.all([102, 301, 302, 306, 307].map(async (t) => (await listByType(t)).some((c) => c.commandId === created[t] && c.type === t && c.state === 'queued')))).every(Boolean);
  check('K4b 台账 ?type= 过滤逐型读回刚提交的指令(发送页 onDone 刷新的就是这条列表)', ledgerOk);
  await waitUntil(async () => (await rowFor(created[102].slice(0, 10)).count()) > 0, 15000);
  check('K4c 指令台账用目录中文名渲染 102 行(此前目录外类型显示「未知指令」)', (await rowFor(created[102].slice(0, 10)).innerText()).includes('控制台提示'), (await rowFor(created[102].slice(0, 10)).innerText()).replace(/\n/g, ' | ').slice(0, 160));
  await shot('12d-ledger-console-types');
  // 305: L2 → 202 awaiting_approval, pending approval row (type 305 / L2 / reason mentions 未登记), no command created.
  await typeSelect.selectOption('305');
  await submitPanel().locator('textarea').fill(JSON.stringify({ type: 305, originalContent: created[306] }, null, 2));
  const pendingBefore = ((await api(P.approvals + '?status=pending')).json?.approvals ?? []).length;
  const toast305 = await clickAwait(submitPanel().locator('button.btn-primary', { hasText: /^提交$/ }), /已提交/);
  let block305 = null; try { block305 = JSON.parse(await submitPanel().locator('pre.codeblock').innerText()); } catch {}
  const aid305 = block305?.approvalId;
  const row305 = ((await api(P.approvals + '?status=pending')).json?.approvals ?? []).find((a) => a.approvalId === aid305);
  const cmds305 = (await api(P.commands + '?type=305&limit=50')).json ?? {};
  check('K5 真选中 305 → 填 originalContent → 真点提交 → 服务端 202 awaiting_approval(审批行 type=305/risk=L2/reason 标「未登记」)且不产生指令',
    /已提交/.test(toast305) && block305?.state === 'awaiting_approval' && row305?.type === 305 && row305?.riskClass === 'L2' && row305?.status === 'pending' && /未登记/.test(row305?.reason ?? '') && (cmds305.total ?? 0) === 0,
    `state=${block305?.state} aid=${String(aid305).slice(0, 8)} row=${JSON.stringify(row305 ?? {}).slice(0, 160)} total=${cmds305.total}`);
  // Negative: a 305 without originalContent is refused at submit time; the page shows the server's reason; no approval is created.
  await submitPanel().locator('textarea').fill(JSON.stringify({ type: 305 }, null, 2));
  const neg305Toast = await clickAwait(submitPanel().locator('button.btn-primary', { hasText: /^提交$/ }), /必填校验失败|INVALID_PAYLOAD|originalContent/);
  const pendingAfterNeg = ((await api(P.approvals + '?status=pending')).json?.approvals ?? []).length;
  check('K6 界面提交 305 缺 originalContent → 服务端 400 INVALID_PAYLOAD,界面显示原因;服务端无新增审批行', /originalContent/.test(neg305Toast) && pendingAfterNeg === pendingBefore + 1, neg305Toast + ' pending=' + pendingBefore + '→' + pendingAfterNeg);
  await shot('12e-send-panel-305-rejected');
  // The approvals page lists the pending 305 with its catalog name; reject it in the UI (L2 is never approved in this E2E).
  await go(ROUTES.Approvals);
  await rowFor(aid305.slice(0, 10)).waitFor({ timeout: 15000 });
  const arow305 = await rowFor(aid305.slice(0, 10)).innerText();
  check('K7 审批页待决表列出该 305(目录名「移除待执行指令」+ 编号 + 目标)', /移除待执行指令/.test(arow305) && /305/.test(arow305) && new RegExp(DEV.slice(0, 10)).test(arow305), arow305.replace(/\n/g, ' | ').slice(0, 200));
  await shot('12f-approvals-305-pending');
  await clickAwait(rowFor(aid305.slice(0, 10)).locator('button', { hasText: '驳回' }), /已驳回/);
  const rej305 = ((await api(P.approvals + '?status=rejected')).json?.approvals ?? []).find((a) => a.approvalId === aid305);
  check('K8 界面「驳回」305(L2 只驳回) → 服务端 rejected 且理由入档', rej305?.status === 'rejected' && /E2E 驳回/.test(rej305?.reason ?? ''), JSON.stringify(rej305 ?? {}).slice(0, 160));
  await waitUntil(async () => { const tables = page.locator('table'); const n = await tables.count(); return n > 1 && (await tables.last().locator('tr', { hasText: aid305.slice(0, 10) }).count()) > 0 && (await tables.first().locator('tr', { hasText: aid305.slice(0, 10) }).count()) === 0; }, 30000);
  check('K8b 该 305 离开待决表并进入「决议历史」', /移除待执行指令/.test(await page.locator('table').last().locator('tr', { hasText: aid305.slice(0, 10) }).innerText()));

  // ==================================================================================================
  // D. detail drawer: real edge names in the trail
  // ==================================================================================================
  const withEvents = await waitUntil(async () => { for (const id of qids) { const d = (await api(P.commands + '/' + id)).json; if ((d?.events ?? []).length >= 2) return id; } return ''; }, 8000);
  await go(ROUTES.Commands + '?focus=' + withEvents);
  await page.waitForSelector('ul.trail li', { timeout: 15000 });
  const edges = await page.locator('ul.trail li').evaluateAll((els) => els.map((e) => e.getAttribute('data-edge') + ' :: ' + e.innerText.replace(/\n/g, ' ')));
  check('D1 详情抽屉事件轨迹显示真实边沿名与状态迁移(此前标签是序号 E1、E2…)', edges.length >= 2 && edges.every((e) => /^E\d+ ::/.test(e)) && edges.some((e) => /→/.test(e)), JSON.stringify(edges).slice(0, 300));
  await shot('13-detail-trail');

  // ==================================================================================================
  // X. capture: disabled by default ⇒ read-only notice with the correct flag name, create disabled
  // ==================================================================================================
  await go(ROUTES.Capture);
  await waitUntil(async () => /未启用采集观测/.test(await text()), 20000);
  const xt = await text();
  check('X1 采集页(服务端未启用):明确说明只读,旗标名与服务端一致(此前写成 -enable-message-capture)', /-enable-message-observations/.test(xt) && (await page.locator('[data-testid="capture-create"]').isDisabled()), (xt.match(/未启用[^\n]*/g) || []).join(' / ').slice(0, 200));
  // 2026-11-28: the policy badge must say disabled (the 503 face), the create button's tooltip must give the real
  // reason, and revoke must be disabled too. (The enabled states approval_required/ready are proven by admin-capture-e2e.mjs.)
  await waitUntil(async () => (await page.locator('[data-testid="capture-policy"]').getAttribute('data-policy')) === 'disabled', 10000);
  const badgeX = await page.locator('[data-testid="capture-policy"]').innerText();
  check('X1b 策略状态徽记显示 disabled(服务端未开留存 → 503 的只读面),按钮 tooltip 说明未启用而非「缺归属/接收器」;「撤销授权」同样不可点',
    /disabled/.test(badgeX) && /未启用采集观测/.test(badgeX) && /服务端未启用采集观测,无法建授权/.test(await page.locator('[data-testid="capture-create"]').getAttribute('title')) && (await page.locator('[data-testid="capture-revoke"]').isDisabled()), badgeX.replace(/\n/g, ' | '));
  await shot('14-capture-disabled');

  // ---- hygiene -------------------------------------------------------------------------------------
  check('Z1 全程无未捕获页面异常(pageerror)', pageErrors.length === 0, pageErrors.slice(0, 3).join(' | '));
  check('Z2 控制台无脚本错误(资源加载失败除外)', consoleErrors.length === 0, consoleErrors.slice(0, 3).join(' | '));
  const intended = (x) =>
    /^503 GET \/api\/v1\/admin\/message-observations/.test(x) || // capture disabled (X1 asserts the page explains it)
    /^400 (POST|PUT) \/api\/v1\/admin\/callbacks$/.test(x) || // C4 negative path: dead callback URL refused by the server probe
    /^400 POST \/api\/v1\/admin\/commands$/.test(x) || // K6 negative path: 305 without originalContent refused at submit time
    /^503 GET \/api\/v1\/admin\/settings\/query-retention$/.test(x) || // Settings page (12-03): retention disabled by default; the panel says so
    /^409 GET \/api\/v1\/admin\/robots$/.test(x); // Devices page (12-03): registry disabled by default; the panel says so
  const unexpected = badResponses.filter((x) => !intended(x));
  check('Z3 全程无非预期的失败接口请求(仅采集未启用的 503 与刻意制造的回调探测失败 400)', unexpected.length === 0, unexpected.slice(0, 6).join(' | '));
} catch (e) {
  check('FATAL 脚本中途异常', false, String(e && e.stack ? e.stack : e).slice(0, 600));
  try { await shot('99-fatal'); } catch {}
} finally {
  fs.mkdirSync(OUT, { recursive: true });
  const pass = results.filter((r) => r.ok).length;
  fs.writeFileSync(path.join(OUT, 'e2e-admin-actions.json'), JSON.stringify({ base: BASE, at: new Date().toISOString(), pass, total: results.length, results, pageErrors, consoleErrors, badResponses, cbHits: cbHits.length, server: (await api(B + '/server-version')).json }, null, 1));
  log(`\n${pass}/${results.length} passed → ${path.join(OUT, 'e2e-admin-actions.json')}`);
  await browser.close();
  receiver.close();
}
