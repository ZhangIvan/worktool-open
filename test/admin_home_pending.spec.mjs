/* Actual home pending-state admin script, Node VM / synthetic DOM only.
 * No browser layout, real server, accessibility-tree or screen-reader claim.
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
      event.target ||= this; event.currentTarget = this;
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
      for (const match of basic.matchAll(/\[([^\]=]+)(?:=['"]?([^\]'"\s]+)['"]?)?\]/g)) {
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

// Synthetic DTOs follow handleDevices, handleApprovals and handleCommands.
// These are not device observations or a substitute for browser verification.
const now = 1794000000000;
const offline = { deviceId: "synthetic-offline", robotId: "", deviceName: "合成离线设备", status: "active", online: false, lastSessionMs: now, pairedAtMs: now };
const approval = id => ({ approvalId: id, target: offline.deviceId, type: 219, status: "pending", actor: "synthetic-actor" });
const unknown = id => ({ commandId: id, target: offline.deviceId, type: 203, state: "execution_unknown", dryRun: false, createdAtMs: now });
const empty = () => ({
  devices: { devices: [], count: 0 }, approvals: { approvals: [], status: "pending", count: 0 },
  unknowns: { commands: [], count: 0, total: 0, limit: 5, offset: 0 },
  count: { commands: [], count: 0, total: 0, limit: 1, offset: 0 },
});
function homeHarness() {
  const { document, ids } = makeDom(html.slice(0, html.indexOf("<script>")));
  const requests = [], forbidden = [], timers = new Map(), storage = new Map();
  const details = new Map(); // pathname -> deferred GET /commands/{commandId} (failed-row reason reads)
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
      if (allowed && name) return current ? current[name].promise : Promise.resolve(response(empty()[name]));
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
  vm.createContext(sandbox); vm.runInContext(script, sandbox, { filename: "actual-admin#home-pending" });
  return {
    sandbox, requests, forbidden, timers,
    stubDetail(commandId) { const pending = deferred(); details.set("/api/v1/admin/commands/" + commandId, pending); return pending; },
    detailCalls() { return requests.filter(r => /^\/api\/v1\/admin\/commands\/[^/]+$/.test(r.path)); },
    el(id) { const el = ids.get(id); assert.ok(el, `actual home element ${id} exists`); return el; },
    deferAuxiliary() { auxiliary = { overview: deferred(), recent: deferred() }; return auxiliary; },
    prepare() { current = Object.fromEntries(Object.keys(empty()).map(key => [key, deferred()])); return current; },
    start() { const pending = this.prepare(); sandbox.location.hash = "#/home"; sandbox.route(); return pending; },
    route(hash) { sandbox.location.hash = hash; sandbox.route(); },
    safe() { assert.deepEqual(forbidden, [], "no mutation or unknown endpoint is permitted"); },
  };
}
async function resolveAll(pending, bodies = empty(), fail = []) {
  for (const key of Object.keys(pending)) {
    if (fail.includes(key)) pending[key].reject(new Error("synthetic " + key + " unavailable"));
    else pending[key].resolve(response(bodies[key]));
  }
  await settle();
}
let passed = 0, failed = 0;
async function test(name, run) {
  try { await run(); passed++; console.log("ok " + name); }
  catch (error) { failed++; console.error("FAIL " + name + "\n" + error.stack); }
}
const noItems = "当前没有需要你处理的事项";
const sourceLabels = { devices: "设备状态", approvals: "待决议审批", unknowns: "结果未知任务", count: "未知任务数量" };

await test("pending sources never claim an empty panel or an exact task count", async () => {
  const h = homeHarness(); await settle(); h.start(); await settle();
  assert.ok(!h.el("hm-todo").textContent.includes(noItems));
  assert.equal(h.el("hm-todo-n").textContent, "—"); h.safe();
});
await test("late offline devices repaint a previously empty task response", async () => {
  const h = homeHarness(); await settle(); const p = h.start(), bodies = empty();
  for (const key of ["approvals", "unknowns", "count"]) p[key].resolve(response(bodies[key]));
  await settle(); assert.ok(!h.el("hm-todo").textContent.includes(noItems), "devices are still pending");
  p.devices.resolve(response({ devices: [offline], count: 1 })); await settle();
  assert.ok(h.el("hm-topo").textContent.includes(offline.deviceName));
  assert.ok(h.el("hm-todo").textContent.includes(offline.deviceName), "offline device must also appear in needs-attention panel");
  assert.equal(h.el("hm-todo-n").textContent, "0", "offline devices do not count as tasks"); h.safe();
});
for (const source of Object.keys(sourceLabels)) {
  await test(source + " failure is local, settled, and never a false empty success", async () => {
    const h = homeHarness(); await settle(); const p = h.start(); await resolveAll(p, empty(), [source]);
    const todo = h.el("hm-todo").textContent;
    assert.ok(todo.includes(sourceLabels[source]) && todo.includes("读取失败"), todo);
    assert.ok(!todo.includes(noItems)); assert.ok(!todo.includes("加载中"), "all requests have settled");
    if (source === "approvals" || source === "count") assert.equal(h.el("hm-todo-n").textContent, "—");
    h.safe();
  });
}
await test("partial failure preserves successful device and task rows", async () => {
  const h = homeHarness(); await settle(); const p = h.start(), bodies = empty();
  bodies.devices = { devices: [offline], count: 1 };
  bodies.unknowns = { commands: [unknown("synthetic-unknown")], count: 1, total: 1, limit: 5, offset: 0 };
  bodies.count = { commands: [unknown("synthetic-unknown")], count: 1, total: 1, limit: 1, offset: 0 };
  await resolveAll(p, bodies, ["approvals"]);
  const todo = h.el("hm-todo").textContent;
  assert.ok(todo.includes(offline.deviceName) && todo.includes("结果待确认") && todo.includes("待决议审批读取失败"));
  assert.equal(h.el("hm-todo-n").textContent, "—"); h.safe();
});
await test("all successful empty sources alone allow zero and no-items", async () => {
  const h = homeHarness(); await settle(); await resolveAll(h.start());
  assert.ok(h.el("hm-todo").textContent.includes(noItems)); assert.equal(h.el("hm-todo-n").textContent, "0"); h.safe();
});
await test("all failed sources show failures, not permanent loading or zero", async () => {
  const h = homeHarness(); await settle(); await resolveAll(h.start(), empty(), Object.keys(empty()));
  const todo = h.el("hm-todo").textContent;
  for (const label of Object.values(sourceLabels)) assert.ok(todo.includes(label + "读取失败"), todo);
  assert.ok(!todo.includes("加载中") && !todo.includes(noItems)); assert.equal(h.el("hm-todo-n").textContent, "—"); h.safe();
});
await test("task badge uses approval count and server unknown total, never offline-device count", async () => {
  const h = homeHarness(); await settle(); const p = h.start(), bodies = empty();
  bodies.devices = { devices: [offline], count: 1 };
  bodies.approvals = { approvals: [approval("synthetic-ap-a"), approval("synthetic-ap-b")], status: "pending", count: 2 };
  bodies.unknowns = { commands: [unknown("synthetic-un-a")], total: 3, count: 1, limit: 5, offset: 0 };
  bodies.count = { commands: [unknown("synthetic-un-a")], total: 3, count: 1, limit: 1, offset: 0 };
  await resolveAll(p, bodies); assert.equal(h.el("hm-todo-n").textContent, "5"); h.safe();
});
await test("positive unknown total with an empty list is not a verified empty panel", async () => {
  const h = homeHarness(); await settle(); const p = h.start(), bodies = empty();
  bodies.count = { commands: [unknown("synthetic-new")], total: 1, count: 1, limit: 1, offset: 0 };
  await resolveAll(p, bodies);
  assert.ok(!h.el("hm-todo").textContent.includes(noItems)); assert.ok(h.el("hm-todo").textContent.includes("刷新核对"));
  assert.equal(h.el("hm-todo-n").textContent, "—"); h.safe();
});
for (const [countTotal, listTotal, length] of [[0, 1, 1], [0, 0, 1], [1, 1, 2], [1, 0, 0], [0, 1, 0]]) {
  await test(`count/list conflict ${countTotal}/${listTotal}/${length} makes the badge unknown`, async () => {
    const h = homeHarness(); await settle(); const bodies = empty();
    bodies.unknowns = { commands: Array.from({ length }, (_, i) => unknown("synthetic-conflict-" + i)), total: listTotal };
    bodies.count.total = countTotal; await resolveAll(h.start(), bodies);
    assert.equal(h.el("hm-todo-n").textContent, "—"); assert.ok(h.el("hm-todo-n").title.includes("不一致"));
    assert.ok(h.el("hm-todo").textContent.includes("刷新核对")); h.safe();
  });
}
await test("a total of 100 with five returned unknown tasks remains a valid count", async () => {
  const h = homeHarness(); await settle(); const bodies = empty();
  bodies.unknowns = { commands: Array.from({ length: 5 }, (_, i) => unknown("synthetic-page-" + i)), total: 100 };
  bodies.count.total = 100; await resolveAll(h.start(), bodies);
  assert.equal(h.el("hm-todo-n").textContent, "100"); assert.ok(!h.el("hm-todo").textContent.includes("不一致")); h.safe();
});
const malformed = [
  ["devices", {}], ["devices", { devices: null }], ["devices", { devices: [{ ...offline, online: "false" }], count: 1 }],
  ["devices", { devices: [{ ...offline, online: undefined }], count: 1 }],
  ["approvals", {}], ["approvals", { approvals: {}, count: 0 }],
  ["approvals", { approvals: [{ ...approval("synthetic-ap"), status: "approved" }], count: 1 }],
  ["unknowns", {}], ["unknowns", { commands: null }],
  ["unknowns", { commands: [{ ...unknown("synthetic-un"), state: "succeeded" }], total: 1 }],
  ["unknowns", { commands: [], total: "0" }],
  ["count", {}], ["count", { total: "0" }], ["count", { total: -1 }], ["count", { total: 0.5 }],
  ["count", { total: Number.MAX_SAFE_INTEGER + 1 }],
];
for (const [index, [source, body]] of malformed.entries()) {
  await test("malformed " + source + " response " + index + " cannot become an empty success", async () => {
    const h = homeHarness(); await settle(); const p = h.start(), bodies = empty(); bodies[source] = body;
    await resolveAll(p, bodies); const todo = h.el("hm-todo").textContent;
    assert.ok(todo.includes(sourceLabels[source] + "读取失败"), todo); assert.ok(!todo.includes(noItems)); h.safe();
  });
}
function permutations(xs) { return xs.length ? xs.flatMap((x, i) => permutations(xs.filter((_v, j) => i !== j)).map(rest => [x, ...rest])) : [[]]; }
await test("all 24 response orders retain late offline devices and task rows", async () => {
  for (const order of permutations(Object.keys(empty()))) {
    const h = homeHarness(); await settle(); const p = h.start(), bodies = empty();
    bodies.devices = { devices: [offline], count: 1 };
    bodies.approvals = { approvals: [approval("synthetic-ap")], count: 1, status: "pending" };
    for (const key of order) { p[key].resolve(response(bodies[key])); await settle(); }
    assert.ok(h.el("hm-todo").textContent.includes(offline.deviceName), order.join(","));
    assert.ok(h.el("hm-todo").textContent.includes("审批待决议"), order.join(","));
    assert.equal(h.el("hm-todo-n").textContent, "1"); h.safe();
  }
});
await test("refresh clears old evidence and fences previous-render completion", async () => {
  const h = homeHarness(); await settle(); const old = h.start(), newer = h.start();
  await resolveAll(newer); const todo = h.el("hm-todo").textContent;
  const bodies = empty(); bodies.devices = { devices: [offline], count: 1 }; await resolveAll(old, bodies);
  assert.equal(h.el("hm-todo").textContent, todo); assert.equal(h.el("hm-todo-n").textContent, "0"); h.safe();
});
await test("token replacement and page navigation fence old pending sources", async () => {
  const h = homeHarness(); await settle(); const old = h.start();
  h.sandbox.token = "synthetic-new-token"; h.route("#/devices");
  await resolveAll(old);
  assert.equal(h.el("crumb-view").textContent, "设备中心"); h.safe();
});
await test("count stays unknown until both task sources succeed", async () => {
  const h = homeHarness(); await settle(); const p = h.start(), bodies = empty();
  p.approvals.resolve(response(bodies.approvals)); await settle();
  assert.equal(h.el("hm-todo-n").textContent, "—");
  p.count.resolve(response(bodies.count)); await settle();
  assert.equal(h.el("hm-todo-n").textContent, "0", "device loading must not enter task count");
  p.unknowns.resolve(response(bodies.unknowns)); p.devices.resolve(response(bodies.devices)); await settle(); h.safe();
});
for (const status of [401, 403, 500]) await test("HTTP " + status + " leaves explicit local source errors", async () => {
  const h = homeHarness(); await settle(); const p = h.start(), bodies = empty();
  p.approvals.resolve(response({ error: "SYNTHETIC_ERROR" }, status));
  for (const key of ["devices", "unknowns", "count"]) p[key].resolve(response(bodies[key]));
  await settle(); assert.ok(h.el("hm-todo").textContent.includes("待决议审批读取失败"));
  assert.equal(h.el("hm-todo-n").textContent, "—"); h.safe();
});
await test("aborted read settles to error rather than permanent loading", async () => {
  const h = homeHarness(); await settle(); const p = h.start(), bodies = empty();
  const abort = new Error("synthetic timeout"); abort.name = "AbortError"; p.devices.reject(abort);
  for (const key of ["approvals", "unknowns", "count"]) p[key].resolve(response(bodies[key]));
  await settle(); assert.ok(h.el("hm-todo").textContent.includes("设备状态读取超时"), "abort is a timeout outcome, not a server rejection");
  assert.ok(!h.el("hm-todo").textContent.includes("设备状态读取失败"), "timeout must not be mislabeled as rejection");
  assert.ok(!h.el("hm-todo").textContent.includes("加载中")); h.safe();
});
await test("retry uses actual button, clears old rows, and cannot run from a stale closure", async () => {
  const h = homeHarness(); await settle(); const bodies = empty(); bodies.devices = { devices: [offline], count: 1 };
  await resolveAll(h.start(), bodies, ["approvals"]); const stale = h.el("hm-retry").onclick;
  const pending = h.prepare(); h.el("hm-retry").click(); await settle();
  assert.ok(!h.el("hm-todo").textContent.includes(offline.deviceName)); assert.equal(h.el("hm-todo-n").textContent, "—");
  await resolveAll(pending); const count = h.requests.length; stale(); await settle();
  assert.equal(h.requests.length, count, "previous retry must not refresh a new render"); h.safe();
});
await test("real clear-token handler invalidates an older home render", async () => {
  const h = homeHarness(); await settle(); const old = h.start();
  h.el("open-session").click(); const newer = h.prepare(); h.el("clear-token").click();
  await resolveAll(newer); const before = h.el("hm-todo").textContent;
  const bodies = empty(); bodies.devices = { devices: [offline], count: 1 }; await resolveAll(old, bodies);
  assert.equal(h.el("hm-todo").textContent, before); assert.equal(h.sandbox.token, ""); h.safe();
});
await test("save-token button invalidates old pending home evidence", async () => {
  const h = homeHarness(); await settle(); const old = h.start();
  h.el("open-session").click(); h.el("token").value = "synthetic-replacement";
  const newer = h.prepare(); h.el("save-token").click(); await resolveAll(newer);
  const before = h.el("hm-todo").textContent;
  const bodies = empty(); bodies.devices = { devices: [offline] }; await resolveAll(old, bodies);
  assert.equal(h.el("hm-todo").textContent, before); h.safe();
});
for (const reject of [false, true]) await test("six old sources cannot overwrite away-and-back home: reject=" + reject, async () => {
  const h = homeHarness(); await settle(); const oldAux = h.deferAuxiliary(), old = h.start();
  h.route("#/devices-pair"); const newAux = h.deferAuxiliary(), newer = h.start();
  newAux.overview.resolve(response({ devicesOnline: 7, devicesTotal: 9 }));
  newAux.recent.resolve(response({ commands: [] })); await resolveAll(newer);
  const before = ["hm-dev", "hm-devtotal", "hm-recent", "hm-todo", "hm-todo-n"].map(id => h.el(id).textContent);
  if (reject) { oldAux.overview.reject(new Error("synthetic old overview")); oldAux.recent.reject(new Error("synthetic old recent")); }
  else { oldAux.overview.resolve(response({ devicesOnline: 99, devicesTotal: 99 })); oldAux.recent.resolve(response({ commands: [unknown("synthetic-stale-recent")] })); }
  const bodies = empty(); bodies.devices = { devices: [offline] };
  await resolveAll(old, bodies, reject ? Object.keys(empty()) : []);
  assert.deepEqual(["hm-dev", "hm-devtotal", "hm-recent", "hm-todo", "hm-todo-n"].map(id => h.el(id).textContent), before); h.safe();
});
function saveHomeToken(h, value) {
  h.el("open-session").click(); h.el("token").value = value;
  const pending = h.prepare(); h.el("save-token").click(); return pending;
}
async function errorSources(p, status) {
  for (const key of Object.keys(p)) p[key].resolve(response({ error: "SYNTHETIC_OLD", message: "old credential response" }, status));
  await settle();
}
for (const status of [401, 403, 500]) await test("new B success retains feedback after old A HTTP " + status, async () => {
  const h = homeHarness(); await settle(); const old = saveHomeToken(h, "synthetic-A");
  await resolveAll(saveHomeToken(h, "synthetic-B"));
  const feedback = h.el("banner").textContent; h.sandbox.__lastSync = 123;
  await errorSources(old, status);
  assert.equal(h.el("banner").textContent, feedback); assert.equal(h.sandbox.__lastSync, 123); h.safe();
});
await test("new B failure is not cleared by old A success", async () => {
  const h = homeHarness(); await settle(); const old = saveHomeToken(h, "synthetic-A");
  const newer = saveHomeToken(h, "synthetic-B"); await errorSources(newer, 403);
  assert.ok(h.el("banner").textContent.includes("403")); const feedback = h.el("banner").textContent; h.sandbox.__lastSync = 123;
  await resolveAll(old); assert.equal(h.el("banner").textContent, feedback); assert.equal(h.sandbox.__lastSync, 123); h.safe();
});
await test("clear token resets feedback and fences old credential responses", async () => {
  const h = homeHarness(); await settle(); const old = saveHomeToken(h, "synthetic-A");
  h.sandbox.banner("synthetic old feedback"); h.sandbox.__lastSync = 123;
  h.el("open-session").click(); const newer = h.prepare(); h.el("clear-token").click();
  assert.equal(h.el("banner").textContent, ""); assert.equal(h.sandbox.__lastSync, null);
  await resolveAll(newer); h.sandbox.__lastSync = 456; await errorSources(old, 401);
  assert.equal(h.el("banner").textContent, ""); assert.equal(h.sandbox.__lastSync, 456); h.safe();
});
await test("A to B to A uses revision rather than token string equality", async () => {
  const h = homeHarness(); await settle(); const oldA = saveHomeToken(h, "synthetic-A");
  const oldB = saveHomeToken(h, "synthetic-B"); await resolveAll(saveHomeToken(h, "synthetic-A"));
  h.sandbox.__lastSync = 123; await errorSources(oldA, 401); await errorSources(oldB, 500);
  assert.equal(h.el("banner").textContent, ""); assert.equal(h.sandbox.__lastSync, 123); h.safe();
});
console.log(`Home pending-state: ${passed} passed / ${failed} failed`);
if (failed) process.exitCode = 1;
