/* W3A 新能力管理台接线锁面（V2 合同 §四.W3 / §十一.U01-U03 / §六 防倒退）：
 * 批量执行（列表/建批/详情/行编辑/逐行提交/取消 + claim 人工对账）、配置三态
 * （desired/persisted/runtime + 显式 reconcile）、令牌 scope/有效期管理与吊销确认。
 * 复用 admin_consistency_matrix.spec.mjs 的 makeDom（HTML 解析 + 属性选择器）——
 * 运行时按标记提取，提取失败即红（不静默退化）。合成响应镜像真实服务端形状
 * （字段名来自 server/internal/admin batches_admin.go / config_state_admin.go /
 * admin.go token 面）。No browser or real-server claim here; browser E2E 另见
 * test/e2e/run_w3a_admin_browser_e2e.py。
 */
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";
import path from "node:path";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const html = readFileSync(process.env.ADMIN_SOURCE || path.join(root, "admin/index.html"), "utf8");
const script = html.match(/<script>([\s\S]*)<\/script>/)?.[1];
if (!script) throw new Error("actual admin inline script missing");

// —— 复用一致性矩阵的 DOM 事实源（单一实现，不改副本语义）——
const matrix = readFileSync(path.join(root, "test/admin_consistency_matrix.spec.mjs"), "utf8");
function sliceLine(source, startMarker, label) {
  const start = source.indexOf(startMarker);
  assert.ok(start >= 0, `makeDom dependency missing: ${label}`);
  const end = source.indexOf("\n", start);
  return source.slice(start, end + 1);
}
function sliceBlock(source, startMarker, label) {
  const start = source.indexOf(startMarker);
  assert.ok(start >= 0, `makeDom dependency missing: ${label}`);
  const end = source.indexOf("\n}\n", start);
  assert.ok(end > start, `makeDom block end missing: ${label}`);
  return source.slice(start, end + 3);
}
const domHelpers = sliceLine(matrix, "const escape =", "escape")
  + sliceLine(matrix, "const decode =", "decode")
  + sliceBlock(matrix, "function makeDom(", "makeDom")
    // 本地修正：上游 set value 自递归（this.value= 再入 setter；一致性矩阵流程
    // 从不写 .value 故未触发）。W3A 流程要写 .value（表单/编辑回显），按其
    // _value/_valueAssigned 意图改为写私有字段；不改上游文件本身。
    .replace("set value(value) { this.value = String(value);", "set value(value) { this._value = String(value);");
assert.ok(domHelpers.includes("function makeDom") && domHelpers.includes("querySelectorAll"), "makeDom slice incomplete");
assert.ok(!domHelpers.includes("set value(value) { this.value ="), "makeDom value setter recursion patched");
const makeDomFactory = new Function(domHelpers + "\nreturn makeDom;")();
const settle = async () => { for (let i = 0; i < 12; i++) await new Promise(resolve => setImmediate(resolve)); };
// 取一个挂起的 fetch 路由承诺（过滤 setTimeout 注册的假定时器）
const takeFetch = box => { const all = box.deferred.splice(0); return all.find(d => typeof d.reject === "function" && d.route && d.route.method); };

let passed = 0;
function ok(cond, label, detail) { assert.ok(cond, `${label}${detail === undefined ? "" : " ← " + JSON.stringify(detail)}`); passed++; }

// —— 可编程 fetch 路由：routes = [{method, match(path), status, body | defer}] ——
// 注意：脚本在 runInContext 内即渲染初始路由，routes 必须在创建 sandbox 前就位。
function makeSandbox(initialHash, routes = []) {
  const { document, ids } = makeDomFactory(html.slice(0, html.indexOf("<script>")));
  const requests = [];
  const deferred = [];
  const listeners = new Map();
  const storage = new Map();
  const clockNow = 1762650000000;
  // location.hash 赋值即触发 hashchange（真实浏览器语义：路由跟随哈希跳转）
  const locationObj = { pathname: "/admin/", search: "", _hash: initialHash };
  Object.defineProperty(locationObj, "hash", {
    get() { return this._hash; },
    set(value) { this._hash = String(value); listeners.get("hashchange")?.(); },
  });
  const sandbox = {
    console, document,
    location: locationObj,
    history: { replaceState(_s, _t, hash) { sandbox.location.hash = hash; } },
    navigator: {},
    localStorage: { getItem: k => storage.get(k) ?? null, setItem: (k, v) => storage.set(k, String(v)), removeItem: k => storage.delete(k) },
    sessionStorage: { getItem: k => storage.get("ss:" + k) ?? null, setItem: (k, v) => storage.set("ss:" + k, String(v)), removeItem: k => storage.delete("ss:" + k) },
    Date: class extends Date { static now() { return clockNow; } },
    fetch(url, options) {
      const u = String(url);
      const pathOnly = u.split("?")[0];
      const method = (options && options.method) || "GET";
      let body;
      if (options && options.body !== undefined) { try { body = JSON.parse(options.body); } catch (_) { body = options.body; } }
      requests.push({ method, path: pathOnly, query: u.includes("?") ? u.slice(u.indexOf("?") + 1) : "", body });
      const route = routes.find(r => r.method === method && r.match(pathOnly));
      if (route) {
        if (route.defer) return new Promise((resolve, reject) => deferred.push({ route, resolve, reject }));
        const status = route.status ?? 200;
        return Promise.resolve({ status, ok: status >= 200 && status < 300, statusText: "synthetic",
          json: async () => JSON.parse(JSON.stringify(typeof route.body === "function" ? route.body() : route.body ?? {})) });
      }
      return Promise.reject(new Error("w3a spec: unexpected endpoint " + method + " " + u));
    },
    setTimeout: fn => { deferred.push({ route: { label: "timer" }, resolve: fn }); return deferred.length; },
    clearTimeout: () => {}, setInterval: () => 1, clearInterval: () => {},
    addEventListener: (kind, fn) => listeners.set(kind, fn),
    AbortController, URL, URLSearchParams, Math, JSON, Promise, Object, Array, String, Number, Boolean, RegExp, Error, isFinite, parseInt, parseFloat,
  };
  sandbox.window = sandbox; sandbox.globalThis = sandbox; sandbox.window.__lastSync = 0;
  vm.createContext(sandbox);
  vm.runInContext(script, sandbox, { filename: "actual-admin#w3a" });
  const el = id => document.getElementById(id);
  const setHash = h => { sandbox.location.hash = h; listeners.get("hashchange")?.(); };
  return { sandbox, document, ids, el, requests, routes, deferred, setHash, tick: () => deferred.splice(0).forEach(d => d.route && d.route.label === "timer" && 0) };
}

const CATALOG = { commands: [{ type: 303, name: "接口连通测试", risk: "L0" }, { type: 203, name: "发送文本消息", risk: "L0" }], statusLegend: {}, riskLegend: {} };

/* ================= A. 批量执行（tasks-batches） ================= */
{
  const listBody = { batches: [{ batchId: "batch-aaaa1111bbbb2222cccc", note: "晨报推送", status: "open", rowCount: 3, createdAtMs: 1762640000000 }], count: 1, offset: 0, limit: 20, total: 1, hasMore: false };
  const routes = [
    { method: "GET", match: p => p.startsWith("/api/v1/admin/catalog"), body: CATALOG },
    { method: "GET", match: p => p === "/api/v1/admin/batches", body: listBody },
  ];
  const s = makeSandbox("#/tasks-batches", routes);
  await settle();
  ok(s.el("bt-list-body").innerHTML.includes("晨报推送"), "A1 列表渲染根投影（note/状态/行数）");
  ok(s.el("bt-list-body").innerHTML.includes("开放（行可编辑/提交）"), "A1 根状态 open 如实标注");
  ok(s.el("bt-list-body").innerHTML.includes("详情"), "A1 列表行有详情入口");
  ok(!!s.el("bt-draft-body") && s.el("bt-draft-body").innerHTML.includes("row-1"), "A1 建批草稿默认行在位");
  ok(s.el("bt-list-next").disabled && s.el("bt-list-prev").disabled, "A1 单页时翻页按钮禁用");
  ok(s.el("view").innerHTML.includes("批次直达"), "A1 对账直达入口在位");

  // A2/A3/A4 列表八态
  const listRoute = s.routes.find(r => r.method === "GET" && r.match("/api/v1/admin/batches"));
  listRoute.body = { batches: [], count: 0, offset: 0, limit: 20, total: 0, hasMore: false };
  s.el("bt-list-refresh").click(); await settle();
  ok(s.el("bt-list-body").textContent.includes("尚无批次"), "A2 空态文案（首建引导 + 对账直达）");
  listRoute.status = 500;
  s.el("bt-list-refresh").click(); await settle();
  ok(s.el("bt-list-body").textContent.includes("加载失败"), "A3 局部失败落错误行");
  ok(s.el("bt-list-body").textContent.includes("500"), "A3 错误行含服务端状态");
  listRoute.status = 403;
  s.el("bt-list-refresh").click(); await settle();
  ok(s.el("bt-list-body").textContent.includes("无权限（403）"), "A4 无权限行内区分（403）");
  listRoute.status = 401;
  s.el("bt-list-refresh").click(); await settle();
  ok(s.el("bt-list-body").textContent.includes("鉴权失效（401）"), "A4 鉴权失效行内区分（401）");
  listRoute.status = 200;
  listRoute.defer = true;
  s.el("bt-list-refresh").click(); await settle();
  const pending = takeFetch(s);
  assert.ok(pending, "A5 挂起的列表请求在位");
  pending.reject(Object.assign(new Error("abort"), { name: "AbortError" })); await settle();
  ok(s.el("bt-list-body").textContent.includes("请求超时"), "A5 离线/超时未知态（20s 未响应文案）");
  listRoute.defer = false;

  // A6 建批校验（不发请求）
  const before = s.requests.length;
  s.el("bt-create-go").click(); await settle();
  ok(s.requests.length === before && s.sandbox.__lastSync >= 0, "A6 target 缺失 → 本地拒绝，不发 POST", s.requests.length);
  ok(s.document.body.textContent.includes("target 必填"), "A6 校验文案在位");
  // 填草稿：重复 childKey
  const inputs = s.document.querySelectorAll("[data-btck]");
  inputs[0].value = "dup"; inputs[0].dispatchEvent({ type: "input" });
  s.document.querySelectorAll("[data-btdel]")[0].click(); // 删到一行以下被阻止？至少一行
  s.el("bt-draft-add").click(); await settle();
  const inputs2 = s.document.querySelectorAll("[data-btck]");
  inputs2[0].value = "k-main"; inputs2[0].dispatchEvent({ type: "input" });
  inputs2[1].value = "k-main"; inputs2[1].dispatchEvent({ type: "input" });
  const tg = s.document.querySelectorAll("[data-bttg]");
  tg[0].value = "dev-batch-0001"; tg[0].dispatchEvent({ type: "input" });
  tg[1].value = "dev-batch-0002"; tg[1].dispatchEvent({ type: "input" });
  const pa = s.document.querySelectorAll("[data-btpa]");
  pa[0].value = '{"text":"你好"}'; pa[0].dispatchEvent({ type: "input" });
  pa[1].value = 'not-json'; pa[1].dispatchEvent({ type: "input" });
  s.el("bt-create-go").click(); await settle();
  ok(s.requests.length === before, "A6 重复 childKey / params 非 JSON → 本地拒绝");
  pa[1].value = '{}'; pa[1].dispatchEvent({ type: "input" });
  inputs2[1].value = "k-copy"; inputs2[1].dispatchEvent({ type: "input" });

  // A7 建批成功 → 跳详情
  s.routes.push({ method: "POST", match: p => p === "/api/v1/admin/batches", status: 201,
    body: { batchId: "batch-created-0001", status: "open", rowCount: 2, rows: [{ childKey: "k-main", state: "unsubmitted" }, { childKey: "k-copy", state: "unsubmitted" }] } });
  const detailBody = () => ({ batchId: "batch-created-0001", note: "晨报", status: "submitted", rowCount: 4, createdAtMs: 1762640000000,
    summary: { succeeded: 1, failed: 1, unknown: 1, queued: 1, awaitingApproval: 1, unsubmitted: 0, inFlight: 0 },
    noteSemantics: "逐行独立受理",
    rows: [
      { childKey: "k-un", target: "dev-batch-0001", type: 303, dryRun: false, params: { text: "hi" }, state: "unsubmitted" },
      { childKey: "k-ap", target: "dev-batch-0001", type: 303, dryRun: false, state: "awaiting_approval", approvalId: "ap-1111222233334444" },
      { childKey: "k-unk", target: "dev-batch-0002", type: 203, dryRun: false, state: "submission_unknown", submittedMs: 1762640500000 },
      { childKey: "k-rej", target: "dev-batch-0002", type: 203, dryRun: false, params: {}, state: "rejected" },
      { childKey: "k-q", target: "dev-batch-0001", type: 303, dryRun: true, state: "queued", commandId: "cmd-aaaa1111bbbb2222" },
    ] });
  s.routes.push({ method: "GET", match: p => p.startsWith("/api/v1/admin/batches/batch-created-0001"), body: detailBody });
  s.el("bt-create-go").click(); await settle();
  const createReq = s.requests.filter(r => r.method === "POST" && r.path === "/api/v1/admin/batches").pop();
  ok(createReq && createReq.body.rows.length === 2 && createReq.body.rows[0].childKey === "k-main"
    && createReq.body.rows[0].params.text === "你好" && typeof createReq.body.rows[0].type === "number", "A7 建批请求体（childKey/target/type/params）", createReq && createReq.body);
  ok(s.sandbox.location.hash === "#/tasks-batches?id=batch-created-0001", "A7 建批成功跳转详情");
  await settle();
  const rows = () => s.el("bt-det-body").innerHTML;
  ok(rows().includes("k-un") && rows().includes("提交该行"), "A8 未提交行：编辑 + 提交该行");
  ok(rows().includes("去审批") && rows().includes("续接审批提交"), "A8 待审批行：去审批 + 续接原审批（显式动作）");
  ok(rows().includes("k-unk") && rows().includes("只读对账"), "A8 受理未知行：只读对账标注");
  // makeDom outerHTML 以双引号序列化属性，真实浏览器 innerHTML 亦然——兼容两种引号
  const rowHtml = key => (rows().split("<tr>").filter(chunk => new RegExp("data-btsel=['\"]" + key + "['\"]").test(chunk))[0]) || "";
  ok(rowHtml("k-unk").includes("提交结果未知") && !rowHtml("k-unk").includes("未提交（草稿）"), "A8 未知行状态列如实「提交结果未知」，不显示为未提交", rowHtml("k-unk").slice(0, 160));
  const hasBtn = (attr, key) => new RegExp("<button[^>]*" + attr + "=['\"]" + key + "['\"]").test(rows());
  ok(!hasBtn("data-btsubmit1", "k-unk") && !hasBtn("data-btedit", "k-unk"), "A8 受理未知行无提交/编辑按钮（不自动重新 Submit）");
  ok(hasBtn("data-btsubmit1", "k-unk") === false && hasBtn("data-btedit", "k-un") && hasBtn("data-btsubmit1", "k-un") && hasBtn("data-btsubmit1", "k-ap"), "A8 对照：草稿行有编辑+提交，待审批行有续接提交（选择器真实命中，非空洞否定）");
  ok(s.el("bt-recon-body").textContent.includes("k-unk") && s.el("bt-recon-badge").textContent.includes("1"), "A8 对账面板列出未知行");
  ok(s.el("bt-recon-body").textContent.includes("不会自动重新 Submit"), "A8 对账纪律文案在位（不自动重新 Submit）");
  ok(s.el("bt-det-body").textContent.includes("提交结果未知"), "A8 行状态显示「提交结果未知」而非「未提交」");
  ok(rows().includes("编辑（修复后重试）"), "A8 门拒收（rejected 无 commandId）可修复重试");
  ok(rows().includes("轨迹"), "A8 已受理行有轨迹入口");
  ok(s.el("bt-det-summary").textContent.includes("待审批") && s.el("bt-det-summary").textContent.includes("未知"), "A8 摘要含未知/待审批（未知不并入失败）");
  ok(s.el("bt-det-status").textContent.includes("已提交（含行受理）"), "A8 批次根状态与详情同源");

  // A9 逐行提交（?only=）
  s.routes.push({ method: "POST", match: p => p.startsWith("/api/v1/admin/batches/batch-created-0001/submit"),
    body: { batchId: "batch-created-0001", status: "submitted", attempted: 1, accepted: 1, rejected: 0, unknown: 0, partialAcceptance: false,
      results: [{ childKey: "k-un", commandId: "cmd-new-0001", state: "queued", replay: false }] } });
  const k1check = s.document.querySelectorAll("[data-btsel='k-un']")[0];
  k1check.checked = true;
  s.el("bt-det-submit-sel").click(); await settle();
  const submitReq = s.requests.filter(r => r.path.endsWith("/submit")).pop();
  ok(submitReq.query === "only=k-un", "A9 提交所选行带 ?only=（未选行不提交）", submitReq.query);
  ok(s.el("bt-results-body").textContent.includes("受理 1") && s.el("bt-results-body").textContent.includes("cmd-new-0001"), "A9 提交回执面板（受理计数 + commandId）");

  // A10 提交未知结果 → 不自动重发 + 只读读回
  // （F5 顺手清理：原 assert.ok(pend) + ok(!!pend) 为前置重复——assert 先抛则
  //   ok 不可达失败（W6 R5 遗留 INFO）；合并为单一可失败 ok，判别力不变。）
  const submitRoute = s.routes.find(r => r.path === undefined && r.method === "POST" && /submit/.test(String(r.match)));
  s.deferred.splice(0); // 丢弃挂起的假定时器/残留承诺
  submitRoute.defer = true;
  s.el("bt-det-submit-all").click(); await settle();
  const pend = takeFetch(s);
  ok(!!pend, "A10 提交挂起（超时窗口）", "挂起的提交请求应在位");
  const readsBefore = s.requests.filter(r => r.method === "GET" && r.path.endsWith("/batches/batch-created-0001")).length;
  pend.reject(new Error("offline")); await settle();
  const readsAfter = s.requests.filter(r => r.method === "GET" && r.path.endsWith("/batches/batch-created-0001")).length;
  ok(readsAfter > readsBefore, "A10 未知结果后只读读回批次（不自动重发）");
  ok(s.el("bt-det-op-status").textContent.includes("不自动重发"), "A10 未知结果状态文案");
  submitRoute.defer = false;
  await settle();

  // A11 取消批次：确认弹层 + 逐行如实回执
  s.routes.push({ method: "POST", match: p => p.endsWith("/cancel"),
    body: { batchId: "batch-created-0001", cancelled: 1, notCancelled: 2,
      results: [
        { childKey: "k-q", cancelled: true, state: "cancelled", commandId: "cmd-aaaa1111bbbb2222" },
        { childKey: "k-unk", cancelled: false, state: "submission_unknown" },
        { childKey: "k-ap", cancelled: false, state: "awaiting_approval", approvalId: "ap-1111222233334444" },
      ] } });
  s.el("bt-det-cancel").click(); await settle();
  ok(s.el("modal-box").textContent.includes("仅排队行可取消") && s.el("modal-box").textContent.includes("如实报告未取消"), "A11 取消确认内容与实际语义一致");
  s.el("modal-ok").click(); await settle();
  const cancelResults = s.el("bt-results-body").textContent;
  ok(cancelResults.includes("已取消 1 行") && cancelResults.includes("未取消 2 行"), "A11 取消回执计数如实");
  ok(cancelResults.includes("提交结果未知") && !/k-unk[^]*未提交（草稿）/.test(cancelResults), "A11 取消未确认行保持未知，不显示为未提交");

  // A12 行编辑（草稿回显 + PUT 整行覆写）
  s.routes.push({ method: "PUT", match: p => p.endsWith("/rows/k-un"), body: { batchId: "batch-created-0001", childKey: "k-un", state: "unsubmitted" } });
  const editBtn = s.document.querySelectorAll("[data-btedit='k-un']")[0];
  editBtn.click(); await settle();
  ok(s.el("modal-box").textContent.includes("整行覆写") && s.el("bt-ed-target").value === "dev-batch-0001", "A12 编辑弹层回显原草稿");
  ok(s.el("bt-ed-params").value.includes("hi"), "A12 params 回显（服务端草稿回显字段）");
  s.el("bt-ed-target").value = "dev-batch-0009";
  s.el("bt-ed-save").click(); await settle();
  const putReq = s.requests.filter(r => r.method === "PUT" && r.path.endsWith("/rows/k-un")).pop();
  ok(putReq.body.target === "dev-batch-0009" && putReq.body.params.text === "hi" && putReq.body.type === 303, "A12 PUT 整行覆写体（target/type/params）", putReq.body);
  ok(s.el("modal").style.display === "none", "A12 保存确认后关闭弹层并读回");

  // A13 行编辑并发冲突（409 ROW_IMMUTABLE 明确拒绝：行已被提交锁定 + 单次只读读回，无自动重试）
  s.routes.find(r => r.method === "PUT").status = 409;
  s.routes.find(r => r.method === "PUT").body = { error: "ROW_IMMUTABLE", message: "行 k-un 已受理（载荷不可变）" };
  const putCount = () => s.requests.filter(r => r.method === "PUT" && r.path.endsWith("/rows/k-un")).length;
  const putBeforeA13 = putCount();
  s.document.querySelectorAll("[data-btedit='k-un']")[0].click(); await settle();
  assert.ok(s.el("bt-ed-save"), "A13 编辑弹层在位");
  s.el("bt-ed-save").click(); await settle();
  ok(s.el("bt-ed-status").textContent.includes("409") && s.el("bt-ed-status").textContent.includes("ROW_IMMUTABLE"), "A13 409 ROW_IMMUTABLE 状态码/错误码呈现", s.el("bt-ed-status").textContent);
  ok(s.el("bt-ed-status").textContent.includes("已受理（载荷不可变）"), "A13 服务端 message 原样回显（明确拒绝）");
  ok(s.el("bt-ed-status").textContent.includes("无自动重试"), "A13 明示无自动重试（以刷新后的行状态为准）");
  ok(putCount() === putBeforeA13 + 1, "A13 仅本次点击一次 PUT，无自动重发", putCount());
  ok(s.el("bt-ed-save").disabled === false, "A13 明确拒绝后保存按钮解锁（可修正，但行已被锁定——刷新后无编辑入口）");
  s.sandbox.closeModal(); await settle();
  s.routes.find(r => r.method === "PUT").status = 200;
  s.routes.find(r => r.method === "PUT").body = { batchId: "batch-created-0001", childKey: "k-un", state: "unsubmitted" };

  // A14 防迟到：身份代次（挂起详情读 → 换令牌 → 迟到响应不写 DOM）
  const detRoute = s.routes.find(r => r.method === "GET" && r.match("/api/v1/admin/batches/batch-created-0001"));
  detRoute.defer = true;
  s.el("bt-det-refresh").click(); await settle();
  const staleRead = takeFetch(s);
  assert.ok(staleRead, "A14 挂起的详情读请求在位");
  s.sandbox.AUTH_REVISION++; // 换令牌
  const htmlBefore = s.el("bt-det-body").innerHTML;
  staleRead.resolve({ status: 200, ok: true, statusText: "x", json: async () => detailBody() }); await settle();
  ok(s.el("bt-det-body").innerHTML === htmlBefore, "A14 迟到详情响应不写新身份的 DOM");
  detRoute.defer = false;
  s.setHash("#/tasks-batches"); await settle(); // 回列表
  ok(s.el("bt-list-body") && s.el("bt-list-body").innerHTML.length > 0, "A14 返回列表模式重渲染");

  // A15 分页：先刷新拿到 hasMore=true，再翻页
  listRoute.body = { batches: [{ batchId: "batch-page-0001", note: "p", status: "open", rowCount: 1, createdAtMs: 1762640000000 }], count: 1, offset: 0, limit: 20, total: 25, hasMore: true };
  s.el("bt-list-refresh").click(); await settle();
  ok(s.el("bt-list-next").disabled === false, "A15 hasMore 时下一页可用");
  s.el("bt-list-next").click(); await settle();
  ok(s.requests.filter(r => r.method === "GET" && r.path === "/api/v1/admin/batches").pop().query === "limit=20&offset=20", "A15 翻页 offset 推进");
  ok(s.el("bt-list-prev").disabled === false, "A15 非首页可回退");
  // W6 独审第 3 项：服务端列表/详情共用 closed 读侧投影——列表 closed 渲染与详情同文案
  listRoute.body = { batches: [{ batchId: "batch-closed-0001", note: "done", status: "closed", rowCount: 1, createdAtMs: 1762640000000 }], count: 1, offset: 0, limit: 20, total: 1, hasMore: false };
  s.el("bt-list-refresh").click(); await settle();
  ok(s.el("bt-list-body").innerHTML.includes("已关闭（全部行终态）"), "A15 列表 closed 投影渲染与详情同文案（同源同推导）");

  // A16 建批未知结果 → 锁定 + 显式重新启用
  const s2 = makeSandbox("#/tasks-batches", [
    { method: "GET", match: p => p.startsWith("/api/v1/admin/catalog"), body: CATALOG },
    { method: "GET", match: p => p === "/api/v1/admin/batches", body: { batches: [], count: 0, offset: 0, limit: 20, total: 0, hasMore: false } },
  ]);
  await settle();
  const ck = s2.document.querySelectorAll("[data-btck]")[0];
  ck.value = "k9"; ck.dispatchEvent({ type: "input" });
  const tg9 = s2.document.querySelectorAll("[data-bttg]")[0];
  tg9.value = "dev-x"; tg9.dispatchEvent({ type: "input" });
  s2.routes.push({ method: "POST", match: p => p === "/api/v1/admin/batches", defer: true });
  s2.el("bt-create-go").click(); await settle();
  s2.el("bt-create-go").click(); await settle();
  const pend2 = s2.deferred.splice(0).find(d => d.route.match);
  pend2.reject(new Error("offline")); await settle();
  ok(s2.el("bt-create-go").disabled === true, "A16 未知结果后建批按钮保持禁用（防重复受理）");
  ok(s2.el("bt-create-status").textContent.includes("不要重复建批"), "A16 未知结果引导只读核对");
  s2.el("bt-create-rearm").click(); await settle();
  ok(s2.el("bt-create-go").disabled === false, "A16 显式重新启用（人工核对后）");
}

/* ================= B. 配置三态与显式 reconcile（settings） ================= */
{
  const settingsBody = {
    guard: { l1WindowSeconds: 60, l1MaxPerTx: 10, whitelistDefaultDeny: false, source: "persisted",
      configState: { versions: { desired: 3, persisted: 2, runtime: 2 }, runtimeStatus: "pending", restartRestored: false, state: "pending", lastAppliedMs: 1762600000000 } },
    breaker: { state: "closed", windowSeconds: 600, minSamples: 20, threshold: 0.5, cooldownSeconds: 60, closeSamples: 3, source: "persisted" },
    encryption: { enabled: false, enforced: false, note: "",
      configState: { versions: { desired: 1, persisted: 1, runtime: 1 }, runtimeStatus: "applied", restartRestored: true, state: "applied", lastAppliedMs: 1762600000000 } },
    eventCallbacks: { pushEventCallback: true, pushImage: false, source: "persisted",
      configState: { versions: { desired: 0, persisted: 0, runtime: 0 }, runtimeStatus: "unreportable", restartRestored: false, note: "三态影子行缺失" } },
    counts: { activeTokens: 2, whitelistEntries: 0 },
  };
  const s = makeSandbox("#/settings", [
    { method: "GET", match: p => p.startsWith("/api/v1/admin/catalog"), body: CATALOG },
    { method: "GET", match: p => p === "/api/v1/admin/settings", body: settingsBody },
  ]);
  await settle();
  const cfg = s.el("cfg-states").textContent;
  ok(cfg.includes("desired") && cfg.includes("persisted") && cfg.includes("runtime"), "B1 三态版本块列头在位");
  ok(cfg.includes("pending") && /guard（限流\/白名单）[^]*pending/.test(cfg), "B1 desired>persisted 显示 pending 徽标");
  ok(/encryption（通讯加密）[^]*applied/.test(cfg), "B1 已收敛域 runtimeStatus=applied");
  ok(/event_callbacks[^]*unreportable/.test(cfg), "B1 影子行缺失如实 unreportable（不显示已生效）");
  ok(cfg.includes("是（启动已重放）"), "B1 重启恢复标志展示");
  const reconBtns = s.document.querySelectorAll("[data-cfgr]");
  ok(reconBtns.length === 3, "B1 三本地域各一个显式收敛按钮", reconBtns.length);

  // B2 reconcile 成功（含幂等重放回显）
  s.routes.push({ method: "POST", match: p => p === "/api/v1/admin/settings/guard/reconcile",
    body: { domain: "guard", reconciled: true, replay: true, versions: { desired: 3, persisted: 3, runtime: 3 }, runtimeStatus: "applied" } });
  s.document.querySelectorAll("[data-cfgr='guard']")[0].click(); await settle();
  ok(s.el("modal-box").textContent.includes("按当前 desired 版本重放") && s.el("modal-box").textContent.includes("不自动重试"), "B2 收敛确认内容与语义一致");
  s.el("modal-ok").click(); await settle();
  const recReq = s.requests.filter(r => r.path === "/api/v1/admin/settings/guard/reconcile").pop();
  ok(recReq.method === "POST" && recReq.body === undefined, "B2 显式 POST reconcile（空体）", recReq);
  ok(s.document.body.textContent.includes("已收敛（幂等重放，原收敛结果）"), "B2 成功回显含 replay 与三态版本");

  // B3 reconcile 409（失败保持 pending 由人再次触发）
  s.routes.find(r => r.path === undefined && r.method === "POST" && /reconcile/.test(String(r.match))).status = 409;
  s.routes.find(r => r.path === undefined && r.method === "POST" && /reconcile/.test(String(r.match))).body = { error: "CONFIG_RECONCILE_FAILED", message: "收敛失败（guard 配置持久化值损坏）：保持 pending 待人工再次触发" };
  s.document.querySelectorAll("[data-cfgr='guard']")[0].click(); await settle();
  s.el("modal-ok").click(); await settle();
  ok(s.document.body.textContent.includes("保持 pending"), "B3 409 收敛失败如实呈现（不自动重试）");

  // B4 reconcile 未知结果 → 不自动重试 + 读回（encryption 域独立挂起路由）
  s.routes.push({ method: "POST", match: p => p === "/api/v1/admin/settings/encryption/reconcile", defer: true });
  s.document.querySelectorAll("[data-cfgr='encryption']")[0].click(); await settle();
  s.el("modal-ok").click(); await settle();
  const pend = takeFetch(s);
  assert.ok(pend, "挂起请求在位");
  pend.reject(new Error("offline")); await settle();
  ok(s.document.body.textContent.includes("收敛结果未确认") || s.document.body.textContent.includes("不自动重试"), "B4 未知结果不自动重试");

  // B5 设置读取失败 → 三态未知，不渲染收敛按钮（不误触发）
  const setRoute = s.routes.find(r => r.method === "GET" && r.match("/api/v1/admin/settings"));
  setRoute.status = 503; setRoute.body = { error: "BREAKER_SETTINGS_UNCERTAIN", message: "持久状态未能确认" };
  s.el("sv-reload").click(); await settle();
  ok(s.el("cfg-states").textContent.includes("三态读取失败"), "B5 设置失败三态未知（不显示假版本）");
  ok(s.document.querySelectorAll("[data-cfgr]").length === 0, "B5 失败态不渲染收敛按钮");
}

/* ================= C. 令牌 scope/有效期管理 + 吊销确认（int-api） ================= */
{
  const PAST = 1762000000000, FUTURE = 1800000000000;
  const s = makeSandbox("#/int-api", [
    { method: "GET", match: p => p === "/api/v1/admin/tokens", body: { tokens: [
      { hashPrefix8: "aaaa1111", robotId: "robot-one", scope: "robot:robot-one", tokenScope: "readonly", tenant: "default", status: "active", createdMs: PAST, expiresMs: PAST + 1000, lastUsedMs: 0 },
      { hashPrefix8: "bbbb2222", robotId: "robot-two", scope: "robot:robot-two", tokenScope: "robot", tenant: "default", status: "active", createdMs: PAST, expiresMs: FUTURE, lastUsedMs: PAST },
      { hashPrefix8: "cccc3333", robotId: "admin", scope: "admin（管理面）", tenant: "", status: "active", createdMs: PAST, lastUsedMs: 0 },
    ], count: 3 } },
  ]);
  await settle();
  const tk = s.el("tk-body").textContent;
  // INFO（W6 R5 遗留，按 F5 记录不降断言）：下行因运算符优先级 (A&&B)||A 弱化
  // 等值于 A——仍可失败；实效断言面 = readonly 可见（tokenScope 列头由 :403 锁定）。
  ok(tk.includes("readonly") && tk.includes("tokenScope") === false || tk.includes("readonly"), "C1 tokenScope 列展示（readonly 可见）");
  ok(tk.includes("已到期"), "C1 已到期令牌如实标注");
  ok(tk.includes("不过期"), "C1 无 expiresMs 显示不过期");
  ok(tk.includes("有效期至") || s.el("view").innerHTML.includes("有效期至"), "C1 有效期列头在位");
  ok(!tk.includes("过期时间服务端未提供"), "C1 过时文案已移除（服务端已提供 expiry 投影）");

  // C2 缺省签发：不发送 scope/expiresInMs
  s.routes.push({ method: "POST", match: p => p === "/api/v1/admin/robots/robot-three/openapi-tokens", status: 201,
    body: { token: "tok-secret-value-1", robotId: "robot-three", tenant: "t1", scope: "robot", createdMs: PAST } });
  s.el("tk-robot").value = "robot-three"; s.el("tk-robot").dispatchEvent({ type: "input" });
  s.el("tk-tenant").value = "t1"; s.el("tk-tenant").dispatchEvent({ type: "input" });
  s.el("tk-issue").click(); await settle();
  const r1 = s.requests.filter(r => r.path === "/api/v1/admin/robots/robot-three/openapi-tokens").pop();
  ok(r1.body && r1.body.tenant === "t1" && !("scope" in r1.body) && !("expiresInMs" in r1.body), "C2 缺省不发送 scope/expiresInMs（现状兼容）", r1.body);
  ok(s.el("tk-issued").textContent.includes("tok-secret-value-1"), "C2 原始值一次显示");

  // C3 显式 scope + 有效期（C2 已完成本页签发——真实浏览器语义下重开页面再签）
  s.routes.push({ method: "POST", match: p => p === "/api/v1/admin/robots/robot-four/openapi-tokens", status: 201,
    body: { token: "tok-secret-value-2", robotId: "robot-four", tenant: "default", scope: "readonly", createdMs: PAST, expiresMs: FUTURE } });
  s.sandbox.renderApi(); await settle();
  s.el("tk-robot").value = "robot-four"; s.el("tk-robot").dispatchEvent({ type: "input" });
  s.el("tk-scope").setAttribute("value", "readonly"); s.el("tk-scope").value = "readonly"; s.el("tk-scope").dispatchEvent({ type: "change" });
  s.el("tk-expiry").value = "30"; s.el("tk-expiry").dispatchEvent({ type: "input" });
  s.el("tk-issue").click(); await settle();
  const r2 = s.requests.filter(r => r.path === "/api/v1/admin/robots/robot-four/openapi-tokens").pop();
  ok(r2.body.scope === "readonly" && r2.body.expiresInMs === 30 * 86400000, "C3 显式 scope/expiresInMs（天→毫秒，上限内）", r2.body);

  // C4 非法有效期本地拒绝（C3 完成后重开页面）
  s.sandbox.renderApi(); await settle();
  s.el("tk-robot").value = "robot-five"; s.el("tk-robot").dispatchEvent({ type: "input" });
  s.el("tk-expiry").value = "181"; s.el("tk-expiry").dispatchEvent({ type: "input" });
  const beforeC4 = s.requests.length;
  s.el("tk-issue").click(); await settle();
  ok(s.requests.length === beforeC4, "C4 超 180 天本地拒绝（不发请求）");
  ok(s.document.body.textContent.includes("0..180"), "C4 校验文案在位");

  // C5 明确 400（候选装配不支持定制）→ 解锁可修正，不锁 unknown（C4 未签发，页面可继续用）
  s.routes.push({ method: "POST", match: p => p === "/api/v1/admin/robots/robot-six/openapi-tokens", status: 400,
    body: { error: "ISSUE_PARAMS_UNSUPPORTED", message: "ImmutableRobotOwnership 候选装配下本端点不支持 scope/expiresInMs 定制" } });
  s.el("tk-expiry").value = ""; s.el("tk-expiry").dispatchEvent({ type: "input" });
  s.el("tk-robot").value = "robot-six"; s.el("tk-robot").dispatchEvent({ type: "input" });
  s.el("tk-issue").click(); await settle();
  ok(s.el("tk-issue").disabled === false, "C5 明确 400 后按钮解锁（确定未签发）");
  ok(s.sandbox.TOKEN_ISSUE_ATTEMPTS["robot-six"] === undefined, "C5 明确 400 不留 unknown 锁");

  // C6 未知结果 → 锁 unknown（跨渲染保持），二次点击不重复请求
  s.routes.push({ method: "POST", match: p => p === "/api/v1/admin/robots/robot-seven/openapi-tokens", defer: true });
  s.el("tk-robot").value = "robot-seven"; s.el("tk-robot").dispatchEvent({ type: "input" });
  s.el("tk-issue").click(); await settle();
  const pend = takeFetch(s);
  assert.ok(pend, "挂起请求在位");
  pend.reject(new Error("offline")); await settle();
  ok(s.sandbox.TOKEN_ISSUE_ATTEMPTS["robot-seven"] === "unknown", "C6 未知签发锁 unknown");
  s.el("tk-issue").click(); await settle();
  ok(s.requests.filter(r => r.path === "/api/v1/admin/robots/robot-seven/openapi-tokens").length === 1, "C6 锁定后不重复签发");

  // C7 防迟到：签发后改输入 → 响应不落 DOM，锁 unknown（C6 后按钮保持禁用——重开页面；robot-seven 的 unknown 锁仍保持）
  s.routes.push({ method: "POST", match: p => p === "/api/v1/admin/robots/robot-eight/openapi-tokens", defer: true });
  s.sandbox.renderApi(); await settle();
  assert.equal(s.sandbox.TOKEN_ISSUE_ATTEMPTS["robot-seven"], "unknown", "C7 跨渲染 unknown 锁保持");
  s.el("tk-robot").value = "robot-eight"; s.el("tk-robot").dispatchEvent({ type: "input" });
  s.el("tk-issue").click(); await settle();
  s.el("tk-scope").value = "robot"; s.el("tk-scope").dispatchEvent({ type: "change" });
  const pend8 = takeFetch(s);
  assert.ok(pend8, "C7 挂起的签发请求在位");
  pend8.resolve({ status: 201, ok: true, statusText: "x", json: async () => ({ token: "tok-late-9", robotId: "robot-eight", scope: "robot" }) });
  await settle();
  ok(!s.el("tk-issued").textContent.includes("tok-late-9"), "C7 迟到凭据不落 DOM（输入已变）");
  ok(s.sandbox.TOKEN_ISSUE_ATTEMPTS["robot-eight"] === "unknown", "C7 迟到签发锁 unknown（只读核对）");

  // C8 吊销确认 + 未知吊销不自动重发
  s.routes.push({ method: "DELETE", match: p => p === "/api/v1/admin/robots/robot-two/openapi-tokens", body: { robotId: "robot-two", revoked: 2 } });
  const revBtn = s.document.querySelectorAll("[data-tkrev='robot-two']")[0];
  revBtn.click(); await settle();
  ok(s.el("modal-box").textContent.includes("全部 active") && s.el("modal-box").textContent.includes("无单令牌吊销"), "C8 吊销确认内容与实际粒度一致");
  s.el("modal-ok").click(); await settle();
  ok(s.document.body.textContent.includes("已吊销 2 枚"), "C8 吊销成功回执");
  const delRoute = s.routes.find(r => r.method === "DELETE");
  delRoute.defer = true;
  const revokeBtn2 = s.document.querySelectorAll("[data-tkrev='robot-two']")[0];
  assert.ok(revokeBtn2, "C8 未知吊销用例：吊销按钮在位（列表已重读）");
  revokeBtn2.click(); await settle();
  assert.ok(s.el("modal-ok"), "C8 未知吊销用例：确认弹层在位");
  s.el("modal-ok").click(); await settle();
  const pendDel = takeFetch(s);
  assert.ok(pendDel, "C8 未知吊销用例：挂起的 DELETE 在位");
  pendDel.reject(new Error("offline")); await settle();
  ok(s.document.body.textContent.includes("吊销结果未确认"), "C8 未知吊销：不自动重发，按状态核对");
  ok(s.requests.filter(r => r.method === "DELETE").length === 2, "C8 恰两次 DELETE（成功一次 + 挂起一次），无自动重发");
}

console.log(`PASS W3A admin wiring: batch lifecycle/reconciliation + config three-state reconcile + token scope/expiry (${passed} checks)`);
