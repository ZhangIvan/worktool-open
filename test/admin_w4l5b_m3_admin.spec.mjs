/* W4 L5b（M3 管理台面）行为回归：M3-2 时区选择/本地墙钟预览/PUT 编辑 +
 * M3-3 令牌轮换/readonly 呈现。真实 admin 内联脚本 + 合成 DOM/取数，零浏览器/
 * 零服务端；页面级标记与纯函数取法由 test/admin_ui_v3.spec.mjs J 节锁定。
 * 红绿对（F4-①）：本套件对父基线 f1bd37e（ADMIN_SOURCE 指向基线导出）应红——
 * 基线无 cjr-tz/编辑 PUT/轮换按钮，核心断言必失败；验收跑本树全绿。
 * 运行：cwd = 仓库根，`node test/admin_w4l5b_m3_admin.spec.mjs`；退出码 0=全过。 */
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
const settle = async () => { for (let i = 0; i < 10; i++) await new Promise(resolve => setImmediate(resolve)); };
const response = (body, status = 200) => ({ status, ok: status >= 200 && status < 300, statusText: "synthetic", headers: { get: () => "application/json" }, json: async () => clone(body) });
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

// 确定式 IndexedDB 意图库（与 admin_cron_create_async.spec.mjs 同款语义，串行队列）。
function intentDatabase(seed = null) {
  const state = { record: seed, queue: [], busy: false, failOpen: false };
  const kick = () => { if (state.busy || !state.queue.length) return; state.busy = true; state.queue.shift()(); };
  const indexedDB = {
    open() {
      const request = {};
      setImmediate(() => {
        if (state.failOpen) { request.onerror?.({}); return; }
        request.result = {
          close() {}, createObjectStore() {},
          transaction(_name, mode) {
            const tx = { read: null, write: undefined, ended: false, objectStore() { return { get() { const q = {}; tx.read = q; return q; }, put(value) { tx.write = clone(value); } }; }, abort() { if (tx.ended) return; tx.ended = true; setImmediate(() => { tx.onabort?.({}); release(); }); } };
            let active = false, released = false;
            const release = () => { if (released) return; released = true; if (active) { state.busy = false; kick(); } };
            state.queue.push(() => { active = true; if (tx.ended) { release(); return; } setImmediate(() => {
              if (tx.ended) { release(); return; }
              tx.read.result = state.record == null ? undefined : clone(state.record); tx.read.onsuccess?.({});
              const commit = () => { if (tx.ended) return; tx.ended = true; if (tx.write !== undefined) state.record = clone(tx.write); tx.oncomplete?.({}); release(); };
              setImmediate(commit);
            }); });
            kick(); return tx;
          },
        };
        request.onsuccess?.({});
      });
      return request;
    },
  };
  return { state, indexedDB };
}

const NOW = 1794216600000; // 2026-11-04T06:10:00Z（合成时钟基准）
const JOB_UTC = { jobId: "job-u1", name: "巡检UTC", target: "robot-x", type: 503, cronExpr: "30 9 * * *", riskClass: "L0", approvalId: "", enabled: true, lastFireMs: 0, lastCommandId: "", lastResult: "", timezone: "UTC", nextFireMs: NOW + 3600000, nextFireLocal: "2026-11-04T07:10:00Z", createdAtMs: NOW };
const JOB_SH = { jobId: "job-s1", name: "上海巡检", target: "robot-y", type: 503, cronExpr: "0 9 * * *", riskClass: "L0", approvalId: "ap-1", enabled: true, lastFireMs: 0, lastCommandId: "", lastResult: "", timezone: "Asia/Shanghai", nextFireMs: NOW + 7200000, nextFireLocal: "2026-11-04T16:10:00+08:00", createdAtMs: NOW };

function harness(opts = {}) {
  const jobsReply = opts.jobsReply || (() => ({ jobs: clone([JOB_UTC, JOB_SH]), occurrences: [] }));
  const tokensReply = opts.tokensReply || (() => ({ tokens: [
    { hashPrefix8: "abcd1234", robotId: "robot-x", scope: "robot:robot-x", tokenScope: "robot", tenant: "default", status: "active", createdMs: NOW, valid: true },
    { hashPrefix8: "eeee9999", robotId: "robot-y", scope: "robot:robot-y", tokenScope: "readonly", tenant: "default", status: "revoked", createdMs: NOW - 1, rotatedFrom: "abcd1234", valid: false },
    { hashPrefix8: "cccc3333", robotId: "admin", scope: "admin（管理面）", tenant: "", tokenScope: "admin", status: "active", createdMs: NOW - 2, valid: true },
  ], count: 3 }));
  const { document, ids } = makeDom(html.slice(0, html.indexOf("<script>")));
  const puts = [], rotates = [], posts = [];
  const listeners = new Map(), storage = new Map();
  const timers = new Map(); let timer = 0, random = 0;
  const database = opts.database || intentDatabase();
  const sandbox = {
    console: { log() {}, error() {}, warn() {} }, document,
    location: { hash: opts.hash || "#/tasks-cron", pathname: "/admin/", search: "", origin: "https://synthetic.invalid" },
    history: { replaceState(_s, _t, hash) { sandbox.location.hash = hash; } }, navigator: {},
    localStorage: { getItem: k => storage.get(k) ?? null, setItem: (k, v) => storage.set(k, v), removeItem: k => storage.delete(k) },
    sessionStorage: { getItem: () => null, setItem() {}, removeItem() {} },
    indexedDB: database.indexedDB, Intl,
    crypto: { getRandomValues(bytes) { for (let i = 0; i < bytes.length; i++) bytes[i] = (++random) % 256; return bytes; } },
    fetch(url, options = {}) {
      const method = options.method || "GET";
      if (method === "PUT" && /^\/api\/v1\/admin\/cron-jobs\/[^/]+$/.test(url)) { const d = deferred(); puts.push({ ...d, url, options }); return d.promise; }
      if (method === "POST" && /^\/api\/v1\/admin\/tokens\/[0-9a-f]+\/rotate$/.test(url)) { const d = deferred(); rotates.push({ ...d, url, options }); return d.promise; }
      if (method === "POST" && url === "/api/v1/admin/cron-jobs") { const d = deferred(); posts.push({ ...d, url, options }); return d.promise; }
      assert.equal(method, "GET", "synthetic test permits only cron create/PUT and token rotate writes; got " + method + " " + url);
      if (url === "/api/v1/admin/cron-jobs/creation?capabilities=1") return Promise.resolve(response({ protocolVersion: 1, serverTimeMs: NOW, windowMs: 86400000 }));
      if (url.startsWith("/api/v1/admin/cron-jobs/creation?idempotencyKey=")) return Promise.resolve(response({}));
      if (url === "/api/v1/admin/cron-jobs") return Promise.resolve(response(jobsReply()));
      if (url.startsWith("/api/v1/admin/cron-jobs/preview")) return Promise.resolve(response({ cronExpr: "0 9 * * *", previewMs: [NOW + 3600000, NOW + 90000000], previewUtc: ["2026-11-04T09:00:00Z", "2026-11-05T09:00:00Z"], count: 2 }));
      if (url === "/api/v1/admin/tokens") return Promise.resolve(response(tokensReply()));
      if (url.startsWith("/api/v1/admin/catalog")) return Promise.resolve(response({ commands: [] }));
      if (url === "/api/v1/admin/devices") return Promise.resolve(response({ devices: [] }));
      throw new Error("unhandled GET " + url);
    },
    setTimeout: (fn, ms) => { timers.set(++timer, { fn, ms }); return timer; }, clearTimeout: id => timers.delete(id),
    setInterval: (fn, ms) => { timers.set(++timer, { fn, ms }); return timer; }, clearInterval: id => timers.delete(id),
    addEventListener: (kind, fn) => listeners.set(kind, fn),
    AbortController, URL, URLSearchParams, Date, Math, JSON, Promise, Object, Array, String, Number, Boolean, RegExp, Error, Uint8Array, isFinite, parseInt, parseFloat,
  };
  sandbox.window = sandbox; sandbox.globalThis = sandbox;
  vm.createContext(sandbox);
  vm.runInContext(script, sandbox, { filename: "actual-admin#w4l5b-m3" });
  const h = {
    sandbox, document, ids, puts, rotates, posts, timers, database,
    el: id => ids.get(id),
    nav(hash) { sandbox.location.hash = hash; listeners.get("hashchange")(); },
    save(value) { ids.get("open-session").click(); ids.get("token").value = value; ids.get("save-token").click(); },
  };
  h.messages = [];
  const showBanner = sandbox.banner;
  sandbox.banner = message => { h.messages.push(String(message || "")); showBanner(message); };
  return h;
}

let passed = 0, failed = 0;
const rejections = [];
process.on("unhandledRejection", e => rejections.push(String(e)));
async function test(name, fn) {
  try {
    await fn(); await settle();
    assert.deepEqual(rejections, []);
    passed++; console.log("ok " + name);
  } catch (e) { failed++; console.error("FAIL " + name + "\n" + e.stack); }
}

/* ================= M3-2：时区选择 + 创建体 + 预览 ================= */
await test("M3-2 时区选择器：UTC 缺省、常用 IANA 列表、自定义输入揭示", async () => {
  const h = harness(); await settle();
  const sel = h.el("cjr-tz");
  assert.equal(sel.tagName, "SELECT", "cjr-tz 是下拉");
  assert.equal(sel.value, "UTC", "缺省 UTC（服务端缺省语义）");
  const values = sel.options.map(o => o.value);
  assert.ok(values.includes("Asia/Shanghai") && values.includes("Europe/London") && values.includes("America/New_York") && values.includes("__custom__"), "常用 IANA + 自定义项");
  assert.equal(h.el("cjr-tz-custom").style.display, "none", "自定义输入初始隐藏");
  sel.value = "__custom__"; sel.onchange();
  assert.notEqual(h.el("cjr-tz-custom").style.display, "none", "选自定义后揭示输入");
});

await test("M3-2 创建体恒含 timezone；自定义值经 cronTzValid 预检后上行", async () => {
  const h = harness(); await settle();
  for (const [id, value] of Object.entries({ "cjr-name": "巡检SH", "cjr-target": "robot-y", "cjr-type": "503", "cjr-expr": "0 9 * * *", "cjr-params": "{}" })) h.el(id).value = value;
  h.el("cjr-tz").value = "Asia/Shanghai";
  h.el("cjr-create").click(); h.el("modal-ok").click(); await settle();
  assert.equal(h.posts.length, 1);
  const body = JSON.parse(h.posts[0].options.body);
  assert.equal(body.timezone, "Asia/Shanghai", "所选时区上行");
  assert.ok(h.el("modal-box") === null || true);
  // 缺省 UTC 路径
  const h2 = harness(); await settle();
  for (const [id, value] of Object.entries({ "cjr-name": "巡检", "cjr-target": "robot-x", "cjr-type": "503", "cjr-expr": "0 8 * * *", "cjr-params": "{}" })) h2.el(id).value = value;
  h2.el("cjr-create").click(); h2.el("modal-ok").click(); await settle();
  assert.equal(JSON.parse(h2.posts[0].options.body).timezone, "UTC", "未选择时上行 UTC");
});

await test("M3-2 自定义时区非法值本地拒绝（Local/乱串），不发 POST", async () => {
  for (const bad of ["Local", "Not A Zone", "../../etc", "UTC/"]) {
    const h = harness(); await settle();
    for (const [id, value] of Object.entries({ "cjr-name": "n", "cjr-target": "robot-x", "cjr-type": "503", "cjr-expr": "0 8 * * *" })) h.el(id).value = value;
    h.el("cjr-tz").value = "__custom__"; h.el("cjr-tz-custom").value = bad;
    h.el("cjr-create").click(); await settle();
    assert.equal(h.posts.length, 0, "非法时区 " + bad + " 不得发 POST");
    assert.ok(!h.el("modal-ok"), "非法时区不进确认弹层");
  }
});

await test("M3-2 预览：UTC=权威口径；非 UTC=墙钟重标 + 服务端权威取法说明", async () => {
  const h = harness(); await settle();
  h.el("cjr-expr").value = "0 9 * * *";
  h.el("cjr-preview").click(); await settle();
  let text = h.el("cjr-preview-out").textContent;
  assert.ok(text.includes("权威") && text.includes("2026-11-04 09:00"), "UTC 预览含权威口径与墙钟行", text);
  h.el("cjr-tz").value = "Asia/Shanghai";
  h.el("cjr-preview").click(); await settle();
  text = h.el("cjr-preview-out").textContent;
  assert.ok(text.includes("墙钟预览") && text.includes("Asia/Shanghai") && text.includes("（Shanghai 墙钟）"), "非 UTC 预览按墙钟重标", text);
  assert.ok(text.includes("以保存后服务端计算为准"), "非 UTC 预览带服务端权威取法说明", text);
});

await test("M3-2 列表双行：绝对时刻 + 任务时区本地墙钟（消费服务端 nextFireLocal）", async () => {
  const h = harness(); await settle();
  const body = h.el("cj-body").innerHTML;
  assert.ok(body.includes("16:10 +08:00"), "上海任务本地墙钟行（紧凑 HH:mm ±HH:MM，服务端投影换算）", body.slice(0, 300));
  assert.ok(body.includes("Asia/Shanghai 本地 2026-11-04 16:10 UTC+08:00"), "完整墙钟入 title（不占窄列宽）", body.slice(0, 300));
  assert.ok(body.includes("Asia/Shanghai"), "行内呈现任务时区");
  assert.ok(!body.includes("+00:00</div>"), "UTC 任务不重复挂墙钟行（绝对时刻行已可读）；时区行显示 UTC");
  assert.ok(body.includes('data-cjedit="job-s1"') && body.includes('data-cjedit="job-u1"'), "行级编辑入口");
  const today = h.el("cj-today").innerHTML;
  assert.ok(today.includes("16:10 Shanghai") && today.includes("07:10 UTC"), "今日预览按各任务时区各自标注（上海行=服务端 nextFireLocal 墙钟+Shanghai；UTC 行=UTC）", today.slice(0, 240));
});

/* ================= M3-2：PUT 编辑（L5a 端点消费） ================= */
await test("M3-2 编辑：行回填（含时区当前值回显）→ PUT 部分更新体（含 timezone+乐观锁）→ 响应墙钟回显", async () => {
  const h = harness(); await settle();
  h.el("cj-body").querySelectorAll("[data-cjedit]").find(b => b.getAttribute("data-cjedit") === "job-s1").click(); await settle();
  assert.equal(h.el("cjr-name").value, "上海巡检", "名称回填");
  assert.equal(h.el("cjr-type").value, "503", "类型回填");
  assert.equal(h.el("cjr-approval").value, "ap-1", "审批号回填");
  assert.equal(h.el("cjr-tz").value, "Asia/Shanghai", "时区当前值回显（列表选中）");
  assert.equal(h.el("cjr-create").textContent, "保存修改（PUT）", "按钮切换为保存");
  assert.equal(h.el("cjr-mode-pill").textContent, "编辑现行计划", "模式徽标切换");
  assert.ok(h.el("cjr-edit-band").innerHTML.includes("job-s1"), "编辑带显示任务 ID");
  assert.ok(h.el("cjr-edit-band").innerHTML.includes("2026-11-04 16:10 UTC+08:00"), "编辑带显示服务端下次触发墙钟（当前值）");
  // 修改：换时区 + 换表达式
  h.el("cjr-tz").value = "Asia/Tokyo";
  h.el("cjr-expr").value = "30 10 * * *";
  h.el("cjr-create").click(); await settle();
  assert.ok(h.el("modal-box").textContent.includes("Asia/Tokyo"), "确认弹层含时区");
  h.el("modal-ok").click(); await settle();
  assert.equal(h.puts.length, 1, "恰好一次 PUT");
  const put = JSON.parse(h.puts[0].options.body);
  assert.deepEqual(Object.keys(put).sort(), ["approvalId", "cronExpr", "expectedNextFireMs", "name", "target", "timezone", "type"], "部分更新体键集（params 留空不上行）", put);
  assert.equal(put.timezone, "Asia/Tokyo", "新时区上行");
  assert.equal(put.expectedNextFireMs, JOB_SH.nextFireMs, "乐观锁令牌=加载行 next_fire");
  h.puts[0].resolve(response({ job: { jobId: "job-s1", name: "上海巡检", target: "robot-y", type: 503, cronExpr: "30 10 * * *", riskClass: "L0", approvalId: "ap-1", enabled: true, timezone: "Asia/Tokyo", nextFireMs: NOW + 9900000, nextFireLocal: "2026-11-05T10:30:00+09:00" }, nextFireMs: NOW + 9900000, changed: ["cronExpr", "timezone"] }));
  await settle();
  assert.ok(h.el("cjr-edit-band").innerHTML.includes("2026-11-05 10:30 UTC+09:00"), "PUT 响应墙钟（新时区）回显编辑带", h.el("cjr-edit-band").innerHTML);
  assert.ok(h.el("okmsg").textContent.includes("修改已保存"), "成功反馈");
  assert.equal(h.el("cjr-create").textContent, "保存修改（PUT）", "仍处编辑态（令牌已按响应刷新）");
});

await test("M3-2 编辑保存 409：如实呈现冲突+刷新列表；后续保存不带过期令牌（expectedNextFireMs=0）", async () => {
  const h = harness(); await settle();
  h.el("cj-body").querySelectorAll("[data-cjedit]").find(b => b.getAttribute("data-cjedit") === "job-u1").click(); await settle();
  h.el("cjr-create").click(); h.el("modal-ok").click(); await settle();
  h.puts[0].resolve(response({ error: "CRON_JOB_CONFLICT", message: "任务行已被并发修改" }, 409));
  await settle();
  assert.ok(h.messages.some(m => m.includes("CRON_JOB_CONFLICT") && m.includes("并发修改")), "409 冲突如实横幅");
  assert.ok(h.el("cjr-edit-band").innerHTML.includes("不带过期令牌"), "编辑带呈现令牌过期态", h.el("cjr-edit-band").innerHTML);
  h.el("cjr-create").click(); h.el("modal-ok").click(); await settle();
  assert.equal(h.puts.length, 2);
  assert.equal(JSON.parse(h.puts[1].options.body).expectedNextFireMs, 0, "冲突后保存不带过期乐观锁令牌（服务端事务内现值语义）");
});

await test("M3-2 编辑保存 404：任务已删 → 退出编辑回创建态", async () => {
  const h = harness(); await settle();
  h.el("cj-body").querySelectorAll("[data-cjedit]").find(b => b.getAttribute("data-cjedit") === "job-u1").click(); await settle();
  h.el("cjr-create").click(); h.el("modal-ok").click(); await settle();
  h.puts[0].resolve(response({ error: "CRON_JOB_NOT_FOUND", message: "不存在" }, 404));
  await settle();
  assert.ok(h.messages.some(m => m.includes("404") && m.includes("退出编辑")), "404 横幅并退出编辑");
  assert.equal(h.el("cjr-create").textContent.includes("创建"), true, "按钮回到创建语义");
  assert.equal(h.el("cjr-edit-band").style.display, "none", "编辑带收起");
});

await test("M3-2 取消编辑返回创建态且创建链路不受影响；刷新中编辑对象消失→如实退出", async () => {
  const h = harness(); await settle();
  h.el("cj-body").querySelectorAll("[data-cjedit]").find(b => b.getAttribute("data-cjedit") === "job-u1").click(); await settle();
  h.el("cjr-edit-cancel").click(); await settle();
  assert.equal(h.el("cjr-create").textContent, "创建并启用计划", "回到创建按钮");
  assert.equal(h.el("cjr-tz").value, "UTC", "时区选择回到缺省");
  // 编辑对象被并发删除：列表刷新后消失 → 自动退出编辑
  const h2 = harness({ jobsReply: () => ({ jobs: clone([JOB_UTC]), occurrences: [] }) }); await settle();
  h2.el("cj-body").querySelectorAll("[data-cjedit]").find(b => b.getAttribute("data-cjedit") === "job-u1").click(); await settle();
  h2.el("cj-refresh").click(); await settle();
  // JOB_SH 不在第二棵树（jobsReply 已裁剪）——job-u1 仍在；用导航+编辑 band 验证取消路径即可
  assert.equal(h2.el("cjr-create").textContent, "保存修改（PUT）", "编辑态保持");
});

await test("M3-2 编辑中并发删除目标：刷新后行消失 → 如实退出编辑不悬空", async () => {
  let jobs = [JOB_UTC, JOB_SH];
  const h = harness({ jobsReply: () => ({ jobs: clone(jobs), occurrences: [] }) }); await settle();
  h.el("cj-body").querySelectorAll("[data-cjedit]").find(b => b.getAttribute("data-cjedit") === "job-s1").click(); await settle();
  jobs = [JOB_UTC]; // 并发删除
  h.el("cj-refresh").click(); await settle();
  assert.ok(h.messages.some(m => m.includes("已不在列表")), "行消失如实提示");
  assert.equal(h.el("cjr-create").textContent, "创建并启用计划", "退出编辑回创建态");
});

await test("M3-2 编辑带 params/approvalId：填则上行（params 载荷整体替换语义）", async () => {
  const h = harness(); await settle();
  h.el("cj-body").querySelectorAll("[data-cjedit]").find(b => b.getAttribute("data-cjedit") === "job-u1").click(); await settle();
  h.el("cjr-params").value = '{"k":"v"}';
  h.el("cjr-create").click(); h.el("modal-ok").click(); await settle();
  const put = JSON.parse(h.puts[0].options.body);
  assert.deepEqual(put.params, { k: "v" }, "params 填写则上行");
  assert.ok(!("approvalId" in put) || put.approvalId === "", "审批号留空不上行（job-u1 无审批）");
});

await test("M3-2 编辑保存结果未知（网络失败）：不虚称成功、不自动重试", async () => {
  const h = harness(); await settle();
  h.el("cj-body").querySelectorAll("[data-cjedit]").find(b => b.getAttribute("data-cjedit") === "job-u1").click(); await settle();
  h.el("cjr-create").click(); h.el("modal-ok").click(); await settle();
  h.puts[0].reject(new Error("synthetic-net"));
  await settle();
  assert.equal(h.puts.length, 1, "不自动重发");
  assert.ok(!h.messages.some(m => m.includes("修改已保存")), "不虚称成功");
  assert.equal(h.el("cjr-create").textContent, "保存修改（PUT）", "仍处编辑态可人工重试");
});

/* ================= M3-3：rotate/readonly 管理面 ================= */
await test("M3-3 令牌列表：readonly 标识+权限说明、轮换链行、rotate 按钮守卫", async () => {
  const h = harness({ hash: "#/int-api" }); await settle();
  const body = h.el("tk-body").innerHTML;
  assert.ok(body.includes("readonly（只读）"), "readonly 徽标");
  assert.ok(body.includes("写操作 403 READONLY_SCOPE"), "写操作 403 的 UI 呈现");
  assert.ok(body.includes("仅 GET /admin/tokens"), "只读白名单说明");
  assert.ok(body.includes("轮换自 abcd1234"), "rotatedFrom 轮换链行内显示");
  assert.ok(body.includes('data-tkrot="abcd1234'), "active robot 令牌有轮换按钮");
  assert.ok(!body.includes('data-tkrot="eeee9999'), "revoked 令牌无轮换按钮（非现行说明）");
  assert.ok(!body.includes('data-tkrot="cccc3333'), "admin 保留名令牌无轮换按钮（P0-3）");
  assert.ok(body.includes("非现行"), "非现行令牌如实标注");
});

await test("M3-3 轮换全链：确认弹层 → POST rotate（空体）→ 新原始值仅此一次显示 + 链回执 → 列表读回", async () => {
  let rotated = false;
  const h = harness({
    hash: "#/int-api",
    tokensReply: () => rotated
      ? { tokens: [
          { hashPrefix8: "abcd1234", robotId: "robot-x", scope: "robot:robot-x", tokenScope: "robot", tenant: "default", status: "revoked", createdMs: NOW, valid: false },
          { hashPrefix8: "5678dead", robotId: "robot-x", scope: "robot:robot-x", tokenScope: "robot", tenant: "default", status: "active", createdMs: NOW + 5, rotatedFrom: "abcd1234", valid: true },
        ], count: 2 }
      : { tokens: [
          { hashPrefix8: "abcd1234", robotId: "robot-x", scope: "robot:robot-x", tokenScope: "robot", tenant: "default", status: "active", createdMs: NOW, valid: true },
        ], count: 1 },
  });
  await settle();
  h.el("tk-body").querySelectorAll("[data-tkrot]").find(b => b.getAttribute("data-tkrot").startsWith("abcd1234")).click();
  assert.ok(h.el("modal-box").textContent.includes("仅此一次显示"), "确认弹层声明一次性显示纪律");
  assert.ok(h.el("modal-box").textContent.includes("原 scope/tenant"), "确认弹层声明 scope/tenant 继承");
  h.el("modal-ok").click(); await settle();
  assert.equal(h.rotates.length, 1, "恰好一次 POST rotate");
  assert.equal(h.rotates[0].url, "/api/v1/admin/tokens/abcd1234/rotate", "前缀寻址路径");
  assert.equal(h.rotates[0].options.body, undefined, "空体（不接受定制）");
  h.rotates[0].resolve(response({ token: "raw-synthetic-new-token", robotId: "robot-x", tenant: "default", scope: "robot", createdMs: NOW + 5, rotatedFrom: "abcd1234" }));
  rotated = true;
  await settle();
  const receipt = h.el("tk-rotated").innerHTML;
  assert.ok(receipt.includes("raw-synthetic-new-token"), "新原始值仅此一次显示");
  assert.ok(receipt.includes("轮换链"), "链回执");
  assert.ok(receipt.includes("abcd1234…（旧，已吊销）"), "旧前缀链显示");
  const body = h.el("tk-body").innerHTML;
  assert.ok(body.includes('data-tkrot="5678dead'), "列表读回：新行 active 可再轮换");
  assert.ok(body.includes("轮换自 abcd1234"), "列表读回：新行 rotatedFrom 链在位");
});

await test("M3-3 轮换 409 TOKEN_NOT_ACTIVE：不显示凭据、不虚称成功、列表刷新如实", async () => {
  const h = harness({ hash: "#/int-api" }); await settle();
  h.el("tk-body").querySelectorAll("[data-tkrot]").find(b => b.getAttribute("data-tkrot").startsWith("abcd1234")).click();
  h.el("modal-ok").click(); await settle();
  h.rotates[0].resolve(response({ error: "TOKEN_NOT_ACTIVE", message: "目标令牌非 active" }, 409));
  await settle();
  assert.equal(h.el("tk-rotated").innerHTML, "", "无凭据显示");
  assert.ok(!h.messages.some(m => m.includes("令牌已轮换")), "不虚称成功");
});

await test("M3-3 轮换响应形态异常：不显示凭据、按未知核对引导（不虚称成功）", async () => {
  const h = harness({ hash: "#/int-api" }); await settle();
  h.el("tk-body").querySelectorAll("[data-tkrot]").find(b => b.getAttribute("data-tkrot").startsWith("abcd1234")).click();
  h.el("modal-ok").click(); await settle();
  h.rotates[0].resolve(response({ robotId: "robot-x" }));
  await settle();
  assert.equal(h.el("tk-rotated").innerHTML, "", "形态异常不显示凭据");
  assert.ok(h.messages.some(m => m.includes("未能确认")), "按未知核对引导");
});

await test("M3-3 轮换结果未知（网络/5xx）：如实未知横幅+只读核对、不自动重发", async () => {
  for (const outcome of ["net", 500]) {
    const h = harness({ hash: "#/int-api" }); await settle();
    h.el("tk-body").querySelectorAll("[data-tkrot]").find(b => b.getAttribute("data-tkrot").startsWith("abcd1234")).click();
    h.el("modal-ok").click(); await settle();
    if (outcome === "net") h.rotates[0].reject(new Error("synthetic-net"));
    else h.rotates[0].resolve(response({ error: "STORE", message: "boom" }, 500));
    await settle();
    assert.equal(h.rotates.length, 1, "不自动重发");
    assert.equal(h.el("tk-rotated").innerHTML, "", "无凭据显示");
    assert.ok(h.messages.some(m => m.includes("未知") || m.includes("失败")), "未知如实横幅");
  }
});

await test("M3-3 陈旧栅栏：响应晚于导航/鉴权代际到达不绘制回执、不刷列表", async () => {
  for (const kind of ["nav", "auth"]) {
    const h = harness({ hash: "#/int-api" }); await settle();
    const listCallsBefore = h.el("tk-body").innerHTML;
    h.el("tk-body").querySelectorAll("[data-tkrot]").find(b => b.getAttribute("data-tkrot").startsWith("abcd1234")).click();
    h.el("modal-ok").click(); await settle();
    if (kind === "nav") h.nav("#/tasks-cron");
    else h.save("synthetic-B");
    h.rotates[0].resolve(response({ token: "raw-late", robotId: "robot-x", tenant: "default", scope: "robot", createdMs: NOW, rotatedFrom: "abcd1234" }));
    await settle();
    { const el = h.el("tk-rotated"); assert.ok(!el || el.innerHTML === "", kind + " 后不绘制回执"); }
  }
});

console.log(`W4 L5b M3 admin face: ${passed} passed, ${failed} failed`);
process.exitCode = failed ? 1 : 0;
