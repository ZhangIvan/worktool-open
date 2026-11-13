/* V2-U02-STATES 车道补齐格回归：home/devices-detail/tasks-approvals 过期响应、
 * tasks-cron 离线未知、obs-execlogs 过期响应、int-deliveries 局部失败+过期响应、
 * audit 局部失败+过期响应。真实 admin/index.html 全脚本 + Node VM 合成 DOM；
 * 不做浏览器布局/真实服务端声明（浏览器取证另见隔离 E2E 采集）。
 * 断言口径：保留最近一次成功数据（stalebox 保留箱）+ 晚响应不覆盖 + 首载错误行不回退。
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
const clone = value => JSON.parse(JSON.stringify(value));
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
    get outerHTML() { const attrs = Object.entries(this.attributes).map(([key, value]) => ` ${key}="${value}"`).join(""); return `<${this.tagName.toLowerCase()}${attrs}>${this.innerHTML}</${this.tagName.toLowerCase()}>`; }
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
      } else stack.at(-1).childNodes.push({ nodeType: 3, textContent: token, parentNode: stack.at(-1) });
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
const decode = value => String(value).replace(/&quot;/g, '"').replace(/&#39;|&#x27;/g, "'").replace(/&lt;/g, "<").replace(/&gt;/g, ">").replace(/&amp;/g, "&");

function harness(initialHash = "#/home") {
  const { document, ids } = makeDom(html.slice(0, html.indexOf("<script>")));
  const timers = new Map(), listeners = new Map(), storage = new Map(), requests = [];
  let timer = 0;
  const sandbox = {
    console, document, location: { hash: initialHash, pathname: "/admin/", search: "" },
    history: { replaceState(_s, _t, hash) { sandbox.location.hash = hash; } }, navigator: {},
    localStorage: { getItem: k => storage.get(k) ?? null, setItem: (k, v) => storage.set(k, String(v)), removeItem: k => storage.delete(k) },
    sessionStorage: { getItem: () => null, setItem() {}, removeItem() {} },
    fetch(url, options = {}) {
      const u = String(url);
      const d = deferred();
      requests.push({ url: u, options, ...d });
      return d.promise;
    },
    setTimeout: (fn, ms) => { timers.set(++timer, { fn, ms }); return timer; }, clearTimeout: id => timers.delete(id),
    setInterval: (fn, ms) => { timers.set(++timer, { fn, ms }); return timer; }, clearInterval() {},
    addEventListener: (kind, fn) => listeners.set(kind, fn),
    AbortController, URL, URLSearchParams, Date, Math, JSON, Promise, Object, Array, String, Number, Boolean, RegExp, Error, isFinite, parseInt, parseFloat,
  };
  sandbox.window = sandbox; sandbox.globalThis = sandbox;
  sandbox.window.__lastSync = null;
  vm.createContext(sandbox); vm.runInContext(script, sandbox, { filename: "actual-admin#u02-states-completion" });
  return {
    sandbox, requests, timers,
    el(id) { const el = ids.get(id); assert.ok(el, `element ${id} exists`); return el; },
    maybe(id) { return ids.get(id) || null; },
    pending(sub) { return requests.filter(r => !r.settled && r.url.includes(sub)); },
    async take(sub) { await settle(); const r = this.pending(sub)[0]; assert.ok(r, `pending request containing "${sub}"`); return r; },
    async resolve(sub, body, status = 200) { const r = await this.take(sub); r.settled = true; r.resolve(response(body, status)); await settle(); return r; },
    async reject(sub, error) { const r = await this.take(sub); r.settled = true; r.reject(error); await settle(); return r; },
    async rejectAll(subs, error) { await settle(); for (const s of subs) { for (const r of this.pending(s)) { r.settled = true; r.reject(error); } } await settle(); },
    nav(hash) { sandbox.location.hash = hash; listeners.get("hashchange")(); },
    saveToken(value) { ids.get("open-session").click(); ids.get("token").value = value; ids.get("save-token").click(); },
  };
}
const netError = () => new Error("synthetic network failure");
const abortError = () => { const e = new Error("synthetic abort"); e.name = "AbortError"; return e; };

let passed = 0, failed = 0;
const rejections = [];
process.on("unhandledRejection", error => { rejections.push(String(error)); console.error("UNHANDLED " + String(error)); });
async function test(name, fn) {
  const before = rejections.length;
  try { await fn(); await settle(); assert.deepEqual(rejections.slice(before), [], "no detached callback rejection"); passed++; console.log("ok " + name); }
  catch (e) { failed++; console.error("FAIL " + name + "\n" + e.stack); }
}

/* ---------------- 共享合成数据 ---------------- */
const DEV_OFF = "u02-device-offline-synthetic-01";
const DEV_ON = "u02-device-online-synthetic-002";
const CMD_A = "u02cmda-synthetic-0000000001";
const CMD_B = "u02cmdb-synthetic-0000000002";
const APPROVAL_A = "u02-approval-synthetic-0001";
const device = (id, online, status = "active") => ({ deviceId: id, deviceName: "U02 " + id, online, status, robotId: "", lastSessionMs: 1, pairedAtMs: 1, clientVersion: "", wecomVersion: "" });
const command = (id, state, target = DEV_ON) => ({ commandId: id, type: 203, state, target, riskClass: "L0", dryRun: false, createdAtMs: 1762650123000, errorCode: null, lastError: "", terminalState: "" });
const approval = id => ({ approvalId: id, status: "pending", type: 203, target: DEV_ON, actor: "u02-actor", riskClass: "L2", reason: "", createdAtMs: 1762650123000, recurring: false });
const catalogBody = () => ({ commands: [], statusLegend: {}, riskLegend: {} });
const homeBodies = () => ({
  "/api/v1/admin/catalog": catalogBody(),
  "/api/v1/admin/overview": { devicesOnline: 1, devicesTotal: 2 },
  "state=execution_unknown&limit=1": { commands: [], count: 0, total: 1, limit: 1, offset: 0 },
  "/api/v1/admin/devices": { devices: [device(DEV_OFF, false), device(DEV_ON, true)] },
  "status=pending": { approvals: [approval(APPROVAL_A)], count: 1, status: "pending" },
  "state=execution_unknown&limit=5": { commands: [command(CMD_B, "execution_unknown", DEV_OFF)], count: 1, total: 1, limit: 5, offset: 0 },
  "limit=6": { commands: [command(CMD_A, "succeeded"), command(CMD_B, "failed", DEV_OFF)], count: 2, total: 2, limit: 6, offset: 0 },
});
async function resolveHome(h, bodies = homeBodies()) {
  for (const [sub, body] of Object.entries(bodies)) {
    for (const r of h.pending(sub)) { r.settled = true; r.resolve(response(body)); }
  }
  await settle();
}

/* ---------------- home 过期响应 ---------------- */
await test("home: re-entry refresh failure retains last successful panels + stale box", async () => {
  const h = harness("#/home");
  await resolveHome(h);
  assert.ok(h.el("hm-topo").textContent.includes("U02 " + DEV_OFF), "initial offline device painted");
  assert.equal(h.el("hm-off").textContent, "1");
  assert.ok(h.el("hm-recent").textContent.includes(CMD_A.slice(0, 8)), "initial recent row painted");
  h.nav("#/devices");
  await h.resolve("/api/v1/admin/devices", { devices: [] });
  h.nav("#/home");
  await h.rejectAll(Object.keys(homeBodies()), netError());
  assert.ok(h.el("hm-recent").innerHTML.includes(CMD_A.slice(0, 8)), "recent rows retained after refresh failure");
  assert.ok(h.el("hm-recent").innerHTML.includes(CMD_B.slice(0, 8)), "failed-task row retained");
  assert.ok(!h.el("hm-recent").textContent.includes("加载失败"), "retention must not degrade to error row");
  assert.equal(h.el("hm-off").textContent, "1", "offline count retained, not zeroed to —");
  assert.equal(h.el("hm-paused").textContent, "0");
  assert.ok(h.el("hm-topo").textContent.includes("U02 " + DEV_OFF), "topo retained");
  assert.ok(h.el("hm-todo").textContent.includes("U02 " + DEV_OFF), "todo offline row retained");
  assert.ok(h.el("hm-todo").textContent.includes("读取失败"), "per-source error note still honest");
  assert.equal(h.el("hm-todo-n").textContent, "—", "unconfirmed count badge stays unknown");
  assert.ok(h.el("hm-stale").textContent.includes("已保留最近一次成功数据"), "stale keep box painted");
  assert.ok(h.el("hm-stale").textContent.includes("刷新失败"), "stale box names the failure");
  assert.ok(h.el("hm-todo").textContent.includes("刷新核对"), "retry affordance remains");
});
await test("home: successful re-entry refresh clears the stale box and paints new data", async () => {
  const h = harness("#/home");
  await resolveHome(h);
  h.nav("#/devices"); await h.resolve("/api/v1/admin/devices", { devices: [] });
  h.nav("#/home"); await h.rejectAll(Object.keys(homeBodies()), netError());
  assert.ok(h.el("hm-stale").textContent.length > 0);
  h.nav("#/devices"); await h.resolve("/api/v1/admin/devices", { devices: [] });
  h.nav("#/home");
  const bodies = homeBodies();
  bodies["/api/v1/admin/overview"] = { devicesOnline: 2, devicesTotal: 2 };
  bodies["limit=6"] = { commands: [command("u02cmdf-synthetic-0000000003", "queued")], count: 1, total: 1, limit: 6, offset: 0 };
  await resolveHome(h, bodies);
  assert.equal(h.el("hm-stale").innerHTML, "", "stale box cleared on success");
  assert.ok(h.el("hm-recent").innerHTML.includes("u02cmdf-"), "fresh row replaces retained rows");
  assert.ok(!h.el("hm-recent").innerHTML.includes("u02cmda-"), "retained row replaced");
  assert.equal(h.el("hm-off").textContent, "1", "fresh offline count");
});
await test("home: credential change invalidates retention cache (no cross-token replay)", async () => {
  const h = harness("#/home");
  await resolveHome(h);
  h.saveToken("u02-synthetic-token-b");
  await h.rejectAll(Object.keys(homeBodies()), netError());
  assert.equal(h.el("hm-off").textContent, "—", "stale cache must not cross auth revision");
  assert.ok(h.el("hm-recent").textContent.includes("加载失败"), "first failure after token change shows error row");
  assert.equal(h.el("hm-stale").innerHTML, "", "no stale keep box without usable cache");
  assert.ok(!h.el("hm-todo").textContent.includes("U02 " + DEV_OFF), "old token data not replayed");
});
await test("home: per-panel revision stamps — panel A success cannot promote panel B's old-token cache (F-F)", async () => {
  const h = harness("#/home");
  await resolveHome(h);
  assert.ok(h.el("hm-topo").textContent.includes("U02 " + DEV_OFF), "token A topology painted initially");
  h.saveToken("u02-synthetic-token-b");
  // 令牌 B 下：overview（面板 A）以新数据成功；devices（面板 B）失败——
  // 共享栅栏实现会因 A 先成功提权代次，B 误放旧令牌设备数据；独立代次戳必须拒绝回放。
  // F-G 修复（W6 复核）：resolve 与 reject 之间必须排空微任务（await settle()），
  // 使 devices 失败确定发生在 overview 成功提权栅栏【之后】——对共享栅栏旧实现
  // 本负例必须红（B 回放旧令牌数据）；同批 resolve+reject 时 api() 拒绝路径微
  // 任务跳数少、devices.catch 恒先于 overview.then，旧实现会假绿（不判别）。
  const bodies = homeBodies();
  bodies["/api/v1/admin/overview"] = { devicesOnline: 9, devicesTotal: 9 };
  for (const sub of ["/api/v1/admin/catalog", "/api/v1/admin/overview", "state=execution_unknown&limit=1",
                     "status=pending", "state=execution_unknown&limit=5", "limit=6"]) {
    for (const r of h.pending(sub)) { r.settled = true; r.resolve(response(bodies[sub])); }
  }
  await settle(); // 真实时序：面板 A 成功先结算（旧实现此刻提权共享栅栏）
  for (const r of h.pending("/api/v1/admin/devices")) { r.settled = true; r.reject(netError()); }
  await settle();
  assert.equal(h.el("hm-dev").textContent, "9", "panel A (overview) paints NEW token data");
  assert.equal(h.el("hm-off").textContent, "—", "panel B (devices) failure must NOT replay old-token cache");
  assert.ok(h.el("hm-topo").textContent.includes("加载失败"), "topo shows honest failure instead of old-token topology");
  assert.ok(!h.el("hm-topo").textContent.includes("U02 " + DEV_OFF), "old-token device absent from topo");
  assert.ok(!h.el("hm-todo").textContent.includes("U02 " + DEV_OFF), "old-token offline device not replayed in todo");
  assert.equal(h.el("hm-stale").innerHTML, "", "no keep box: no panel legitimately holds same-token cache");
});

/* ---------------- devices-detail 过期响应 ---------------- */
await test("devices-detail: internal refresh failure replays last device + stale box + retry", async () => {
  const h = harness("#/devices-detail?id=" + DEV_ON);
  await h.resolve("/api/v1/admin/catalog", catalogBody());
  await h.resolve("/api/v1/admin/devices", { devices: [device(DEV_ON, true)] });
  assert.ok(h.maybe("dd-toggle"));
  h.el("dd-toggle").click();
  h.el("modal-ok").click();
  const op = await h.take("/" + DEV_ON + "/pause");
  op.settled = true; op.resolve(response({ changed: true })); await settle();
  await h.reject("/api/v1/admin/devices", netError());
  assert.ok(h.maybe("dd-toggle"), "cached detail repainted, not a bare retry box");
  assert.ok(h.el("dd-stale").textContent.includes("已保留最近一次成功数据"), "dd-stale keep box painted");
  assert.ok(h.el("dd-stale").textContent.includes("暂停/恢复/解绑/删除"), "danger-op caveat present");
  assert.ok(h.maybe("dd-stale-retry"), "stale box retry button exists");
  h.el("dd-stale-retry").click();
  await h.resolve("/api/v1/admin/devices", { devices: [{ ...device(DEV_ON, true), status: "paused" }] });
  assert.equal(h.el("dd-stale").innerHTML, "", "stale box cleared after successful retry");
  assert.ok(h.el("dd-toggle").textContent.includes("恢复"), "fresh state painted");
});
await test("devices-detail: confirmed missing device wins over stale replay; first failure keeps retry box", async () => {
  const h = harness("#/devices-detail?id=" + DEV_ON);
  await h.resolve("/api/v1/admin/catalog", catalogBody());
  await h.resolve("/api/v1/admin/devices", { devices: [] });
  assert.ok(h.el("dd-body").textContent.includes("设备不存在或已删除"), "successful empty read shows not-found");
  const h2 = harness("#/devices-detail?id=" + DEV_ON);
  await h2.resolve("/api/v1/admin/catalog", catalogBody());
  await h2.reject("/api/v1/admin/devices", netError());
  assert.ok(h2.el("dd-body").textContent.includes("设备信息加载失败"), "no-cache failure keeps retry box");
  assert.ok(h2.maybe("dd-retry"), "retry button present");
});

/* ---------------- tasks-approvals 过期响应 ---------------- */
await test("approvals: refresh failure retains rows + stale box; success clears", async () => {
  const h = harness("#/tasks-approvals");
  await h.resolve("/api/v1/admin/catalog", catalogBody());
  await h.resolve("/api/v1/admin/approvals", { approvals: [approval(APPROVAL_A)], count: 1, status: "pending" });
  const before = h.el("approvals-body").innerHTML;
  assert.ok(before.includes(APPROVAL_A.slice(0, 8)));
  h.el("refresh-approvals").click();
  await h.reject("/api/v1/admin/approvals", netError());
  assert.equal(h.el("approvals-body").innerHTML, before, "rows retained, not replaced by error row");
  assert.ok(h.el("ap-stale").textContent.includes("已保留最近一次成功数据"), "ap-stale keep box painted");
  h.el("refresh-approvals").click();
  await h.resolve("/api/v1/admin/approvals", { approvals: [approval("u02-approval-synthetic-0002")], count: 1, status: "pending" });
  assert.ok(h.el("approvals-body").innerHTML.includes("u02-approval-synthetic-0002".slice(0, 8)), "fresh rows painted");
  assert.equal(h.el("ap-stale").innerHTML, "", "stale box cleared");
});
await test("approvals: first-load failure still shows error row without stale box; timeout copy distinct", async () => {
  const h = harness("#/tasks-approvals");
  await h.resolve("/api/v1/admin/catalog", catalogBody());
  await h.reject("/api/v1/admin/approvals", netError());
  assert.ok(h.el("approvals-body").textContent.includes("加载失败"), "first failure = error row");
  assert.equal(h.el("ap-stale").innerHTML, "");
  h.el("refresh-approvals").click();
  await h.resolve("/api/v1/admin/approvals", { approvals: [approval(APPROVAL_A)], count: 1, status: "pending" });
  h.el("refresh-approvals").click();
  await h.reject("/api/v1/admin/approvals", abortError());
  assert.ok(h.el("ap-stale").textContent.includes("刷新超时"), "timeout distinguished from failure in keep box");
  assert.ok(h.el("approvals-body").innerHTML.includes(APPROVAL_A.slice(0, 8)), "rows retained on timeout");
});

/* ---------------- tasks-cron 离线未知 ---------------- */
const cronJob = (name, target, enabled, extra = {}) => ({ jobId: "u02-job-" + name, name, target, type: 203, riskClass: "L0", enabled, cronExpr: "0 8 * * *", lastFireMs: 1, nextFireMs: enabled ? 5 : 0, ...extra });
await test("cron: offline target / unknown result / unconfirmed devices are surfaced per row", async () => {
  const h = harness("#/tasks-cron");
  await h.resolve("/api/v1/admin/cron-jobs", { jobs: [
    cronJob("off", DEV_OFF, true),
    cronJob("on", DEV_ON, true),
    cronJob("disabledoff", DEV_OFF, false),
    cronJob("unk", DEV_ON, true, { lastResult: "execution_unknown" }),
  ], occurrences: [] });
  await h.resolve("/api/v1/admin/devices", { devices: [device(DEV_OFF, false), device(DEV_ON, true)] });
  await h.resolve("/api/v1/admin/catalog", catalogBody());
  const rowByName = name => {
    const hit = h.el("cj-body").querySelectorAll("tr").find(tr => (tr.querySelector(".cell-main")?.textContent || "") === name);
    assert.ok(hit, "cron row for job " + name);
    return hit.innerHTML;
  };
  const rowOff = rowByName("off");
  assert.ok(rowOff.includes("目标设备当前离线"), "offline target annotated");
  assert.ok(rowOff.includes("堆积保护"), "pile-up protection semantics stated");
  assert.ok(rowOff.includes("不自动补投"), "no-auto-replay stated");
  const rowOn = rowByName("on");
  assert.ok(!rowOn.includes("目标设备当前离线"), "online target not mislabeled");
  assert.ok(!rowOn.includes("设备在线状态未确认"), "online target needs no unconfirmed note");
  assert.ok(!rowOn.includes("目标未见于当前设备列表"), "present target not mislabeled as missing");
  const rowDisabled = rowByName("disabledoff");
  assert.ok(!rowDisabled.includes("离线"), "disabled job not annotated with firing semantics");
  const rowUnk = rowByName("unk");
  assert.ok(rowUnk.includes("结果未知（等待回执超时）"), "execution_unknown last result surfaced");
  assert.ok(rowUnk.includes("核对回执"), "check-record guidance present");
  assert.ok(rowUnk.includes("不重建相同计划"), "no blind recreate guidance");
});
await test("cron: devices read failure shows unconfirmed state, never guessed online/offline", async () => {
  const h = harness("#/tasks-cron");
  await h.resolve("/api/v1/admin/cron-jobs", { jobs: [cronJob("off", DEV_OFF, true)], occurrences: [] });
  await h.reject("/api/v1/admin/devices", netError());
  await h.resolve("/api/v1/admin/catalog", catalogBody());
  const rows = h.el("cj-body").textContent;
  assert.ok(rows.includes("设备在线状态未确认（设备列表读取失败）"), "honest unconfirmed note");
  assert.ok(!rows.includes("目标设备当前离线"), "must not guess offline");
});

/* ---------------- obs-execlogs 过期响应 ---------------- */
const execEvent = (id, edge = "E01") => ({ id, atMs: 1762650123000, commandId: id === 2 ? CMD_B : CMD_A, detail: "", edge, event: "enqueue", fromState: "", toState: "queued", riskClass: "L0", target: DEV_ON, type: 203 });
await test("execlogs: refresh failure retains rows/raw/detail + stale box; late response fenced", async () => {
  const h = harness("#/obs-execlogs");
  await h.resolve("/api/v1/admin/catalog", catalogBody());
  await h.resolve("/api/v1/admin/logs/executions", { events: [execEvent(1), execEvent(2)], count: 2, limit: 50, offset: 0 });
  const before = h.el("el-body").innerHTML;
  assert.ok(before.includes(CMD_A.slice(0, 8)));
  h.el("el-refresh").click();
  await h.reject("/api/v1/admin/logs/executions", netError());
  assert.equal(h.el("el-body").innerHTML, before, "rows retained");
  assert.ok(h.el("el-stale").textContent.includes("已保留最近一次成功数据"), "el-stale keep box painted");
  assert.ok(h.el("el-raw").textContent.includes(CMD_A), "raw JSON tab data retained");
  // F-A 修复（W6 独审）：删除 || textContent.length > 0 弱析取支——断言钉死为
  // 「详情面板仍持有保留的选中事件（关联任务可辨）」，非空壳即过。
  assert.ok(h.el("el-detail").textContent.includes(CMD_A.slice(0, 8)), "detail panel still holds the retained selection (" + CMD_A.slice(0, 8) + ")");
  h.el("el-refresh").click();
  const older = await h.take("/api/v1/admin/logs/executions");
  older.settled = true;
  h.el("el-refresh").click();
  const newer = await h.take("/api/v1/admin/logs/executions");
  assert.ok(older !== newer, "two concurrent refreshes");
  older.settled = true; older.resolve(response({ events: [execEvent(99)], count: 1, limit: 50, offset: 0 })); await settle();
  assert.equal(h.el("el-body").innerHTML, before, "late older response cannot overwrite");
  assert.ok(h.el("el-stale").textContent.includes("已保留最近一次成功数据"), "stale box not cleared by late older response");
  newer.settled = true; newer.resolve(response({ events: [{ ...execEvent(7), commandId: "u02cmdn-synthetic-0000000007", detail: "u02-newer-current-marker" }], count: 1, limit: 50, offset: 0 })); await settle();
  assert.ok(h.el("el-body").innerHTML.includes("u02-newer-current-marker"), "current response paints");
  assert.equal(h.el("el-stale").innerHTML, "", "stale box cleared by current success");
});
await test("execlogs: first-load failure keeps error row without stale box", async () => {
  const h = harness("#/obs-execlogs");
  await h.resolve("/api/v1/admin/catalog", catalogBody());
  await h.reject("/api/v1/admin/logs/executions", netError());
  assert.ok(h.el("el-body").textContent.includes("加载失败"));
  assert.equal(h.el("el-stale").innerHTML, "");
});

/* ---------------- int-deliveries 局部失败 + 过期响应 ---------------- */
const delivery = id => ({ id, kind: "exec_result", commandId: id === 2 ? CMD_B : CMD_A, status: "delivered", attempts: 1, nextAttemptAtMs: 0, lastError: "", updatedAtMs: 1762650123000 });
await test("deliveries: list refresh failure retains rows + hero/detail stay usable + late fence", async () => {
  const h = harness("#/int-deliveries");
  await h.resolve("/api/v1/admin/callbacks/logs", { logs: [delivery(1), delivery(2)], count: 2, limit: 50, offset: 0 });
  const first = h.el("cl-body").querySelector("[data-clrow]");
  assert.ok(first);
  first.click();
  assert.ok(h.el("cl-detail").textContent.includes("1"), "detail panel opens for selected event");
  const detailBefore = h.el("cl-detail").innerHTML;
  const before = h.el("cl-body").innerHTML;
  h.el("cl-refresh").click();
  await h.reject("/api/v1/admin/callbacks/logs", netError());
  assert.equal(h.el("cl-body").innerHTML, before, "delivery rows retained on failure");
  assert.ok(h.el("cl-stale").textContent.includes("已保留最近一次成功数据"), "cl-stale keep box painted");
  assert.equal(h.el("cl-detail").innerHTML, detailBefore, "detail panel unaffected (partial degradation only)");
  h.el("cl-refresh").click();
  const older = await h.take("/api/v1/admin/callbacks/logs");
  older.settled = true;
  h.el("cl-refresh").click();
  const newer = await h.take("/api/v1/admin/callbacks/logs");
  older.settled = true; older.resolve(response({ logs: [delivery(51)], count: 1, limit: 50, offset: 0 })); await settle();
  assert.equal(h.el("cl-body").innerHTML, before, "late older response cannot overwrite list");
  newer.settled = true; newer.resolve(response({ logs: [delivery(9)], count: 1, limit: 50, offset: 0 })); await settle();
  assert.ok(h.el("cl-body").innerHTML.includes("9"), "current response paints");
  assert.equal(h.el("cl-stale").innerHTML, "");
});

/* ---------------- audit 局部失败 + 过期响应 ---------------- */
const auditEntry = (id, kind = "admin_command_submitted") => ({ id, kind, subject: "u02-subject-" + id, detail: "u02-detail-" + id, atMs: 1762650123000 });
await test("audit: refresh failure retains table + al-stale now set + client filter still works", async () => {
  const h = harness("#/audit");
  await h.resolve("/api/v1/admin/logs/audit", { entries: [auditEntry(1), auditEntry(2, "device.pause")], count: 2, limit: 50, offset: 0 });
  const before = h.el("al-body").innerHTML;
  assert.ok(before.includes("u02-subject-1"));
  h.el("al-refresh").click();
  await h.reject("/api/v1/admin/logs/audit", netError());
  assert.equal(h.el("al-body").innerHTML, before, "audit rows retained (al-stale slot finally used)");
  assert.ok(h.el("al-stale").textContent.includes("已保留最近一次成功数据"), "al-stale keep box painted");
  h.el("al-q").value = "device.pause";
  h.el("al-q").dispatchEvent({ type: "input" });
  await settle();
  assert.ok(!h.el("al-body").innerHTML.includes("u02-subject-1"), "client keyword filter still filters retained data");
  assert.ok(h.el("al-body").innerHTML.includes("u02-subject-2"), "matching retained row still visible");
  h.el("al-q").value = "";
  h.el("al-q").dispatchEvent({ type: "input" });
  await settle();
  h.el("al-refresh").click();
  await h.resolve("/api/v1/admin/logs/audit", { entries: [auditEntry(31)], count: 1, limit: 50, offset: 0 });
  assert.ok(h.el("al-body").innerHTML.includes("u02-subject-31"), "fresh audit row painted");
  assert.equal(h.el("al-stale").innerHTML, "", "stale box cleared");
});
await test("audit: first-load failure keeps error row; late older response fenced", async () => {
  const h = harness("#/audit");
  await h.reject("/api/v1/admin/logs/audit", netError());
  assert.ok(h.el("al-body").textContent.includes("加载失败"), "first failure = error row");
  assert.equal(h.el("al-stale").innerHTML, "");
  h.el("al-refresh").click();
  const older = await h.take("/api/v1/admin/logs/audit");
  older.settled = true;
  h.el("al-refresh").click();
  const newer = await h.take("/api/v1/admin/logs/audit");
  older.settled = true; older.resolve(response({ entries: [auditEntry(77)], count: 1, limit: 50, offset: 0 })); await settle();
  assert.ok(!h.el("al-body").innerHTML.includes("u02-subject-77"), "late older success cannot paint over newer request state");
  newer.settled = true; newer.resolve(response({ entries: [auditEntry(8)], count: 1, limit: 50, offset: 0 })); await settle();
  assert.ok(h.el("al-body").innerHTML.includes("u02-subject-8"));
});

console.log(`U02 states completion: ${passed} passed / ${failed} failed`);
if (failed) process.exitCode = 1;
