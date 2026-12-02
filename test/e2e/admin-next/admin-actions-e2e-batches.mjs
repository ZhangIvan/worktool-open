// admin-actions-e2e-batches.mjs — real-click E2E for the Batches & Cron admin endpoints:
//   POST /batches (create draft batch, validation, auto-open detail drawer)
//   GET  /batches/{batchId} (detail drawer: rows, states, summary, draftRevision)
//   PUT  /batches/{batchId}/rows/{childKey} (edit draft row with If-Match + real 409 REVISION_CONFLICT)
//   DELETE /batches/{batchId}/rows/{childKey} (delete draft row with If-Match + real 409 REVISION_CONFLICT)
//   PUT  /cron-jobs/{jobId} (partial update including timezone + expectedNextFireMs + real 409 CRON_JOB_CONFLICT)
//   GET  /cron-jobs/creation (?capabilities=1 time window + ?idempotencyKey= receipt reconciliation incl. 404 & deleted state)
//
// Targets a never-connecting offline device paired via POST /api/v2/pair; zero real-device dispatch.
import { chromium } from 'playwright';
import fs from 'node:fs';
import path from 'node:path';
import { randomBytes } from 'node:crypto';

const BASE = process.env.WT_BASE || 'http://127.0.0.1:8471';
const AT = process.env.WT_AT;
const APT = process.env.WT_APT;
const SRC = process.env.WT_SRC || path.resolve('../../../admin-next/src');
const OUT = process.env.WT_OUT || path.resolve('../../../local-private/evidence/admin-actions-batches');
const log = (...a) => console.log(...a);
if (!AT || !APT) { log('FATAL: 需要 WT_AT / WT_APT'); process.exit(2); }

// ---- routes / API paths from source -------------------------------------------------------------
const APP = fs.readFileSync(path.join(SRC, 'App.tsx'), 'utf8');
const ROUTES = Object.fromEntries([...APP.matchAll(/<Route path="([^"]+)" element={<(\w+)/g)].map((m) => [m[2], m[1]]));
const EP = fs.readFileSync(path.join(SRC, 'api/endpoints.ts'), 'utf8');
const B = /const B = '([^']+)'/.exec(EP)[1];
const P = {
  pairingCodes: `${B}/pairing-codes`,
  devices: `${B}/devices`,
  commands: `${B}/commands`,
  batches: `${B}/batches`,
  cronJobs: `${B}/cron-jobs`,
  cronCreation: `${B}/cron-jobs/creation`,
};
log('routes: Batches=' + ROUTES.Batches + ' Cron=' + ROUTES.Cron + ' api=' + B);

// ---- API helpers --------------------------------------------------------------------------------
const api = async (p, method = 'GET', body = null, token = AT, extraHeaders = {}) => {
  const r = await fetch(BASE + p, {
    method,
    headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json', ...extraHeaders },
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

// ---- browser & assertions -----------------------------------------------------------------------
const results = [];
const check = (name, ok, detail = '') => {
  results.push({ name, ok: Boolean(ok), detail: String(detail).slice(0, 600) });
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
page.on('dialog', (d) => { void d.accept(); });

const shot = (n) => page.screenshot({ path: path.join(OUT, `batches-${n}.png`), fullPage: false });
const UI = BASE + '/admin/';
const go = async (route) => {
  await page.goto(UI + '#' + route, { waitUntil: 'networkidle' });
  await wait(600);
};
const markToasts = () => page.evaluate(() => {
  document.querySelectorAll('.toast').forEach((e) => e.setAttribute('data-e2e-seen', '1'));
});
const lastToast = async (re, ms = 12000) => waitUntil(async () => {
  const ts = await page.locator('.toast:not([data-e2e-seen])').allInnerTexts();
  return ts.find((t) => re.test(t)) || '';
}, ms, 200);
const clickAwait = async (loc, re, ms = 12000) => {
  await markToasts();
  await loc.click();
  return lastToast(re, ms);
};
const rowFor = (needle) => page.locator('tbody tr', { hasText: needle }).first();

try {
  // ---- Z0: login --------------------------------------------------------------------------------
  await page.goto(UI, { waitUntil: 'networkidle' });
  await page.waitForSelector('#tk-admin', { timeout: 15000 });
  await page.fill('#tk-admin', AT);
  await page.fill('#tk-approver', APT);
  await page.click('button.btn-primary');
  await page.waitForSelector('h2:has-text("调度总览")', { timeout: 15000 });
  check('Z0 管理令牌 + 审批令牌登录进入调度总览', true);

  // ---- P0: pair an offline never-connecting device ----------------------------------------------
  const pc = await api(P.pairingCodes, 'POST', {});
  const DEV = 'e2e-batch-off-' + Date.now().toString(36);
  const hex = (n) => randomBytes(n).toString('hex');
  const pr = await pair({
    pairingCode: pc.json?.pairingCode,
    deviceId: DEV,
    deviceName: 'E2E 批次离线设备',
    ed25519PublicKey: hex(32),
    x25519EphemeralPublicKey: hex(32),
  });
  check('P0 经公开配对接口建立离线设备作用域(永不上线)', pr.status === 201 && pr.json?.deviceId === DEV, `status=${pr.status} dev=${DEV}`);

  // ===============================================================================================
  // B. Batches: create (validation + POST) -> detail drawer (GET) -> PUT/DELETE + real 409 lock
  // ===============================================================================================
  await go(ROUTES.Batches);
  await page.waitForSelector('[data-testid="batch-create-panel"]', { timeout: 15000 });

  // B1: client-side duplicate childKey validation blocks bad POST
  await page.getByTestId('batch-draft-add').click();
  await page.getByTestId('batch-draft-key-0').fill('dup-key');
  await page.getByTestId('batch-draft-key-1').fill('dup-key');
  await page.getByTestId('batch-draft-target-0').fill(DEV);
  await page.getByTestId('batch-draft-target-1').fill(DEV);
  await clickAwait(page.getByTestId('batch-create-submit'), /重复行键/);
  const errText = await page.getByTestId('batch-create-errors').innerText();
  const batchesBefore = ((await api(P.batches)).json?.batches ?? []).length;
  check('B1 新建批次重复 childKey 前端校验拦截并展示错误,服务端未创建批次', /重复行键/.test(errText) && batchesBefore === 0, errText.replace(/\n/g, ' | '));

  // B2: fill valid 2-row draft batch and submit -> auto-opens detail drawer with server read-back
  await page.getByTestId('batch-create-note').fill('E2E 建批演练');
  await page.getByTestId('batch-draft-key-0').fill('r1');
  await page.getByTestId('batch-draft-key-1').fill('r2');
  await page.getByTestId('batch-draft-params-0').fill('{"tag":"alpha"}');
  await page.getByTestId('batch-draft-params-1').fill('{"tag":"beta"}');
  await page.getByTestId('batch-draft-dryrun-0').check();
  const createToast = await clickAwait(page.getByTestId('batch-create-submit'), /批次已创建/);
  await page.waitForSelector('[data-testid="batch-detail-drawer"]', { timeout: 15000 });
  const listAfterCreate = (await api(P.batches)).json?.batches ?? [];
  const createdBatch = listAfterCreate.find((b) => b.note === 'E2E 建批演练');
  const batchId = createdBatch?.batchId;
  const serverDetail1 = batchId ? (await api(`${P.batches}/${batchId}`)).json : null;
  const uiRev1 = await page.getByTestId('batch-draft-revision').innerText();
  check(
    'B2 真点「创建批次」(2行草稿)→ 服务端建立 open 批次,自动打开详情抽屉并显示 draftRevision 与行清单',
    /批次已创建/.test(createToast) &&
      !!batchId &&
      serverDetail1?.rowCount === 2 &&
      uiRev1.includes(serverDetail1?.draftRevision) &&
      (await page.getByTestId('batch-row-r1').count()) === 1 &&
      (await page.getByTestId('batch-row-r2').count()) === 1,
    `batchId=${batchId} rev=${serverDetail1?.draftRevision} uiRev=${uiRev1}`,
  );
  await shot('01-batch-created-drawer');

  // B3: edit row r1 inside drawer -> sends PUT with If-Match -> server read-back confirms update & new draftRevision
  await page.getByTestId('batch-row-edit-r1').click();
  await page.getByTestId('batch-edit-params').fill('{"tag":"alpha-v2"}');
  await page.getByTestId('batch-edit-dryrun').uncheck();
  const editToast = await clickAwait(page.getByTestId('batch-row-save'), /草稿行 r1 已更新/);
  const serverDetail2 = await waitUntil(async () => {
    const d = (await api(`${P.batches}/${batchId}`)).json;
    return d?.rows?.find((r) => r.childKey === 'r1')?.params?.tag === 'alpha-v2' ? d : '';
  }, 8000);
  const rev2 = serverDetail2?.draftRevision;
  const uiRev2Ok = await waitUntil(async () => (await page.getByTestId('batch-draft-revision').innerText()).includes(rev2), 10000);
  check(
    'B3 详情抽屉编辑草稿行 r1 → PUT(带 If-Match)成功,服务端读回参数 alpha-v2/dryRun=false 且 draftRevision 刷新',
    /已更新/.test(editToast) &&
      !!serverDetail2 &&
      serverDetail2.rows.find((r) => r.childKey === 'r1')?.dryRun === false &&
      rev2 !== serverDetail1.draftRevision &&
      uiRev2Ok === true,
    `rev=${serverDetail1.draftRevision}→${rev2}`,
  );

  // B4: REAL optimistic lock conflict on PUT (stale If-Match -> 409 REVISION_CONFLICT -> notice & local edit kept -> refresh)
  await page.getByTestId('batch-row-edit-r1').click();
  await page.getByTestId('batch-edit-params').fill('{"tag":"local-unsaved"}');
  // Concurrent external modification advances server draftRevision from rev2 -> rev3
  const extPut = await api(`${P.batches}/${batchId}/rows/r2`, 'PUT', {
    target: DEV,
    type: 513,
    params: { tag: 'concurrent-other' },
    dryRun: false,
  });
  const serverDetail3 = (await api(`${P.batches}/${batchId}`)).json;
  const rev3 = serverDetail3?.draftRevision;
  // Now click save in UI (still holds stale rev2!)
  const conflictToast = await clickAwait(page.getByTestId('batch-row-save'), /已被他人修改/);
  await page.waitForSelector('[data-testid="batch-conflict-notice"]', { timeout: 10000 });
  const conflictBanner = await page.getByTestId('batch-conflict-notice').innerText();
  const preservedInput = await page.getByTestId('batch-edit-params').inputValue();
  const serverR1AfterConflict = (await api(`${P.batches}/${batchId}`)).json?.rows?.find((r) => r.childKey === 'r1');
  check(
    'B4 真实并发冲突(PUT 携旧 If-Match → 服务端 409 REVISION_CONFLICT):提示「已被他人修改，请刷新」,保留本地输入且不静默覆盖服务端',
    extPut.status === 200 &&
      rev3 !== rev2 &&
      /已被他人修改/.test(conflictToast) &&
      /已被他人修改，请刷新/.test(conflictBanner) &&
      preservedInput.includes('local-unsaved') &&
      serverR1AfterConflict?.params?.tag === 'alpha-v2',
    `ext=${extPut.status} rev2=${rev2} rev3=${rev3} serverTag=${serverR1AfterConflict?.params?.tag}`,
  );
  await shot('02-batch-lock-conflict');

  // Click refresh on conflict notice -> drawer reloads rev3
  await clickAwait(page.getByTestId('batch-conflict-refresh'), /已刷新批次最新草稿/);
  const uiRev3Ok = await waitUntil(async () => (await page.getByTestId('batch-draft-revision').innerText()).includes(rev3), 10000);
  check('B4b 点击「刷新批次」后抽屉读回最新 draftRevision 且清除冲突横幅', uiRev3Ok === true && (await page.getByTestId('batch-conflict-notice').count()) === 0, `rev3=${rev3}`);

  // B5: REAL optimistic lock conflict on DELETE + refresh + real DELETE of r2
  const extPut2 = await api(`${P.batches}/${batchId}/rows/r2`, 'PUT', {
    target: DEV,
    type: 513,
    params: { tag: 'concurrent-before-del' },
    dryRun: false,
  });
  const rev4 = (await api(`${P.batches}/${batchId}`)).json?.draftRevision;
  await clickAwait(page.getByTestId('batch-row-delete-r2'), /已被他人修改/);
  await page.waitForSelector('[data-testid="batch-conflict-notice"]', { timeout: 10000 });
  const still2 = (await api(`${P.batches}/${batchId}`)).json?.rowCount === 2;
  check('B5a 真实并发冲突(DELETE 携旧 If-Match → 服务端 409):提示冲突且未删除行 r2', extPut2.status === 200 && rev4 !== rev3 && still2, `rev4=${rev4}`);

  await clickAwait(page.getByTestId('batch-conflict-refresh'), /已刷新批次最新草稿/);
  await waitUntil(async () => (await page.getByTestId('batch-draft-revision').innerText()).includes(rev4), 10000);
  const delToast = await clickAwait(page.getByTestId('batch-row-delete-r2'), /草稿行 r2 已删除/);
  const detailAfterDel = await waitUntil(async () => {
    const d = (await api(`${P.batches}/${batchId}`)).json;
    return d?.rowCount === 1 ? d : '';
  }, 8000);
  const uiRow2Gone = await waitUntil(async () => (await page.getByTestId('batch-row-r2').count()) === 0, 10000);
  check(
    'B5b 刷新后删除草稿行 r2 → DELETE(带新 If-Match)成功,服务端读回 rowCount=1 且 r2 消失',
    /已删除/.test(delToast) && !!detailAfterDel && detailAfterDel.rows.length === 1 && detailAfterDel.rows[0].childKey === 'r1' && uiRow2Gone === true,
    `rowCount=${detailAfterDel?.rowCount} newRev=${detailAfterDel?.draftRevision}`,
  );

  // B6: submit batch from drawer -> r1 becomes queued & immutable (edit/delete buttons disappear), then cancel
  await clickAwait(page.getByTestId('batch-detail-submit'), /已提交/);
  const detailAfterSub = await waitUntil(async () => {
    const d = (await api(`${P.batches}/${batchId}`)).json;
    return d?.status === 'submitted' && d?.rows?.[0]?.commandId ? d : '';
  }, 8000);
  const immutableUi = await waitUntil(
    async () => (await page.getByTestId('batch-row-edit-r1').count()) === 0 && (await page.getByTestId('batch-row-delete-r1').count()) === 0,
    10000,
  );
  check('B6 抽屉内提交批次 → 行 r1 入队后进入不可变态(不再提供编辑/删除按钮)', !!detailAfterSub && immutableUi === true, `cmd=${detailAfterSub?.rows?.[0]?.commandId}`);
  await clickAwait(page.getByTestId('batch-detail-cancel'), /已取消/);
  await page.locator('.drawer-close').click();

  // ===============================================================================================
  // C. Cron: GET cron-jobs/creation (capabilities + lookup) & PUT cron-jobs/{jobId} (+ real 409)
  // ===============================================================================================
  await go(ROUTES.Cron);
  await page.waitForSelector('[data-testid="cron-creation-capabilities"]', { timeout: 15000 });
  const capsText = await page.getByTestId('cron-creation-capabilities').innerText();
  check('C1 定时任务页加载 GET /cron-jobs/creation?capabilities=1 并展示协议版本、24 小时时间窗与服务端时钟', /v1/.test(capsText) && /24 小时/.test(capsText), capsText.replace(/\n/g, ' | '));

  // C2: generate idempotencyKey -> create cron job -> reconcile receipt
  await page.getByTestId('cron-gen-idempotency-key').click();
  const genKey = await waitUntil(async () => {
    const v = await page.getByTestId('cron-create-idempotency-key').inputValue();
    return /^cc1\.\d{13}\.[0-9a-f]{32}$/.test(v) ? v : '';
  }, 8000);
  check('C2a 点击「生成幂等键」按服务端时钟生成合法 cc1.<ms>.<32hex>', !!genKey, genKey);

  const wb = page.locator('.panel', { has: page.locator('.panel-title', { hasText: '表达式工作台' }) });
  await wb.locator('input').nth(0).fill('15 10 * * 1-5');
  await wb.locator('input').nth(1).fill('Asia/Shanghai');
  await wb.locator('input').nth(2).fill(DEV);
  await wb.locator('input').nth(3).fill('E2E-对账任务');
  const cronCreateToast = await clickAwait(wb.locator('button', { hasText: '创建任务' }), /已创建/);
  const createdJob = await waitUntil(
    async () => ((await api(P.cronJobs)).json?.jobs ?? []).find((j) => j.name === 'E2E-对账任务'),
    8000,
  );
  const jobId = createdJob?.jobId;
  check('C2b 携 idempotencyKey 创建定时任务成功,服务端落库', /已创建/.test(cronCreateToast) && !!jobId && createdJob.timezone === 'Asia/Shanghai', `jobId=${jobId}`);

  // Reconcile the created key in the UI panel
  await page.getByTestId('cron-reconcile-btn').click();
  await page.waitForSelector('[data-testid="cron-reconcile-result"]', { timeout: 10000 });
  const recText = await page.getByTestId('cron-reconcile-result').innerText();
  check(
    'C2c 「对账创建回执」(?idempotencyKey=)返回匹配 jobId 与当前启用态',
    recText.includes(jobId) && /启用中/.test(recText) && /E2E-对账任务/.test(recText),
    recText.replace(/\n/g, ' | ').slice(0, 220),
  );
  await shot('03-cron-reconcile-ok');

  // C3: lookup non-existent key -> 404 CRON_CREATION_UNRESOLVED shown honestly
  const serverCaps = (await api(`${P.cronCreation}?capabilities=1`)).json;
  const missingKey = `cc1.${serverCaps.serverTimeMs}.${'0'.repeat(32)}`;
  await page.getByTestId('cron-reconcile-key').fill(missingKey);
  await page.getByTestId('cron-reconcile-btn').click();
  await page.waitForSelector('[data-testid="cron-reconcile-error"]', { timeout: 10000 });
  const recErr = await page.getByTestId('cron-reconcile-error').innerText();
  check('C3 查询不存在的幂等键 → 服务端 404 CRON_CREATION_UNRESOLVED,界面如实提示结果未知不可重发', /CRON_CREATION_UNRESOLVED/.test(recErr) && /结果仍未知/.test(recErr), recErr.slice(0, 200));

  // C4: edit cron job via PUT (name + cronExpr + timezone) -> server read-back
  await waitUntil(async () => (await page.getByTestId(`cron-edit-btn-${jobId}`).count()) > 0, 12000);
  await page.getByTestId(`cron-edit-btn-${jobId}`).click();
  await page.waitForSelector('[data-testid="cron-edit-drawer"]', { timeout: 10000 });
  await page.getByTestId('cron-edit-name').fill('E2E-已编辑任务');
  await page.getByTestId('cron-edit-expr').fill('30 11 * * 1-5');
  await page.getByTestId('cron-edit-tz').fill('UTC');
  const updToast = await clickAwait(page.getByTestId('cron-edit-save'), /定时任务已更新/);
  const jobAfterEdit = await waitUntil(async () => {
    const j = ((await api(P.cronJobs)).json?.jobs ?? []).find((x) => x.jobId === jobId);
    return j && j.timezone === 'UTC' && j.cronExpr === '30 11 * * 1-5' ? j : '';
  }, 8000);
  check(
    'C4 任务行「编辑」→ PUT /cron-jobs/{jobId}(部分更新含 timezone + expectedNextFireMs)成功,服务端读回新名/表达式/UTC',
    /已更新/.test(updToast) && !!jobAfterEdit && jobAfterEdit.name === 'E2E-已编辑任务' && jobAfterEdit.timezone === 'UTC',
    JSON.stringify({ name: jobAfterEdit?.name, expr: jobAfterEdit?.cronExpr, tz: jobAfterEdit?.timezone, next: jobAfterEdit?.nextFireMs }),
  );

  // C5: invalid timezone rejected by server (400 INVALID_TIMEZONE)
  await page.getByTestId(`cron-edit-btn-${jobId}`).click();
  await page.waitForSelector('[data-testid="cron-edit-drawer"]', { timeout: 10000 });
  await page.getByTestId('cron-edit-tz').fill('Mars/Olympus');
  await clickAwait(page.getByTestId('cron-edit-save'), /timezone|时区|INVALID_TIMEZONE/);
  const tzErr = await page.getByTestId('cron-edit-error').innerText();
  const jobAfterBadTz = ((await api(P.cronJobs)).json?.jobs ?? []).find((x) => x.jobId === jobId);
  check('C5 非法时区被服务端 400 INVALID_TIMEZONE 拒绝,界面报错且服务端仍为 UTC', /timezone|时区/.test(tzErr) && jobAfterBadTz?.timezone === 'UTC', tzErr.slice(0, 160));

  // C6: REAL optimistic lock conflict on Cron edit (stale expectedNextFireMs -> 409 CRON_JOB_CONFLICT)
  await page.getByTestId('cron-edit-tz').fill('Asia/Tokyo');
  // Concurrent external PUT changes cronExpr so nextFireMs advances!
  const extCronPut = await api(`${P.cronJobs}/${jobId}`, 'PUT', { cronExpr: '45 12 * * 1-5' });
  const jobAfterExt = ((await api(P.cronJobs)).json?.jobs ?? []).find((x) => x.jobId === jobId);
  const cronConflictToast = await clickAwait(page.getByTestId('cron-edit-save'), /已被他人修改/);
  await page.waitForSelector('[data-testid="cron-edit-conflict"]', { timeout: 10000 });
  const cronConflictText = await page.getByTestId('cron-edit-conflict').innerText();
  const keptTz = await page.getByTestId('cron-edit-tz').inputValue();
  const jobStillUtc = ((await api(P.cronJobs)).json?.jobs ?? []).find((x) => x.jobId === jobId);
  check(
    'C6a 真实并发冲突(PUT 携旧 expectedNextFireMs → 服务端 409 CRON_JOB_CONFLICT):提示「已被他人修改，请刷新」,保留本地输入且未覆盖服务端',
    extCronPut.status === 200 &&
      jobAfterExt?.nextFireMs !== jobAfterEdit.nextFireMs &&
      /已被他人修改/.test(cronConflictToast) &&
      /已被他人修改，请刷新/.test(cronConflictText) &&
      keptTz === 'Asia/Tokyo' &&
      jobStillUtc?.timezone === 'UTC' &&
      jobStillUtc?.cronExpr === '45 12 * * 1-5',
    `oldNext=${jobAfterEdit.nextFireMs} newNext=${jobAfterExt?.nextFireMs} keptTz=${keptTz}`,
  );
  await shot('04-cron-lock-conflict');

  // Refresh in conflict banner -> loads 45 12 * * 1-5 / UTC -> now apply Asia/Tokyo with fresh lock -> succeeds
  await clickAwait(page.getByTestId('cron-edit-conflict-refresh'), /已刷新为服务端最新版本/);
  const refreshedExpr = await page.getByTestId('cron-edit-expr').inputValue();
  await page.getByTestId('cron-edit-tz').fill('Asia/Tokyo');
  await clickAwait(page.getByTestId('cron-edit-save'), /定时任务已更新/);
  const jobFinal = await waitUntil(async () => {
    const j = ((await api(P.cronJobs)).json?.jobs ?? []).find((x) => x.jobId === jobId);
    return j && j.timezone === 'Asia/Tokyo' ? j : '';
  }, 8000);
  check(
    'C6b 冲突刷新后读回最新表达式(45 12 * * 1-5)与新锁版本,再改时区 Asia/Tokyo 保存成功',
    refreshedExpr === '45 12 * * 1-5' && !!jobFinal && jobFinal.cronExpr === '45 12 * * 1-5' && jobFinal.timezone === 'Asia/Tokyo',
    `refreshedExpr=${refreshedExpr} finalTz=${jobFinal?.timezone}`,
  );

  // C7: delete job -> reconcile original key shows deleted state (non-resurrection evidence)
  await waitUntil(async () => (await rowFor('E2E-已编辑任务').count()) > 0, 12000);
  await clickAwait(rowFor('E2E-已编辑任务').locator('button', { hasText: '删除' }), /已删除/);
  await page.getByTestId('cron-reconcile-key').fill(genKey);
  await page.getByTestId('cron-reconcile-btn').click();
  const deletedRecOk = await waitUntil(async () => {
    const t = await page.getByTestId('cron-reconcile-result').innerText().catch(() => '');
    return t.includes(jobId) && /已删除/.test(t);
  }, 10000);
  check('C7 删除任务后再按原幂等键对账 → 回执保留且当前态显示「已删除」', deletedRecOk === true);
  await shot('05-cron-reconcile-deleted');

  // ---- hygiene ----------------------------------------------------------------------------------
  check('Z1 全程无未捕获页面异常(pageerror)', pageErrors.length === 0, pageErrors.slice(0, 3).join(' | '));
  check('Z2 控制台无脚本错误', consoleErrors.length === 0, consoleErrors.slice(0, 3).join(' | '));
  const intended = (x) =>
    /^409 (PUT|DELETE) \/api\/v1\/admin\/batches\/[^/]+\/rows\//.test(x) || // B4 / B5a real optimistic lock conflicts
    /^404 GET \/api\/v1\/admin\/cron-jobs\/creation\?idempotencyKey=/.test(x) || // C3 unresolved receipt lookup
    /^400 PUT \/api\/v1\/admin\/cron-jobs\//.test(x) || // C5 invalid timezone rejection
    /^409 PUT \/api\/v1\/admin\/cron-jobs\//.test(x); // C6a real cron optimistic lock conflict
  const unexpected = badResponses.filter((x) => !intended(x));
  check('Z3 全程无非预期 4xx/5xx 接口响应(仅刻意触发的 409 乐观锁/404 未决对账/400 非法时区)', unexpected.length === 0, unexpected.slice(0, 6).join(' | '));
} catch (e) {
  check('FATAL 脚本中途异常', false, String(e && e.stack ? e.stack : e).slice(0, 600));
  try { await shot('99-fatal'); } catch {}
} finally {
  fs.mkdirSync(OUT, { recursive: true });
  const pass = results.filter((r) => r.ok).length;
  fs.writeFileSync(
    path.join(OUT, 'e2e-admin-actions-batches.json'),
    JSON.stringify({ base: BASE, at: new Date().toISOString(), pass, total: results.length, results, pageErrors, consoleErrors, badResponses }, null, 1),
  );
  log(`\n${pass}/${results.length} passed → ${path.join(OUT, 'e2e-admin-actions-batches.json')}`);
  await browser.close();
}
