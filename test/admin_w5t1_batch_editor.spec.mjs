/* W5-T1（M3-1 批量编辑器）管理台锁面：建批编辑器就地校验态/重复行确认/提交门、
 * 详情行内编辑+删行（If-Match 草稿版本乐观锁 + 409「刷新/放弃」两键）、七桶摘要、
 * 变参 409 确认面、断网恢复处置（?row= 深链 + 复制参数去新批次 + 禁存储正文）、
 * 选择保持、队列页 If-Match/batchId 联动。
 * 复用 admin_consistency_matrix.spec.mjs 的 makeDom（同 admin_w3a_batch_config_token
 * .spec.mjs 提取法）；fetch 路由额外记录请求头（If-Match 断言）。合成响应镜像
 * 真实服务端形状（batches_admin.go：GET 聚合读 draftRevision 投影 / DELETE 行
 * 200{childKey,state:deleted,rowCount,draftRevision} / 409 REVISION_CONFLICT
 * {error,message,batchId,draftRevision,rowCount,status}）。No browser or
 * real-server claim here; browser E2E 另见 test/e2e/run_w5t1_batch_editor_e2e.py。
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

// —— 复用一致性矩阵的 DOM 事实源（单一实现；与 W3A spec 同提取法）——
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
    .replace("set value(value) { this.value = String(value);", "set value(value) { this._value = String(value);");
assert.ok(domHelpers.includes("function makeDom") && domHelpers.includes("querySelectorAll"), "makeDom slice incomplete");
const makeDomFactory = new Function(domHelpers + "\nreturn makeDom;")();
const settle = async () => { for (let i = 0; i < 12; i++) await new Promise(resolve => setImmediate(resolve)); };
const takeFetch = box => { const all = box.deferred.splice(0); return all.find(d => typeof d.reject === "function" && d.route && d.route.method); };

let passed = 0;
function ok(cond, label, detail) { assert.ok(cond, `${label}${detail === undefined ? "" : " ← " + JSON.stringify(detail)}`); passed++; }

// —— 可编程 fetch 路由（含请求头记录——If-Match 断言）——
function makeSandbox(initialHash, routes = []) {
  const { document, ids } = makeDomFactory(html.slice(0, html.indexOf("<script>")));
  const requests = [];
  const deferred = [];
  const listeners = new Map();
  const storage = new Map();
  const storagePuts = [];
  const clockNow = 1762650000000;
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
    localStorage: { getItem: k => storage.get(k) ?? null, setItem: (k, v) => { storagePuts.push(["local", k, String(v)]); storage.set(k, String(v)); }, removeItem: k => storage.delete(k) },
    sessionStorage: { getItem: k => storage.get("ss:" + k) ?? null, setItem: (k, v) => { storagePuts.push(["session", k, String(v)]); storage.set("ss:" + k, String(v)); }, removeItem: k => storage.delete("ss:" + k) },
    Date: class extends Date { static now() { return clockNow; } },
    fetch(url, options) {
      const u = String(url);
      const pathOnly = u.split("?")[0];
      const method = (options && options.method) || "GET";
      let body;
      if (options && options.body !== undefined) { try { body = JSON.parse(options.body); } catch (_) { body = options.body; } }
      requests.push({ method, path: pathOnly, query: u.includes("?") ? u.slice(u.indexOf("?") + 1) : "", body, headers: (options && options.headers) || {} });
      const route = routes.find(r => r.method === method && r.match(pathOnly));
      if (route) {
        if (route.defer) return new Promise((resolve, reject) => deferred.push({ route, resolve, reject }));
        const status = route.status ?? 200;
        return Promise.resolve({ status, ok: status >= 200 && status < 300, statusText: "synthetic",
          json: async () => JSON.parse(JSON.stringify(typeof route.body === "function" ? route.body() : route.body ?? {})) });
      }
      return Promise.reject(new Error("w5t1 spec: unexpected endpoint " + method + " " + u));
    },
    setTimeout: fn => { deferred.push({ route: { label: "timer" }, resolve: fn }); return deferred.length; },
    clearTimeout: () => {}, setInterval: () => 1, clearInterval: () => {},
    addEventListener: (kind, fn) => listeners.set(kind, fn),
    AbortController, URL, URLSearchParams, Math, JSON, Promise, Object, Array, String, Number, Boolean, RegExp, Error, isFinite, parseInt, parseFloat,
  };
  sandbox.window = sandbox; sandbox.globalThis = sandbox; sandbox.window.__lastSync = 0;
  vm.createContext(sandbox);
  vm.runInContext(script, sandbox, { filename: "actual-admin#w5t1" });
  const el = id => document.getElementById(id);
  const setHash = h => { sandbox.location.hash = h; listeners.get("hashchange")?.(); };
  // modal 内按文案找按钮（动态 id 不可锚定——makeDom 属性选择器不支持前缀匹配）
  const modalBtn = prefix => (document.getElementById("modal-box")?.querySelectorAll("button") || [])
    .find(b => String(b.textContent).trim().indexOf(prefix) === 0);
  return { sandbox, document, ids, el, requests, routes, deferred, setHash, modalBtn, storagePuts, tick: () => deferred.splice(0).forEach(d => d.route && d.route.label === "timer" && 0) };
}

// 目录含 required/schema（218 缺 fileType 是图05 的红框样例；303 无必填）
const CATALOG = {
  commands: [
    { type: 303, name: "接口连通测试", risk: "L0", required: [] },
    { type: 218, name: "推送文件", risk: "L0", required: ["titleList", "objectName", "fileUrl", "fileType"],
      schema: { required: { titleList: "array", objectName: "string", fileUrl: "string", fileType: "string" } } },
    { type: 203, name: "发送文本消息", risk: "L0", required: ["titleList", "receivedContent"] },
  ],
  statusLegend: {}, riskLegend: {},
};

/* ================= D. 建批编辑器（就地校验态 / 重复行 / 提交门） ================= */
{
  const s = makeSandbox("#/tasks-batches", [
    { method: "GET", match: p => p.startsWith("/api/v1/admin/catalog"), body: CATALOG },
    { method: "GET", match: p => p === "/api/v1/admin/batches", body: { batches: [], count: 0, offset: 0, limit: 20, total: 0, hasMore: false } },
  ]);
  await settle();
  // D1 就地校验态：默认行 target 缺失 → errline + 创建禁用（不发请求）。
  ok(s.el("bt-gate-status").textContent.includes("创建已禁用"), "D1 缺 target → 门禁文案「创建已禁用」");
  ok(s.el("bt-gate-status").textContent.includes("target 必填"), "D1 就地错误含具体原因（不压成一块）");
  ok(s.el("bt-create-go").disabled === true, "D1 invalid 行在 → 创建按钮禁用");
  ok(s.el("bt-draft-body").textContent.includes("拒收"), "D1 无效草稿显示中文拒收徽标");
  ok(!s.el("bt-draft-body").textContent.includes("invalid"), "D1 无效草稿不泄露英文状态");
  const before = s.requests.length;
  s.el("bt-create-go").click(); await settle();
  ok(s.requests.length === before, "D1 禁用态点击不发 POST", s.requests.length);

  // D1b 目录 required 就地校验：218 缺 fileType（图05 第 2 行红框样例）。
  const ck0 = s.document.querySelectorAll("[data-btck]")[0];
  ck0.value = "k218"; ck0.dispatchEvent({ type: "input" });
  const tg0 = s.document.querySelectorAll("[data-bttg]")[0];
  tg0.value = "dev-218-0001"; tg0.dispatchEvent({ type: "input" });
  const ty0 = s.document.querySelectorAll("[data-bttype]")[0];
  ty0.value = "218"; ty0.dispatchEvent({ type: "change" });
  const pa0 = s.document.querySelectorAll("[data-btpa]")[0];
  pa0.value = '{"titleList":["成员甲"],"objectName":"a.bin","fileUrl":"https://x/f"}'; pa0.dispatchEvent({ type: "input" });
  ok(s.el("bt-gate-status").textContent.includes("fileType"), "D1b 218 缺 fileType 就地提示（目录 required 第一真相）");
  ok(s.document.getElementById("bt-draft-body").textContent.includes("缺少必填参数"), "D1b 行内 errline 就地显示");
  ok(s.el("bt-create-go").disabled === true, "D1b 缺必填行在 → 创建禁用");
  pa0.value = '{"titleList":["成员甲"],"objectName":"a.bin","fileUrl":"https://x/f","fileType":"*"}'; pa0.dispatchEvent({ type: "input" });
  ok(s.el("bt-create-go").disabled === false, "D1b 补齐必填 → 创建解锁（ready）");
  ok(s.document.getElementById("bt-draft-body").textContent.includes("ready"), "D1b 校验态 ready 徽标");

  // D2 重复行确认（同目标+类型+参数，不同 childKey）：检测→确认面→合并/保留。
  s.el("bt-draft-add").click(); await settle();
  const rowInputs = s.document.querySelectorAll("[data-btck]");
  rowInputs[1].value = "k-dup"; rowInputs[1].dispatchEvent({ type: "input" });
  const tg1 = s.document.querySelectorAll("[data-bttg]")[1];
  tg1.value = "dev-218-0001"; tg1.dispatchEvent({ type: "input" });
  const ty1 = s.document.querySelectorAll("[data-bttype]")[1];
  ty1.value = "218"; ty1.dispatchEvent({ type: "change" });
  const pa1 = s.document.querySelectorAll("[data-btpa]")[1];
  pa1.value = '{"titleList":["成员甲"],"objectName":"a.bin","fileUrl":"https://x/f","fileType":"*"}'; pa1.dispatchEvent({ type: "input" });
  ok(s.document.getElementById("bt-draft-body").textContent.includes("与第 1 行重复"), "D2 重复行就地标记（与第 1 行重复）");
  ok(s.document.getElementById("bt-draft-body").textContent.includes("重复行"), "D2 重复行校验态徽标");

  // D2b 合并重复行 → 只剩 1 行并直接 POST。
  s.routes.push({ method: "POST", match: p => p === "/api/v1/admin/batches", status: 201,
    body: { batchId: "batch-d2merge-0001", status: "open", rowCount: 1, rows: [{ childKey: "k218", state: "unsubmitted" }] } });
  s.el("bt-create-go").click(); await settle();
  ok(s.el("modal-box").textContent.includes("合并重复行"), "D2b 重复行确认面（合并/保留两选项）");
  ok(s.el("modal-box").textContent.includes("不会自动去重"), "D2b 确认面明示不自动重复发送（服务端不会自动去重）");
  s.modalBtn("合并重复行").click(); await settle();
  const post = s.requests.filter(r => r.method === "POST" && r.path === "/api/v1/admin/batches").pop();
  ok(post && post.body.rows.length === 1 && post.body.rows[0].childKey === "k218", "D2b 合并=删除后继行后建批（单行）", post && post.body);
}

{
  // D2c 保留两行（需确认）：显式确认后两行都发。
  const s = makeSandbox("#/tasks-batches", [
    { method: "GET", match: p => p.startsWith("/api/v1/admin/catalog"), body: CATALOG },
    { method: "GET", match: p => p === "/api/v1/admin/batches", body: { batches: [], count: 0, offset: 0, limit: 20, total: 0, hasMore: false } },
  ]);
  await settle();
  const fill = (i, key) => {
    const ck = s.document.querySelectorAll("[data-btck]")[i];
    ck.value = key; ck.dispatchEvent({ type: "input" });
    const tg = s.document.querySelectorAll("[data-bttg]")[i];
    tg.value = "dev-keep-0001"; tg.dispatchEvent({ type: "input" });
    const ty = s.document.querySelectorAll("[data-bttype]")[i];
    ty.value = "303"; ty.dispatchEvent({ type: "change" });
    const pa = s.document.querySelectorAll("[data-btpa]")[i];
    pa.value = '{"text":"同文"}'; pa.dispatchEvent({ type: "input" });
  };
  fill(0, "k-a");
  s.el("bt-draft-add").click(); await settle();
  fill(1, "k-b");
  s.routes.push({ method: "POST", match: p => p === "/api/v1/admin/batches", status: 201,
    body: { batchId: "batch-d2keep-0001", status: "open", rowCount: 2, rows: [] } });
  s.el("bt-create-go").click(); await settle();
  s.modalBtn("保留两行").click(); await settle();
  const post = s.requests.filter(r => r.method === "POST" && r.path === "/api/v1/admin/batches").pop();
  ok(post && post.body.rows.length === 2, "D2c 保留两行（已确认）→ 两行都建批（不自动去重）", post && post.body.rows.length);
}

/* ================= E. 详情：行内编辑 / 删行 / If-Match / 七桶 / 断网恢复 ================= */
const DREV1 = "1111aaaa2222bbbb", DREV2 = "cccc3333dddd4444";
function detailBody(rows, over) {
  return Object.assign({
    batchId: "batch-w5t1-000000000001", note: "编辑器", status: "open", rowCount: rows.length,
    createdAtMs: 1762640000000, draftRevision: DREV1,
    noteSemantics: "逐行独立受理",
    summary: { succeeded: 1, failed: 1, unknown: 1, queued: 1, awaitingApproval: 1, unsubmitted: 1, inFlight: 1 },
    rows,
  }, over || {});
}
const DETAIL_ROWS = [
  { childKey: "k-edit", target: "dev-e-0001", type: 303, dryRun: false, params: { text: "hi" }, state: "unsubmitted" },
  { childKey: "k-del", target: "dev-e-0002", type: 303, dryRun: false, params: {}, state: "unsubmitted" },
  { childKey: "k-adm", target: "dev-e-0003", type: 303, dryRun: false, state: "queued", commandId: "cmd-aaaa1111bbbb2222" },
  { childKey: "k-unk", target: "dev-e-0004", type: 303, dryRun: false, state: "submission_unknown", submittedMs: 1762640500000 },
];
{
  const s = makeSandbox("#/tasks-batches?id=batch-w5t1-000000000001", [
    { method: "GET", match: p => p.startsWith("/api/v1/admin/catalog"), body: CATALOG },
    { method: "GET", match: p => p.startsWith("/api/v1/admin/batches/batch-w5t1-000000000001"), body: () => detailBody(DETAIL_ROWS) },
  ]);
  await settle();
  const B = "batch-w5t1-000000000001";

  // E1 七桶摘要全渲染（D-DEL-6）：七键各一，未知与失败分离、在途独立于排队。
  const sum = s.el("bt-det-summary").textContent;
  ["成功", "失败（含拒收/超期/取消）", "未知（受理/执行）", "待审批", "排队/受理中", "在途（已下发/确认/执行）", "未提交"].forEach(function (label) {
    ok(sum.includes(label), "E1 七桶标签渲染：" + label);
  });
  const sumRows = s.el("bt-det-summary").querySelectorAll(".kvrow");
  ok(sumRows.length === 7, "E1 摘要恰七桶（不多不少）", sumRows.length);
  ok(s.el("bt-det-summary").parentNode.textContent.includes("未知不并入失败"), "E1 七桶口径注记（未知不并入失败/在途独立）");

  // E2 草稿版本投影 + 队列联动入口。
  ok(s.el("bt-det-drev").textContent.includes(DREV1), "E2 GET 聚合读 draftRevision 投影展示");
  ok(s.document.getElementById("view").innerHTML.includes("tasks-queue?batchId=" + B), "E2 队列视图联动（?batchId= 深链）");
  ok(s.el("bt-det-del-sel") && s.el("bt-det-selall"), "E2 删除所选/全选控件在位");

  // E3 已受理行无删行按钮；草稿行有 行内编辑/删行。
  const hasBtn = (attr, key) => new RegExp("<button[^>]*" + attr + "=['\"]" + key + "['\"]").test(s.el("bt-det-body").innerHTML);
  ok(!hasBtn("data-btdelrow", "k-adm") && !hasBtn("data-btdelrow", "k-unk"), "E3 已受理/未知行无删行按钮（不可删）");
  ok(hasBtn("data-btdelrow", "k-del") && hasBtn("data-btinline", "k-edit"), "E3 草稿行有 删行 + 行内编辑");

  // E4 行内编辑：PUT 携 If-Match = 最新 draftRevision；成功读回。
  s.routes.push({ method: "PUT", match: p => p.endsWith("/rows/k-edit"),
    body: { batchId: B, childKey: "k-edit", state: "unsubmitted" } });
  s.document.querySelectorAll("[data-btinline='k-edit']")[0].click(); await settle();
  ok(s.el("bt-ie-target") && s.el("bt-ie-params"), "E4 行内编辑输入在位（整行覆写）");
  ok(String(s.el("bt-ie-params").value).includes("hi"), "E4 行内编辑回显原草稿 params");
  s.el("bt-ie-target").value = "dev-e-0009";
  s.el("bt-ie-save").click(); await settle();
  const put = s.requests.filter(r => r.method === "PUT" && r.path.endsWith("/rows/k-edit")).pop();
  ok(put && put.headers["If-Match"] === DREV1, "E4 PUT 携 If-Match 草稿版本", put && put.headers);
  ok(put && put.body.target === "dev-e-0009" && put.body.params.text === "hi", "E4 PUT 整行覆写体（target/params）", put && put.body);

  // E5 删行：确认 → DELETE 携 If-Match；成功读回。
  s.routes.push({ method: "DELETE", match: p => p.endsWith("/rows/k-del"),
    body: { batchId: B, childKey: "k-del", state: "deleted", rowCount: 3, draftRevision: DREV2 } });
  s.document.querySelectorAll("[data-btdelrow='k-del']")[0].click(); await settle();
  ok(s.el("modal-box").textContent.includes("owner 审计"), "E5 删行确认面（owner 审计同事务说明）");
  s.el("modal-ok").click(); await settle();
  const del = s.requests.filter(r => r.method === "DELETE" && r.path.endsWith("/rows/k-del")).pop();
  ok(del && del.headers["If-Match"] === DREV1, "E5 DELETE 携 If-Match 草稿版本", del && del.headers);
  ok(s.requests.some(r => r.method === "GET" && r.path.includes("/batches/" + B)), "E5 删行后只读读回");

  // E6 409 两键面板：行内编辑撞过期草稿版本 → 刷新/放弃（本地编辑保留，不静默覆盖）。
  const putRoute = s.routes.find(r => r.method === "PUT");
  putRoute.status = 409;
  putRoute.body = { error: "REVISION_CONFLICT", message: "批次草稿已被其他操作变更（draftRevision=" + DREV2 + "，rowCount=4）", batchId: B, draftRevision: DREV2, rowCount: 4, status: "open" };
  s.document.querySelectorAll("[data-btinline='k-edit']")[0].click(); await settle();
  s.el("bt-ie-target").value = "dev-e-local-edit";
  const putCount = () => s.requests.filter(r => r.method === "PUT" && r.path.endsWith("/rows/k-edit")).length;
  const before6 = putCount();
  s.el("bt-ie-save").click(); await settle();
  ok(s.el("bt-ie-status").textContent.includes("REVISION_CONFLICT"), "E6 409 行内提示");
  const conflictBox = s.el("bt-ie-conf");
  ok(conflictBox.textContent.includes("刷新（读取最新状态，保留本地编辑）") && conflictBox.textContent.includes("放弃（丢弃本地编辑，不写入）"), "E6 「刷新/放弃」两键面板在位（行内渲染）");
  ok(conflictBox.textContent.includes(DREV2) && conflictBox.textContent.includes("4"), "E6 快照呈现最新草稿版本/行数");
  // 放弃 → 不再 PUT，本地编辑丢弃，读回。
  const discardBtn = (conflictBox.querySelectorAll("button") || []).find(b => String(b.textContent).indexOf("放弃") === 0);
  ok(!!discardBtn, "E6 放弃按钮可定位");
  discardBtn.click(); await settle();
  ok(putCount() === before6 + 1, "E6 放弃后无自动重试（仅本次保存一次 PUT）", putCount());
  ok(!s.el("bt-ie-target"), "E6 放弃后行内编辑关闭（丢弃本地编辑）");
  s.routes.find(r => r.method === "PUT").status = 200;
  s.routes.find(r => r.method === "PUT").body = { batchId: B, childKey: "k-edit", state: "unsubmitted" };

  // E7 选择保持：勾选两行 → 刷新重绘 → 仍勾选；全选批量。
  const checks = () => s.document.querySelectorAll("[data-btsel]");
  checks()[0].checked = true; checks()[0].dispatchEvent({ type: "change" });
  checks()[1].checked = true; checks()[1].dispatchEvent({ type: "change" });
  s.el("bt-det-refresh").click(); await settle();
  const afterChecks = s.document.querySelectorAll("[data-btsel]");
  ok(afterChecks[0].checked === true && afterChecks[1].checked === true, "E7 重绘后选择保持（按 childKey）");
  ok(afterChecks[2].checked !== true, "E7 未选行不受影响");
  s.el("bt-det-selall").click(); await settle();
  const selAllChecks = s.document.querySelectorAll("[data-btsel]");
  ok(selAllChecks[0].checked && selAllChecks[1].checked, "E7 全选草稿行（可选行勾选）");

  // E8 断网恢复深链 ?row=：未知行高亮 + 对账卡处置按钮（刷新查回/复制参数）。
  s.setHash("#/tasks-batches?id=batch-w5t1-000000000001&row=k-unk"); await settle();
  const rowHtml = s.el("bt-det-body").innerHTML.split("<tr>").filter(c => c.includes("k-unk"))[0] || "";
  ok(rowHtml.includes("outline"), "E8 ?row= 深链高亮定位（batchId+childKey 找回）", rowHtml.slice(0, 120));
  ok(s.el("bt-recon-body").textContent.includes("复制参数去新批次"), "E8 对账卡处置动作（复制参数去新批次）");
  ok(s.el("bt-recon-body").textContent.includes("不会自动重新 Submit"), "E8 claim 纪律文案保持（不自动 Submit）");

  // E9 复制参数去新批次：带回建批表单（新 childKey 待确认）；零 Web 存储写入。
  const storageCount = s.storagePuts.length;
  s.document.querySelectorAll("[data-btcopyrow]")[0].click(); await settle();
  ok(s.sandbox.location.hash === "#/tasks-batches", "E9 复制处置跳建批表单");
  ok(s.document.getElementById("bt-draft-body").innerHTML.includes("row-new-1"), "E9 行参数带入（新 childKey 由提交方确认）");
  ok(s.document.getElementById("bt-gate-status").textContent.includes("不会自动发送"), "E9 带入明示不自动发送");
  const ck = s.document.querySelectorAll("[data-btck]")[0];
  ck.value = "row-new-1"; ck.dispatchEvent({ type: "input" });
  const tg = s.document.querySelectorAll("[data-bttg]")[0];
  ok(String(tg.value).includes("dev-e-0004"), "E9 带入行目标回显（对账行原参数）");
  ok(s.storagePuts.length === storageCount, "E9 全程零 localStorage/sessionStorage 写入（禁存正文/联系人/令牌）", s.storagePuts.slice(-3));

  // E10 提交门（详情）：缺必填草稿行 → 显式确认「仅提交有效行」=?only= 有效集。
  const s2rows = [
    { childKey: "v-ok", target: "dev-g-0001", type: 303, dryRun: false, params: { a: 1 }, state: "unsubmitted" },
    { childKey: "v-bad", target: "dev-g-0002", type: 218, dryRun: false, params: { titleList: ["x"] }, state: "unsubmitted" },
  ];
  const s2 = makeSandbox("#/tasks-batches?id=batch-gate-0000000001", [
    { method: "GET", match: p => p.startsWith("/api/v1/admin/catalog"), body: CATALOG },
    { method: "GET", match: p => p.startsWith("/api/v1/admin/batches/batch-gate-0000000001"), body: () => detailBody(s2rows, { batchId: "batch-gate-0000000001" }) },
  ]);
  await settle();
  ok(s2.el("bt-det-body").textContent.includes("缺必填"), "E10 缺必填行就地 errline（详情行就绪校验）");
  s2.routes.push({ method: "POST", match: p => p.includes("/submit"), body: { batchId: "batch-gate-0000000001", status: "submitted", attempted: 1, accepted: 1, rejected: 0, unknown: 0, partialAcceptance: false, results: [{ childKey: "v-ok", commandId: "cmd-ok-0001", state: "queued", replay: false }] } });
  s2.el("bt-det-submit-all").click(); await settle();
  ok(s2.el("modal-box").textContent.includes("仅提交有效行"), "E10 提交门确认面（显式选择行集合）");
  ok(s2.el("modal-box").textContent.includes("未提交 ≠ 失败"), "E10 未提交行计数口径文案（I-4 呈报值）");
  s2.el("modal-ok").click(); await settle();
  const sub = s2.requests.filter(r => r.path.includes("/submit")).pop();
  ok(sub && sub.query === "only=v-ok", "E10 确认后 ?only= 仅有效行", sub && sub.query);

  // E11 变参 409 确认面：拒收行消息含「幂等键冲突/同键变参」→ 二选一处置，不自动重发。
  const s3rows = [{ childKey: "k-var", target: "dev-v-0001", type: 303, dryRun: false, params: {}, state: "unsubmitted" }];
  const s3 = makeSandbox("#/tasks-batches?id=batch-var-0000000001", [
    { method: "GET", match: p => p.startsWith("/api/v1/admin/catalog"), body: CATALOG },
    { method: "GET", match: p => p.startsWith("/api/v1/admin/batches/batch-var-0000000001"), body: () => detailBody(s3rows, { batchId: "batch-var-0000000001" }) },
  ]);
  await settle();
  s3.routes.push({ method: "POST", match: p => p.includes("/submit"), body: { batchId: "batch-var-0000000001", status: "open", attempted: 1, accepted: 0, rejected: 1, unknown: 0, partialAcceptance: false,
    results: [{ childKey: "k-var", state: "rejected", message: "scheduler: 幂等键冲突：同键变参（409 IDEMPOTENCY_CONFLICT）：key=default|batch.row|batch-var:k-var" }] } });
  s3.el("bt-det-submit-all").click(); await settle();
  const res = s3.el("bt-results-body").textContent;
  ok(res.includes("变参冲突确认"), "E11 变参 409 确认面渲染");
  ok(res.includes("不自动重发") && res.includes("不自动换键"), "E11 明示不自动重发/不自动换键");
  ok(s3.el("bt-results-body").innerHTML.includes("data-btvarkeep") && s3.el("bt-results-body").innerHTML.includes("data-btvarnew"), "E11 二选一处置按钮（按原指令继续/换新 childKey）");
  s3.document.querySelectorAll("[data-btvarnew]")[0].click(); await settle();
  ok(s3.sandbox.location.hash === "#/tasks-batches", "E11 换新 childKey → 建批表单（复制行参数）");
  ok(String(s3.document.querySelectorAll("[data-bttg]")[0].value).includes("dev-v-0001"), "E11 变参行参数带入建批表单");
}

/* ================= F. 队列页 If-Match + batchId 联动（I-3） ================= */
{
  const s = makeSandbox("#/tasks-queue?batchId=batch-qq-00000000001", [
    { method: "GET", match: p => p.startsWith("/api/v1/admin/catalog"), body: CATALOG },
    { method: "GET", match: p => p.startsWith("/api/v1/admin/devices"), body: { devices: [] } },
    { method: "GET", match: p => p === "/api/v1/admin/queue", body: { queue: [
      { commandId: "cmd-q1-00000000000001", target: "dev-q-0001", type: 303, riskClass: "L0", position: 1, createdAtMs: 1762640000000, revision: 3, sortKey: 0, batchId: "batch-qq-00000000001", childKey: "r1" },
      { commandId: "cmd-q2-00000000000002", target: "dev-q-0001", type: 303, riskClass: "L0", position: 2, createdAtMs: 1762640100000, revision: 1, sortKey: 0 },
    ], count: 2 } },
  ]);
  await settle();
  // F1 batchId 过滤消费：请求带 ?batchId=、过滤 chip、行内批次链接。
  const qReq = s.requests.filter(r => r.path === "/api/v1/admin/queue").pop();
  ok(qReq && qReq.query.includes("batchId=batch-qq-00000000001"), "F1 队列页消费 ?batchId= 过滤", qReq && qReq.query);
  ok(s.el("q-batchfilter").textContent.includes("批次过滤"), "F1 批次过滤 chip 在位");
  ok(s.el("queue-body").innerHTML.includes("tasks-batches?id=batch-qq-00000000001"), "F1 行投影批次链接（batchId/childKey 消费）");
  ok(s.el("queue-body").innerHTML.includes("r1"), "F1 行投影 childKey 消费");
  const nonBatch = s.el("queue-body").innerHTML.split("data-qrow=").filter(c => c.includes("cmd-q2"))[0] || "";
  ok(!nonBatch.includes("批次 <a"), "F1 非批量行零值不投影批次列（现状兼容）", nonBatch.slice(0, 80));

  // F2 移到队首携 If-Match: <revision>；过期 → 409 快照「刷新/放弃」两键，不静默覆盖。
  s.routes.push({ method: "POST", match: p => p.endsWith("/priority"), status: 409,
    body: { error: "REVISION_CONFLICT", message: "该行已被其他操作变更（revision=5；请刷新后重试，本地编辑已保留）", commandId: "cmd-q1-00000000000001", state: "queued", revision: 5, sortKey: -1 } });
  s.document.querySelectorAll("[data-prio]")[0].click(); await settle();
  const priReq = s.requests.filter(r => r.path.endsWith("/priority")).pop();
  ok(priReq && priReq.headers["If-Match"] === "3", "F2 移到队首携 If-Match: <revision>", priReq && priReq.headers);
  ok(s.el("modal-box").textContent.includes("REVISION_CONFLICT"), "F2 409 冲突面板（队列行快照）");
  ok(s.el("modal-box").textContent.includes("刷新（读取最新状态，保留本地编辑）"), "F2 两键=刷新/放弃");
  ok(s.el("modal-box").textContent.includes("5"), "F2 快照呈现最新 revision");
  const priCount = () => s.requests.filter(r => r.path.endsWith("/priority")).length;
  const beforeF = priCount();
  const discardBtn = (s.el("modal-box").querySelectorAll("button") || []).find(b => String(b.textContent).indexOf("放弃") === 0);
  discardBtn.click(); await settle();
  ok(priCount() === beforeF, "F2 放弃后无自动重试");
  // F3 刷新键 → 重读队列。
  const readsBefore = s.requests.filter(r => r.method === "GET" && r.path === "/api/v1/admin/queue").length;
  s.document.querySelectorAll("[data-prio]")[0].click(); await settle();
  const refreshBtn = (s.el("modal-box").querySelectorAll("button") || []).find(b => String(b.textContent).indexOf("刷新") === 0);
  refreshBtn.click(); await settle();
  const readsAfter = s.requests.filter(r => r.method === "GET" && r.path === "/api/v1/admin/queue").length;
  ok(readsAfter > readsBefore, "F3 刷新键触发队列重读");
  // F4 取消待执行也携 If-Match。
  s.routes.push({ method: "DELETE", match: p => p.endsWith("/queue/cmd-q2-00000000000002"), body: { commandId: "cmd-q2-00000000000002", status: "cancelled" } });
  const rmBtns = s.document.querySelectorAll("[data-rm]");
  const rmQ2 = Array.prototype.find.call(rmBtns, b => b.getAttribute("data-rm") === "cmd-q2-00000000000002");
  ok(!!rmQ2, "F4 cmd-q2 行按钮可定位");
  rmQ2.click(); await settle();
  s.el("modal-ok").click(); await settle();
  const rmReq = s.requests.filter(r => r.method === "DELETE" && r.path.endsWith("cmd-q2-00000000000002")).pop();
  ok(rmReq && rmReq.headers["If-Match"] === "1", "F4 取消待执行携 If-Match（队列行操作全覆盖；cmd-q2 revision=1）", rmReq && rmReq.headers);
}

console.log(`w5t1 batch editor spec: ${passed} checks passed`);
