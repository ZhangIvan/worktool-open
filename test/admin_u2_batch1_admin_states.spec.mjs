/* U2 批1 后台六状态补齐回归（Node VM / 合成 DOM，非浏览器验收）。
 * 覆盖修复的正例与反例：
 *  A. 工作台失败行原因：homeFailureReasonFromList（W6 F04 主路径 = W3 B1 列表内联
 *     字段 errorCode/lastError）+ homeFailureReasonText（旧服务端回退 = 详情 results）
 *  B. 列表状态行 401/403 持久区分（stateRowHtml：鉴权失效 vs 无权限）
 *  C. 工作台待处理面板读取超时 ≠ 读取失败；内联字段→零详情请求、字段缺失→回退
 * 断言对象是当前 checkout 的 admin/index.html 实源。
 */
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";
import path from "node:path";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const html = readFileSync(path.join(root, "admin/index.html"), "utf8");
const script = html.match(/<script>([\s\S]*)<\/script>/)?.[1];
if (!script) throw new Error("actual admin inline script missing");
const clone = value => JSON.parse(JSON.stringify(value));
const decode = value => String(value).replace(/&quot;/g, '"').replace(/&#39;|&#x27;/g, "'").replace(/&lt;/g, "<").replace(/&gt;/g, ">").replace(/&amp;/g, "&");
const escape = value => String(value).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");
const settle = async () => { for (let i = 0; i < 8; i++) await new Promise(resolve => setImmediate(resolve)); };
const response = (body, status = 200) => ({ status, ok: status >= 200 && status < 300, statusText: "synthetic", json: async () => clone(body) });
const deferred = () => { let resolve, reject; const promise = new Promise((yes, no) => { resolve = yes; reject = no; }); return { promise, resolve, reject }; };

function makeDom(staticHtml) {
  const ids = new Map();
  let document;
  class Element {
    constructor(tag = "div", attributes = {}) {
      this.nodeType = 1; this.tagName = tag.toUpperCase(); this.attributes = { ...attributes }; this.childNodes = [];
      this.parentNode = null; this.style = {}; this.listeners = new Map(); this.hidden = "hidden" in attributes;
      this.disabled = "disabled" in attributes; this.checked = "checked" in attributes; this._value = attributes.value || ""; this._valueAssigned = "value" in attributes;
      this.classList = {
        contains: name => this.className.split(/\s+/).includes(name),
        add: (...names) => { this.className = [...new Set([...this.className.split(/\s+/).filter(Boolean), ...names])].join(" "); },
        remove: (...names) => { this.className = this.className.split(/\s+/).filter(x => !names.includes(x)).join(" "); },
        toggle: (name, force) => { const add = force === undefined ? !this.classList.contains(name) : force; this.classList[add ? "add" : "remove"](name); return add; },
      };
      if (attributes.id) ids.set(attributes.id, this);
    }
    get id() { return this.attributes.id || ""; }
    set id(value) { this.setAttribute("id", value); }
    get className() { return this.attributes.class || ""; }
    set className(value) { this.attributes.class = String(value); }
    get value() { if (this.tagName === "OPTION") return this.attributes.value ?? this.textContent; if (this.tagName === "SELECT" && !this._valueAssigned) return (this.options.find(x => x.hasAttribute("selected")) || this.options[0])?.value || ""; return this._value; }
    set value(value) { this._value = String(value); this._valueAssigned = true; }
    get children() { return this.childNodes.filter(x => x.nodeType === 1); }
    get options() { return this.children.filter(x => x.tagName === "OPTION"); }
    get textContent() { return this.childNodes.map(x => x.nodeType === 3 ? x.textContent : x.textContent).join(""); }
    set textContent(value) { this.clear(); this.childNodes = [{ nodeType: 3, textContent: String(value), parentNode: this }]; }
    get innerHTML() { return this.childNodes.map(x => x.nodeType === 3 ? escape(x.textContent) : x.outerHTML).join(""); }
    set innerHTML(value) { this.clear(); if (this.tagName === "SELECT") this._valueAssigned = false; parse(String(value), this); }
    get outerHTML() { const attrs = Object.entries(this.attributes).map(([key, value]) => ` ${key}="${escape(value)}"`).join(""); return `<${this.tagName.toLowerCase()}${attrs}>${this.innerHTML}</${this.tagName.toLowerCase()}>`; }
    get isConnected() { return this === document?.root || !!this.parentNode?.isConnected; }
    clear() { for (const child of this.children) child.detachIds(); this.childNodes = []; }
    detachIds() { if (ids.get(this.id) === this) ids.delete(this.id); for (const child of this.children) child.detachIds(); this.parentNode = null; }
    setAttribute(name, value) { this.attributes[name] = String(value); if (name === "id") ids.set(String(value), this); if (name === "value") this.value = value; if (name === "disabled") this.disabled = true; }
    getAttribute(name) { return name in this.attributes ? this.attributes[name] : null; }
    hasAttribute(name) { return name in this.attributes; }
    removeAttribute(name) { delete this.attributes[name]; if (name === "disabled") this.disabled = false; }
    addEventListener(type, callback) { const list = this.listeners.get(type) || []; list.push(callback); this.listeners.set(type, list); }
    removeEventListener(type, callback) { this.listeners.set(type, (this.listeners.get(type) || []).filter(x => x !== callback)); }
    dispatchEvent(event) {
      event.target ||= this; event.currentTarget ||= this;
      event.preventDefault ||= function () { this.defaultPrevented = true; };
      event.stopPropagation ||= function () { this.stopped = true; };
      this[`on${event.type}`]?.call(this, event);
      for (const callback of this.listeners.get(event.type) || []) callback.call(this, event);
      if (event.bubbles && !event.stopped) this.parentNode?.dispatchEvent?.(event);
      return !event.defaultPrevented;
    }
    click() { if (!this.disabled) this.dispatchEvent({ type: "click", bubbles: true }); }
    focus() { document.activeElement = this; }
    select() { this.selected = true; }
    appendChild(child) { child.parentNode = this; this.childNodes.push(child); if (child.id) ids.set(child.id, child); return child; }
    removeChild(child) { this.childNodes = this.childNodes.filter(x => x !== child); child.detachIds?.(); return child; }
    remove() { this.parentNode?.removeChild(this); }
    contains(child) { return child === this || this.children.some(x => x.contains(child)); }
    scrollIntoView() { this.scrolled = true; }
    matches(selector) {
      const last = selector.trim().split(/\s+/).at(-1);
      const notDisabled = last.includes(":not([disabled])");
      const basic = last.replace(":not([disabled])", "");
      if (notDisabled && this.disabled) return false;
      const tag = basic.match(/^[A-Za-z][\w-]*/)?.[0]; if (tag && tag.toUpperCase() !== this.tagName) return false;
      const id = basic.match(/#([\w-]+)/)?.[1]; if (id && id !== this.id) return false;
      for (const name of [...basic.matchAll(/\.([\w-]+)/g)].map(x => x[1])) if (!this.classList.contains(name)) return false;
      for (const match of basic.matchAll(/\[([^\]=]+)(?:=['"]?([^\]'"\s]+)[']?)?\]/g)) {
        if (!this.hasAttribute(match[1]) || (match[2] !== undefined && this.getAttribute(match[1]) !== match[2])) return false;
      }
      return true;
    }
    querySelectorAll(selector) {
      const choices = selector.split(","); const all = [];
      const visit = node => { for (const child of node.children) { if (choices.some(x => child.matches(x))) all.push(child); visit(child); } };
      visit(this); return all;
    }
    querySelector(selector) { return this.querySelectorAll(selector)[0] || null; }
    closest(selector) { for (let node = this; node?.nodeType === 1; node = node.parentNode) if (node.matches(selector)) return node; return null; }
  }
  const voidTags = new Set(["INPUT", "BR", "HR", "IMG", "META", "LINK", "AREA", "WBR"]);
  function parse(markup, host) {
    const stack = [host]; const tokens = markup.match(/<!--[\s\S]*?-->|<![^>]*>|<\/?[A-Za-z][^>]*>|[^<]+/g) || [];
    for (const token of tokens) {
      if (token.startsWith("<!")) continue;
      if (token.startsWith("</")) { if (stack.length > 1) stack.pop(); continue; }
      if (token.startsWith("<")) {
        const tag = token.match(/^<([\w:-]+)/)?.[1]; if (!tag) continue;
        const attrs = {}; const content = token.slice(tag.length + 1, token.length - 1);
        for (const attr of content.matchAll(/([\w:-]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+)))?/g)) attrs[attr[1]] = decode(attr[2] ?? attr[3] ?? attr[4] ?? "");
        const element = new Element(tag, attrs); stack.at(-1).appendChild(element);
        if (!voidTags.has(element.tagName) && !token.endsWith("/>")) stack.push(element);
      } else stack.at(-1).childNodes.push({ nodeType: 3, textContent: decode(token), parentNode: stack.at(-1) });
    }
  }
  document = { root: new Element("document"), activeElement: null, listeners: new Map(),
    getElementById: id => ids.get(id) || null,
    querySelectorAll(selector) { return this.root.querySelectorAll(selector); }, querySelector(selector) { return this.root.querySelector(selector); },
    createElement: tag => new Element(tag), addEventListener(type, callback) { this.listeners.set(type, callback); },
    execCommand() { return false; },
  };
  parse(staticHtml, document.root);
  document.body = document.querySelector("body") || document.root;
  return { document, ids };
}

/* ---------- 纯函数与 stateRowHtml 共享脚本上下文（只加载，不路由） ---------- */
function plainHarness() {
  const { document, ids } = makeDom(html.slice(0, html.indexOf("<script>")));
  const sandbox = {
    console, document, location: { hash: "#/home", pathname: "/admin/", search: "" },
    history: { replaceState() {}, pushState() {} }, navigator: {},
    localStorage: { getItem: () => null, setItem() {}, removeItem() {} },
    sessionStorage: { getItem: () => null, setItem() {}, removeItem() {} },
    fetch: () => Promise.reject(new Error("plain harness makes no network calls")),
    setTimeout: () => 0, clearTimeout() {}, setInterval: () => 0, clearInterval() {}, addEventListener() {},
    AbortController, URL, URLSearchParams, Date, Math, JSON, Object, Array, String, Number, Boolean, RegExp, Error, isFinite, parseInt, parseFloat,
  };
  sandbox.window = sandbox; sandbox.globalThis = sandbox;
  vm.createContext(sandbox); vm.runInContext(script, sandbox, { filename: "actual-admin#u2-batch1-plain" });
  return { sandbox, el: id => { const el = ids.get(id); assert.ok(el, `element ${id} exists`); return el; } };
}

let passed = 0, failed = 0;
async function test(name, run) {
  try { await run(); passed++; console.log("ok " + name); }
  catch (error) { failed++; console.error("FAIL " + name + "\n" + error.stack); }
}

/* ---------- A. homeFailureReasonFromList（W6 F04 主路径）与 homeFailureReasonText（回退） ---------- */
const failedCommand = state => ({ commandId: "cmd-failed000000001", state: state || "failed" });
await test("A1 failed + exec_result errorCode 201010 renders code and meaning", async () => {
  const { sandbox } = plainHarness();
  const text = sandbox.homeFailureReasonText(failedCommand(), [
    { kind: "query_result", payload: { errorCode: 0 } },
    { kind: "exec_result", payload: { errorCode: 201010 } },
  ]);
  assert.ok(text.includes("errorCode 201010") && text.includes("企微拉起失败"), text);
});
await test("A2 unregistered code keeps the honest placeholder, no invented meaning", async () => {
  const { sandbox } = plainHarness();
  const text = sandbox.homeFailureReasonText(failedCommand(), [{ kind: "exec_result", payload: { errorCode: 999999 } }]);
  assert.ok(text.includes("999999") && text.includes("未登记错误码"), text);
});
await test("A3 query_result errorCodes are never a failure reason", async () => {
  const { sandbox } = plainHarness();
  const text = sandbox.homeFailureReasonText(failedCommand(), [{ kind: "query_result", payload: { errorCode: 201003 } }]);
  assert.ok(!text.includes("201003") && text.includes("未随回执记录"), text);
});
await test("A4 exec_result errorCode 0 falls back to lastError, not to fake success", async () => {
  const { sandbox } = plainHarness();
  const text = sandbox.homeFailureReasonText(failedCommand(), [{ kind: "exec_result", payload: { errorCode: 0 }, lastError: "channel closed" }]);
  assert.ok(text.includes("回执错误") && text.includes("channel closed") && !text.includes("成功"), text);
});
await test("A5 no receipts at all states the reason is unrecorded", async () => {
  const { sandbox } = plainHarness();
  assert.ok(sandbox.homeFailureReasonText(failedCommand(), []).includes("未随回执记录"));
  assert.ok(sandbox.homeFailureReasonText(failedCommand(), null).includes("未随回执记录"));
});
await test("A6 detail state no longer failed defers to the task track", async () => {
  const { sandbox } = plainHarness();
  const text = sandbox.homeFailureReasonText({ commandId: "x", state: "succeeded" }, [{ kind: "exec_result", payload: { errorCode: 201010 } }]);
  assert.ok(text.includes("最新状态") && text.includes("成功") && !text.includes("errorCode 201010"), text);
});
await test("A7 non-numeric errorCode strings are not treated as receipts", async () => {
  const { sandbox } = plainHarness();
  const text = sandbox.homeFailureReasonText(failedCommand(), [{ kind: "exec_result", payload: { errorCode: "boom" } }]);
  assert.ok(text.includes("未随回执记录"), text);
});
await test("A8 inline list path: numeric errorCode renders the code line", async () => {
  const { sandbox } = plainHarness();
  const text = sandbox.homeFailureReasonFromList(201010, "");
  assert.ok(text.includes("errorCode 201010") && text.includes("企微拉起失败"), text);
});
await test("A9 inline list path: null errorCode with lastError uses the delivery error", async () => {
  const { sandbox } = plainHarness();
  const text = sandbox.homeFailureReasonFromList(null, "receiver 502");
  assert.ok(text.includes("回执错误") && text.includes("receiver 502"), text);
});
await test("A10 inline list path: null/empty evidence stays honestly unrecorded", async () => {
  const { sandbox } = plainHarness();
  const text = sandbox.homeFailureReasonFromList(null, "");
  assert.ok(text.includes("未随回执记录") && !text.includes("errorCode"), text);
});
await test("A11 inline list path: 0 and non-numeric codes are not failure reasons", async () => {
  const { sandbox } = plainHarness();
  assert.ok(sandbox.homeFailureReasonFromList(0, "").includes("未随回执记录"));
  const bad = sandbox.homeFailureReasonFromList("boom", "");
  assert.ok(bad.includes("未随回执记录") && !bad.includes("boom"), bad);
});

/* ---------- B. stateRowHtml：401/403 行内持久区分，不依赖会被清空的横幅 ---------- */
await test("B1 401 row carries durable auth-expired wording, not permission wording", async () => {
  const { sandbox } = plainHarness();
  const row = sandbox.stateRowHtml("error", 8, "", "401");
  assert.ok(row.includes("加载失败") && row.includes("鉴权失效（401）"), row);
  assert.ok(!row.includes("无权限"), row);
});
await test("B2 403 row carries durable denied wording, not auth-expired wording", async () => {
  const { sandbox } = plainHarness();
  const row = sandbox.stateRowHtml("error", 8, "", "403");
  assert.ok(row.includes("加载失败") && row.includes("无权限（403）"), row);
  assert.ok(!row.includes("鉴权失效"), row);
});
await test("B3 other statuses keep the generic server-error form", async () => {
  const { sandbox } = plainHarness();
  const row = sandbox.stateRowHtml("error", 8, "", "500");
  assert.ok(row.includes("加载失败") && row.includes("服务端返回 500"), row);
});
await test("B4 timeout/loading/empty rows are unchanged by the 401/403 mapping", async () => {
  const { sandbox } = plainHarness();
  const timeout = sandbox.stateRowHtml("timeout", 8, "", "");
  assert.ok(timeout.includes("请求超时") && timeout.includes("20s"), timeout);
  const loading = sandbox.stateRowHtml("loading", 8, "", "");
  assert.ok(loading.includes("加载中") && loading.includes("slowhint"), loading);
  const empty = sandbox.stateRowHtml("", 8, "暂无数据", "");
  assert.ok(empty.includes("暂无数据"), empty);
});
await test("B5 setState paints the 401 row into a live element", async () => {
  const { sandbox, el } = plainHarness();
  const e401 = new Error("401"); e401.status = 401;
  sandbox.setState(el("hm-recent"), "error", 4, "", sandbox.errName(e401));
  assert.ok(el("hm-recent").innerHTML.includes("鉴权失效（401）"), el("hm-recent").innerHTML);
});

/* ---------- C. 工作台 harness：失败原因内联主路径/旧服务端回退与超时/失败文案 ---------- */
const now = 1794000000000;
// 旧服务端列表形状（W3 B1 之前）：无 errorCode/lastError 键 → 前端回退逐条详情。
const recentFailed = id => ({ commandId: id, target: "dev-synth-failed", type: 203, state: "failed", terminalState: "failed", riskClass: "L1", dryRun: false, createdAtMs: now });
// W3 B1 新列表形状：恒带 errorCode（null=无失败回执码）与 lastError（""=无投递错误）。
const recentFailedInline = (id, errorCode, lastError) => ({ ...recentFailed(id), errorCode, lastError });
const recentOther = (id, state) => ({ commandId: id, target: "dev-synth-other", type: 503, state, terminalState: state, riskClass: "L0", dryRun: false, createdAtMs: now });
const failedDetail = (id, results, state) => ({
  command: { commandId: id, target: "dev-synth-failed", type: 203, payload: '{"type":203}', state: state || "failed", riskClass: "L1", dryRun: false, createdAtMs: now, dispatchedAtMs: now, ackDeadlineMs: 0, terminalAtMs: now + 1, terminalState: state || "failed", epoch: 1, seq: 1 },
  events: [], results,
});
function homeHarness() {
  const { document, ids } = makeDom(html.slice(0, html.indexOf("<script>")));
  const requests = [], forbidden = [], timers = new Map(), storage = new Map();
  const details = new Map();
  let current = null, auxiliary = null, nextTimer = 0;
  function source(url) {
    if (url.pathname === "/api/v1/admin/devices") return "devices";
    if (url.pathname === "/api/v1/admin/approvals" && url.searchParams.get("status") === "pending") return "approvals";
    if (url.pathname === "/api/v1/admin/commands" && url.searchParams.get("state") === "execution_unknown") {
      if (url.searchParams.get("limit") === "1") return "count";
      if (url.searchParams.get("limit") === "5") return "unknowns";
    }
    return null;
  }
  const emptySources = () => ({
    devices: { devices: [], count: 0 }, approvals: { approvals: [], status: "pending", count: 0 },
    unknowns: { commands: [], count: 0, total: 0, limit: 5, offset: 0 },
    count: { commands: [], count: 0, total: 0, limit: 1, offset: 0 },
  });
  const sandbox = {
    console, document, location: { hash: "#/devices", pathname: "/admin/", search: "" },
    history: { replaceState(_s, _t, hash) { sandbox.location.hash = hash; }, pushState() {} }, navigator: {},
    localStorage: { getItem: key => storage.get(key) ?? null, setItem: (key, value) => storage.set(key, String(value)), removeItem: key => storage.delete(key) },
    sessionStorage: { getItem: () => null, setItem() {}, removeItem() {} },
    fetch(input, options = {}) {
      const url = new URL(String(input), "https://synthetic.example.test");
      const request = { path: url.pathname + url.search, method: options.method || "GET" }; requests.push(request);
      const name = source(url);
      const allowed = url.origin === "https://synthetic.example.test" && request.method === "GET" && options.body === undefined;
      if (allowed && name) return current ? current[name].promise : Promise.resolve(response(emptySources()[name]));
      if (allowed && url.pathname === "/api/v1/admin/catalog") return Promise.resolve(response({ commands: [], statusLegend: {}, riskLegend: {} }));
      if (allowed && url.pathname === "/api/v1/admin/overview" && auxiliary) return auxiliary.overview.promise;
      if (allowed && url.pathname === "/api/v1/admin/commands" && url.searchParams.get("limit") === "6" && auxiliary) return auxiliary.recent.promise;
      if (allowed && /^\/api\/v1\/admin\/commands\/[^/]+$/.test(url.pathname) && details.has(url.pathname)) return details.get(url.pathname).promise;
      if (allowed && url.pathname === "/api/v1/admin/overview") return Promise.resolve(response({ devicesOnline: 0, devicesTotal: 1 }));
      if (allowed && url.pathname === "/api/v1/admin/commands" && url.searchParams.get("limit") === "6") return Promise.resolve(response({ commands: [], count: 0, total: 0, limit: 6, offset: 0 }));
      forbidden.push(request); return Promise.reject(new Error("unexpected synthetic home request"));
    },
    setTimeout: (fn, ms) => { const id = ++nextTimer; timers.set(id, { fn, ms }); return id; }, clearTimeout: id => timers.delete(id),
    setInterval: () => ++nextTimer, clearInterval() {}, addEventListener() {},
    AbortController, URL, URLSearchParams, Date, Math, JSON, Promise, Object, Array, String, Number, Boolean, RegExp, Error, isFinite, parseInt, parseFloat,
  };
  sandbox.window = sandbox; sandbox.globalThis = sandbox;
  vm.createContext(sandbox); vm.runInContext(script, sandbox, { filename: "actual-admin#u2-batch1-home" });
  const resolveSources = async (pending, bodies = emptySources(), fail = []) => {
    for (const key of Object.keys(pending)) {
      if (fail.includes(key)) pending[key].reject(new Error("synthetic " + key + " unavailable"));
      else pending[key].resolve(response(bodies[key]));
    }
    await settle();
  };
  return {
    sandbox, requests, forbidden, timers, resolveSources,
    stubDetail(commandId) { const pending = deferred(); details.set("/api/v1/admin/commands/" + commandId, pending); return pending; },
    detailCalls() { return requests.filter(r => /^\/api\/v1\/admin\/commands\/[^/]+$/.test(r.path)); },
    reasonCells() { return (ids.get("hm-recent")?.querySelectorAll(".cell-sub")) || []; },
    el(id) { const el = ids.get(id); assert.ok(el, `actual home element ${id} exists`); return el; },
    deferAuxiliary() { auxiliary = { overview: deferred(), recent: deferred() }; return auxiliary; },
    prepare() { current = Object.fromEntries(Object.keys(emptySources()).map(key => [key, deferred()])); return current; },
    start(recentBody) {
      const pending = this.prepare();
      if (recentBody !== undefined) { const aux = this.deferAuxiliary(); aux.overview.resolve(response({ devicesOnline: 0, devicesTotal: 0 })); aux.recent.resolve(response(recentBody)); }
      sandbox.location.hash = "#/home"; sandbox.route(); return pending;
    },
    route(hash) { sandbox.location.hash = hash; sandbox.route(); },
    safe() { assert.deepEqual(forbidden, [], "no mutation or unknown endpoint is permitted"); },
  };
}

await test("C1 inline list fields paint the failure reason with zero detail requests", async () => {
  const h = homeHarness(); await settle();
  const id = "cmd-u2failaaaaaaaaaa1";
  const p = h.start({ total: 1, offset: 0, count: 1, commands: [recentFailedInline(id, 201010, "")] });
  await h.resolveSources(p);
  const cells = h.reasonCells();
  assert.equal(cells.length, 1);
  assert.ok(cells[0].textContent.includes("errorCode 201010") && cells[0].textContent.includes("企微拉起失败"), cells[0].textContent);
  assert.equal(h.detailCalls().length, 0, "inline fields must not trigger per-row detail reads");
  assert.ok(h.el("hm-recent").innerHTML.includes("tasks-current?id=" + id), "row keeps the task-track link");
  h.safe();
});
await test("C1b inline null errorCode falls back to the inline lastError", async () => {
  const h = homeHarness(); await settle();
  const p = h.start({ total: 1, offset: 0, count: 1, commands: [recentFailedInline("cmd-u2failaaaaaaaaaa1b", null, "receiver 502")] });
  await h.resolveSources(p);
  assert.ok(h.reasonCells()[0].textContent.includes("receiver 502"), h.reasonCells()[0].textContent);
  assert.equal(h.detailCalls().length, 0);
  h.safe();
});
await test("C1c inline fields with no evidence stay honestly unrecorded, still zero details", async () => {
  const h = homeHarness(); await settle();
  const p = h.start({ total: 1, offset: 0, count: 1, commands: [recentFailedInline("cmd-u2failaaaaaaaaaa1c", null, "")] });
  await h.resolveSources(p);
  const text = h.reasonCells()[0].textContent;
  assert.ok(text.includes("未随回执记录") && !text.includes("errorCode"), text);
  assert.equal(h.detailCalls().length, 0);
  h.safe();
});
await test("C2 missing inline fields (old server) fall back to one real detail read", async () => {
  const h = homeHarness(); await settle();
  const id = "cmd-u2failaaaaaaaaaa2";
  const detail = h.stubDetail(id);
  const p = h.start({ total: 1, offset: 0, count: 1, commands: [recentFailed(id)] });
  await settle();
  assert.equal(h.detailCalls().length, 1, "legacy list shape keeps the detail fallback");
  assert.equal(h.detailCalls()[0].method, "GET");
  const cells = h.reasonCells();
  assert.ok(cells[0].textContent.includes("读取中"), cells[0].textContent);
  detail.resolve(response(failedDetail(id, [{ kind: "exec_result", payload: { errorCode: 201010 }, lastError: "", attempts: 1, status: "dead", createdAtMs: now }])));
  await settle();
  assert.ok(cells[0].textContent.includes("errorCode 201010") && cells[0].textContent.includes("企微拉起失败"), cells[0].textContent);
  await h.resolveSources(p); h.safe();
});
await test("C2b fallback detail read failure paints the honest fallback, never an invented reason", async () => {
  const h = homeHarness(); await settle();
  const id = "cmd-u2failaaaaaaaaaa2b";
  const detail = h.stubDetail(id);
  const p = h.start({ total: 1, offset: 0, count: 1, commands: [recentFailed(id)] });
  await settle();
  detail.reject(new Error("synthetic detail offline"));
  await settle();
  const cells = h.reasonCells();
  assert.ok(cells[0].textContent.includes("失败原因未取得") && cells[0].textContent.includes("任务轨迹"), cells[0].textContent);
  assert.ok(!cells[0].textContent.includes("errorCode"), "no fabricated error code");
  assert.ok(h.el("hm-recent").innerHTML.includes("失败"), "state pill still shows failed");
  await h.resolveSources(p); h.safe();
});
await test("C3 non-failed rows and inline-failed rows trigger no detail reads", async () => {
  const h = homeHarness(); await settle();
  const p = h.start({ total: 4, offset: 0, count: 4, commands: [
    recentOther("cmd-u2okaaaaaaaaaaa01", "succeeded"),
    recentOther("cmd-u2queueaaaaaaaaa02", "queued"),
    recentOther("cmd-u2unkaaaaaaaaaaa03", "execution_unknown"),
    recentFailedInline("cmd-u2failaaaaaaaaaa3x", 201002, ""),
  ] });
  await h.resolveSources(p);
  assert.equal(h.detailCalls().length, 0, "no detail reads: non-failed rows never read, inline-failed rows are served by the list");
  assert.ok(h.reasonCells()[0].textContent.includes("201002"), h.reasonCells()[0].textContent);
  h.safe();
});
await test("C4 a late detail response cannot paint into a replaced render", async () => {
  const h = homeHarness(); await settle();
  const id = "cmd-u2failaaaaaaaaaa3";
  const oldDetail = h.stubDetail(id);
  const first = h.start({ total: 1, offset: 0, count: 1, commands: [recentFailed(id)] });
  await settle();
  const staleCell = h.reasonCells()[0];
  h.route("#/devices"); // leave home: old render must stop owning presentation
  oldDetail.resolve(response(failedDetail(id, [{ kind: "exec_result", payload: { errorCode: 201010 } }])));
  await settle();
  assert.ok(staleCell.textContent.includes("读取中"), "detached cell must not receive the late reason: " + staleCell.textContent);
  await h.resolveSources(first); h.safe();
});
await test("C5 mismatched detail identity is rejected, not painted as a reason", async () => {
  const h = homeHarness(); await settle();
  const id = "cmd-u2failaaaaaaaaaa4";
  const detail = h.stubDetail(id);
  const p = h.start({ total: 1, offset: 0, count: 1, commands: [recentFailed(id)] });
  await settle();
  detail.resolve(response(failedDetail("cmd-different0000001", [{ kind: "exec_result", payload: { errorCode: 201010 } }])));
  await settle();
  assert.ok(h.reasonCells()[0].textContent.includes("失败原因未取得"), h.reasonCells()[0].textContent);
  await h.resolveSources(p); h.safe();
});
await test("C6 todo panel timeout is labeled timeout, HTTP rejection as failure", async () => {
  const h = homeHarness(); await settle();
  const p = h.start();
  const abort = new Error("synthetic timeout"); abort.name = "AbortError"; p.approvals.reject(abort);
  p.devices.resolve(response({ devices: [], count: 0 }));
  p.unknowns.resolve(response({ commands: [], count: 0, total: 0, limit: 5, offset: 0 }));
  p.count.resolve(response({ commands: [], count: 0, total: 0, limit: 1, offset: 0 }));
  await settle();
  assert.ok(h.el("hm-todo").textContent.includes("待决议审批读取超时"), h.el("hm-todo").textContent);
  assert.ok(!h.el("hm-todo").textContent.includes("待决议审批读取失败"));
  h.safe();
});
await test("C7 todo panel HTTP error keeps the failure wording", async () => {
  const h = homeHarness(); await settle();
  const p = h.start();
  p.approvals.resolve(response({ error: "SYNTHETIC" }, 500));
  p.devices.resolve(response({ devices: [], count: 0 }));
  p.unknowns.resolve(response({ commands: [], count: 0, total: 0, limit: 5, offset: 0 }));
  p.count.resolve(response({ commands: [], count: 0, total: 0, limit: 1, offset: 0 }));
  await settle();
  assert.ok(h.el("hm-todo").textContent.includes("待决议审批读取失败"), h.el("hm-todo").textContent);
  assert.ok(!h.el("hm-todo").textContent.includes("待决议审批读取超时"));
  h.safe();
});

console.log(`{"passed":${passed},"failed":${failed}}`);
process.exitCode = failed ? 1 : 0;
