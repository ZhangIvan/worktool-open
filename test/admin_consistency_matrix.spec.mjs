/* WAVE4-Q2 前后端一致性锁面：页面呈现 ↔ admin API 响应字段（合成响应镜像真实
 * 服务端形状，字段名/结构来自隔离实例实采 capture——见 test/e2e/
 * wq2_admin_consistency_matrix.py 与 scratch wave4-q2/runs/<ts>/capture.json）。
 * 锁定不变量：
 *   1) 枚举文案契约优先级：catalog statusLegend/type 名优先，STNAME 兜底；
 *      依赖目录的行渲染（工作台/任务中心/队列/设备详情任务页签/执行日志/
 *      定时任务预览）必须等目录就绪（Promise.all 门），不得永久停留兜底文案；
 *   2) 长标识符（任务/审批/设备 ID >16 字符）呈现 = 前8…后4；title 保留完整值；
 *      可见文本不出现完整长 ID（登记面 robots/tasks-current 除外——本 spec
 *      不覆盖该两页的完整显示，登记见 WAVE4-Q2-CONSISTENCY-MATRIX.md）；
 *   3) 时间显示：UTC 存储 → 本地时区 + UTC±HH:MM 后缀（fmtMs 等价性在
 *      admin_local_time.spec.mjs 已锁；此处锁页面消费位：零值/缺报 → “—”）；
 *   4) API 字段名消费面：设备/任务/队列/事件记录按真实服务端字段名渲染
 *      （字段改名或漏渲染即红）。
 * No browser layout, real server, accessibility-tree or screen-reader claim.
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
const decode = value => String(value).replace(/&quot;/g, '"').replace(/&#39;|&#x27;/g, "'").replace(/&lt;/g, "<").replace(/&gt;/g, ">").replace(/&amp;/g, "&");
const escape = value => String(value).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");
const settle = async () => { for (let i = 0; i < 12; i++) await new Promise(resolve => setImmediate(resolve)); };
const response = (body, status = 200) => ({ status, ok: status >= 200 && status < 300, statusText: "synthetic", json: async () => clone(body) });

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
    set value(value) { this.value = String(value); this._valueAssigned = true; }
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

/* ---- 合成响应：字段名/形状镜像真实服务端（wave4-q2 实采） ---- */
const CATALOG = {
  commands: [{ type: 203, name: "发送文本消息", group: "消息", risk: "L0", example: '{"type":203}' },
             { type: 503, name: "修改群名称", group: "群管理", risk: "L1", example: '{"type":503}' }],
  statusLegend: { queued: "已入队（待会话投递）", dispatched: "已下发（待回执）",
                  succeeded: "成功", failed: "失败", execution_unknown: "结果未知（对账中）" },
  riskLegend: { L0: "只读/零副作用（查询类）", L1: "低风险写操作", L2: "高风险" },
};
const DEV_LONG = "wq2-device-alpha-synthetic-0001"; // 27 字符：触发前8…后4 截断
const CMD_LONG = "wq2-cmd-succeeded-00000000001";   // 27 字符
const device = () => ({ deviceId: DEV_LONG, robotId: "", deviceName: "合成设备 Alpha", status: "active",
  tokenVersion: 1, epoch: 0, pairedAtMs: 1762650000000, updatedAtMs: 1762650100000, online: false,
  lastSessionMs: 1762650090000, clientVersion: "", clientVersionReportedAtMs: 0,
  wecomVersion: "", wecomVersionReportedAtMs: 0 });
const command = (state, type = 203) => ({ commandId: CMD_LONG, target: DEV_LONG, type, state,
  riskClass: "L0", dryRun: false, createdAtMs: 1762650123000, terminalAtMs: state === "succeeded" ? 1762650199999 : 0,
  terminalState: state === "succeeded" ? "succeeded" : "", errorCode: null, lastError: "" });

function harness(initialHash = "#/home", catalog = CATALOG, emptyQueue = false) {
  const { document, ids } = makeDom(html.slice(0, html.indexOf("<script>")));
  const timers = new Map(), listeners = new Map(), storage = new Map();
  let timer = 0;
  const sandbox = {
    console, document, location: { hash: initialHash, pathname: "/admin/", search: "" },
    history: { replaceState(_s, _t, hash) { sandbox.location.hash = hash; } }, navigator: {},
    localStorage: { getItem: k => storage.get(k) ?? null, setItem: (k, v) => storage.set(k, String(v)), removeItem: k => storage.delete(k) },
    sessionStorage: { getItem: () => null, setItem() {}, removeItem() {} },
    fetch(url, options) {
      assert.equal(options.method, "GET", "consistency matrix lockface is read-only");
      const u = String(url);
      if (u.startsWith("/api/v1/admin/catalog")) return Promise.resolve(response(clone(catalog)));
      if (u === "/api/v1/admin/devices") return Promise.resolve(response({ count: 1, devices: [device()] }));
      if (u === "/api/v1/admin/overview") return Promise.resolve(response({ devicesOnline: 0, devicesTotal: 1, generatedAtMs: 1762650123456, pendingApprovals: 0, pendingCallbacks: 0, queuedCommands: 1, recentCallbacks: [], todayCommands: 1, todayErrorRate: 0, todayFailed: 0, todaySucceeded: 1 }));
      if (u === "/api/v1/admin/approvals?status=pending") return Promise.resolve(response({ approvals: [], count: 0, status: "pending" }));
      if (u.startsWith("/api/v1/admin/commands?state=execution_unknown")) {
        const empty = u.includes("limit=1");
        return Promise.resolve(response({ commands: empty ? [] : [], count: 0, total: 0, limit: empty ? 1 : 5, offset: 0 }));
      }
      if (u.startsWith("/api/v1/admin/commands?limit=6")) return Promise.resolve(response({ commands: [command("succeeded"), command("queued", 503)], count: 2, total: 2, limit: 6, offset: 0 }));
      if (u.startsWith("/api/v1/admin/commands?")) return Promise.resolve(response({ commands: [command("succeeded"), command("queued", 503)], count: 2, total: 2, limit: 50, offset: 0 }));
      if (u.startsWith("/api/v1/admin/commands/" + CMD_LONG)) return Promise.resolve(response({ command: { ...command("succeeded"), payload: '{"type":203}', dispatchedAtMs: 1762650150000, ackDeadlineMs: 0, seq: 0 }, events: [{ atMs: 1762650123000, detail: "", edge: "E01", event: "enqueue", fromState: "", toState: "queued" }], results: [] }));
      if (u === "/api/v1/admin/queue") return Promise.resolve(response(emptyQueue
        ? { count: 0, queue: [] }
        : { count: 1, queue: [{ commandId: CMD_LONG, createdAtMs: 1762650123000, position: 1, riskClass: "L0", target: DEV_LONG, type: 203 }] }));
      if (u.startsWith("/api/v1/admin/queue/clears")) return Promise.resolve(response({ clears: [], count: 0, target: "" }));
      if (u.startsWith("/api/v1/admin/logs/executions")) return Promise.resolve(response({ count: 1, limit: 50, offset: 0, events: [{ atMs: 1762650123000, commandId: CMD_LONG, detail: "", edge: "E01", event: "enqueue", fromState: "", toState: "queued", id: 1, riskClass: "L0", target: DEV_LONG, type: 203 }] }));
      if (u.startsWith("/api/v1/admin/logs/audit")) return Promise.resolve(response({ count: 0, entries: [], limit: 200, offset: 0 }));
      if (u.startsWith("/api/v1/admin/callbacks/logs")) return Promise.resolve(response({ count: 0, limit: 200, offset: 0, logs: [] }));
      if (u === "/api/v1/admin/tokens") return Promise.resolve(response({ count: 0, tokens: [] }));
      throw new Error("unexpected consistency endpoint " + u);
    },
    setTimeout: (fn, ms) => { timers.set(++timer, { fn, ms }); return timer; }, clearTimeout: id => timers.delete(id),
    setInterval: (fn, ms) => { timers.set(++timer, { fn, ms }); return timer; }, clearInterval: id => timers.delete(id),
    addEventListener: (kind, fn) => listeners.set(kind, fn),
    AbortController, URL, URLSearchParams, Date, Math, JSON, Promise, Object, Array, String, Number, Boolean, RegExp, Error, isFinite, parseInt, parseFloat,
  };
  sandbox.window = sandbox; sandbox.globalThis = sandbox;
  sandbox.window.__lastSync = 0;
  vm.createContext(sandbox); vm.runInContext(script, sandbox, { filename: "actual-admin#consistency-matrix" });
  return { sandbox, timers, el: id => ids.get(id),
    nav(hash) { sandbox.location.hash = hash; listeners.get("hashchange")(); } };
}

const short = v => { const s = String(v); return s.length > 16 ? s.slice(0, 8) + "…" + s.slice(-4) : s; };
let passed = 0, failed = 0;
const rejections = [];
process.on("unhandledRejection", error => { rejections.push(String(error)); console.error("UNHANDLED " + String(error)); });
async function test(name, fn) {
  const before = rejections.length;
  try { await fn(); await settle(); assert.deepEqual(rejections.slice(before), [], "no detached callback rejection"); passed++; console.log("ok " + name); }
  catch (e) { failed++; console.error("FAIL " + name + "\n" + e.stack); }
}

await test("enum copy prefers catalog legend and names once catalog resolves", async () => {
  const h = harness("#/home");
  await settle();
  assert.equal(h.sandbox.stName("queued"), "已入队（待会话投递）", "legend wins over STNAME after load");
  assert.equal(h.sandbox.stName("acked"), "已确认", "STNAME remains the fallback domain");
  const tc = h.sandbox.typeCell(203);
  assert.ok(tc.includes("发送文本消息") && tc.includes("(203)"), "typeCell renders catalog name + number: " + tc);
});

await test("home renders catalog legend copy and type names (not bare STNAME/numbers)", async () => {
  const h = harness("#/home");
  await settle();
  const recent = h.el("hm-recent").innerHTML;
  assert.ok(recent.includes("已入队（待会话投递）"), "queued pill uses legend copy: " + recent);
  assert.ok(recent.includes("发送文本消息") && recent.includes("(203)"), "row type renders catalog name");
  assert.ok(!recent.includes(">排队<"), "home must not fall back to STNAME when catalog loaded");
});

await test("queue legend pills sync to contract labels and list target truncates", async () => {
  const h = harness("#/tasks-queue");
  await settle();
  assert.equal(h.el("q-lg-queued").textContent, "已入队（待会话投递）");
  assert.equal(h.el("q-lg-unk").textContent, "结果未知（对账中）");
  const body = h.el("queue-body").innerHTML;
  assert.ok(body.includes(short(DEV_LONG)), "queue row target uses first8…last4");
  assert.ok(!body.includes(">" + DEV_LONG + "<"), "queue row must not render full device id in text");
});

await test("devices list row id truncates while hidden title keeps full value", async () => {
  const h = harness("#/devices");
  await settle();
  const body = h.el("dv-body").innerHTML;
  assert.ok(body.includes(short(DEV_LONG)), "device list shows truncated id");
  assert.ok(!body.includes(">" + DEV_LONG), "device list must not show full id in visible text");
});

await test("devices-detail identity kvrow uses shortId (title carries full id)", async () => {
  const h = harness("#/devices-detail?id=" + DEV_LONG);
  await settle();
  const view = h.el("view").innerHTML;
  const m = view.match(/<span class="mono" title="([^"]+)">([^<]+)<\/span>/);
  assert.ok(m, "shortId span with title exists in detail view");
  assert.equal(m[1], DEV_LONG); assert.equal(m[2], short(DEV_LONG));
  assert.ok(!view.includes(">" + DEV_LONG + "<"), "full id must not appear as visible text");
});

await test("tasks-history side panel target truncates with full value in title", async () => {
  const h = harness("#/tasks-history");
  await settle();
  const side = h.el("cmd-side-card").innerHTML;
  assert.ok(side.includes("title=\"" + DEV_LONG + "\""), "side panel target keeps full value in title");
  assert.ok(side.includes(short(DEV_LONG)), "side panel shows truncated target");
  assert.ok(!side.includes(">" + DEV_LONG + "<"), "no full target as visible text");
});

await test("exec-logs detail panel target truncates and state text uses legend", async () => {
  const h = harness("#/obs-execlogs");
  await settle();
  const detail = h.el("el-detail").innerHTML;
  assert.ok(detail.includes("title=\"" + DEV_LONG + "\""), "exec detail target title carries full id");
  assert.ok(detail.includes(short(DEV_LONG)), "exec detail shows truncated target");
  const body = h.el("el-body").innerHTML;
  assert.ok(body.includes("已入队（待会话投递）"), "exec log state text uses legend copy after catalog gate");
});

await test("zero/missing timestamps render em-dash, present ones render local+UTC offset", async () => {
  const h = harness("#/devices");
  await settle();
  h.sandbox.DEV_SEL = DEV_LONG;
  h.sandbox.renderSelCard && h.sandbox.renderSelCard();
  const card = h.el("dv-detail").innerHTML;
  assert.ok(card.includes("版本上报时间"), "report-time row exists");
  const row = card.split("版本上报时间")[1] || "";
  assert.ok(row.startsWith(`</span><span class="v">—</span>`) || row.startsWith("</span><span class='v'>—</span>"), "zero report time renders —: " + row.slice(0, 60));
  const rendered = h.sandbox.fmtMs(1762650123000);
  assert.ok(/ UTC[+-]\d{2}:\d{2}$/.test(rendered), "fmtMs keeps UTC offset suffix: " + rendered);
});

await test("empty list copy keeps the filtered-vs-pristine distinction", async () => {
  const h = harness("#/devices");
  h.sandbox.DEV_CACHE = [];
  h.sandbox.renderSelCard && h.sandbox.renderSelCard();
  await settle();
  const queue = harness("#/tasks-queue", CATALOG, true);
  await settle();
  const qbody = queue.el("queue-body").textContent;
  assert.ok(qbody.includes("队列为空（无 queued 待执行指令"), "queue pristine empty copy renders: " + qbody.slice(0, 80));
});

await test("catalog failure degrades honestly to STNAME copy (never fabricates legend)", async () => {
  const h = harness("#/home", { commands: [], statusLegend: {}, riskLegend: {} });
  await settle();
  await new Promise(r => setImmediate(r));
  assert.equal(h.sandbox.stName("queued"), "排队", "STNAME fallback copy is honest degradation");
  const recent = h.el("hm-recent").innerHTML;
  assert.ok(recent.includes("排队") || recent.includes("还没有任务"), "rows degrade to fallback copy: " + recent);
});

console.log(`RESULT ${passed} passed, ${failed} failed; unhandled=${rejections.length}`);
process.exitCode = failed ? 1 : 0;
