/* Actual device WeCom version aggregation admin script, Node VM / synthetic DOM only.
 * W2C (CAP-VERSION): the device detail surfaces wecomVersion aggregated server-side
 * from the 301 environment snapshot workVersion key (hello has no carrier field).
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

function harness(initialHash = '#/devices') {
  const { document, ids } = makeDom(html.slice(0, html.indexOf('<script>')));
  const requests = [], timers = new Map(), listeners = new Map(), storage = new Map();
  let timer = 0;
  const sandbox = {
    console, document, location: { hash: initialHash, pathname: '/admin/', search: '' },
    history: { replaceState(_s, _t, hash) { sandbox.location.hash = hash; } }, navigator: {},
    localStorage: { getItem: k => storage.get(k) ?? null, setItem: (k,v) => storage.set(k,v), removeItem: k => storage.delete(k) },
    sessionStorage: { getItem: () => null, setItem() {}, removeItem() {} },
    fetch(url, options) {
      assert.equal(options.method, 'GET', 'wecom version aggregation is read-only');
      if (url === '/api/v1/admin/tokens') return Promise.resolve(response({ tokens: [] }));
      if (url.startsWith('/api/v1/admin/catalog')) return Promise.resolve(response({ commands: [] }));
      assert.ok(url === '/api/v1/admin/devices' || url.startsWith('/api/v1/admin/commands?target=') || url === '/api/v1/admin/logs/audit?limit=200', 'unexpected endpoint ' + url);
      const d = deferred(); requests.push({ ...d, url, options }); return d.promise;
    },
    setTimeout: (fn, ms) => { timers.set(++timer, {fn, ms}); return timer; }, clearTimeout: id => timers.delete(id),
    setInterval: (fn, ms) => { timers.set(++timer, {fn, ms}); return timer; }, clearInterval: id => timers.delete(id),
    addEventListener: (kind, fn) => listeners.set(kind, fn),
    AbortController, URL, URLSearchParams, Date, Math, JSON, Promise, Object, Array, String, Number, Boolean, RegExp, Error, isFinite, parseInt, parseFloat,
  };
  sandbox.window = sandbox; sandbox.globalThis = sandbox;
  vm.createContext(sandbox); vm.runInContext(script, sandbox, { filename: 'actual-admin#device-wecom' });
  return { sandbox, requests, timers, el: id => ids.get(id),
    nav(hash) { sandbox.location.hash = hash; listeners.get('hashchange')(); },
  };
}
const row = (name, more = {}) => ({ deviceId: name, deviceName: name, online: false, status: 'active', robotId: '', lastSessionMs: 0, pairedAtMs: 0, ...more });
const finish = async (req, devices) => { req.resolve(response({ devices })); await settle(); };
let passed = 0, failed = 0;
const rejections = [];
process.on('unhandledRejection', error => { rejections.push(String(error)); console.error('UNHANDLED ' + String(error)); });
async function test(name, fn) {
  const before = rejections.length;
  try { await fn(); await settle(); assert.deepEqual(rejections.slice(before), [], 'no detached callback rejection'); passed++; console.log('ok ' + name); }
  catch (e) { failed++; console.error('FAIL ' + name + '\n' + e.stack); }
}

// The device-center selection card (renderSelCard) is the W2C anchored detail段.
await test('device detail card renders aggregated wecom version and report time', async () => {
  const h = harness();
  await finish(h.requests[0], [row('device-a', { clientVersion: 'test-0.1', clientVersionReportedAtMs: 1762650123000, wecomVersion: '4.1.27', wecomVersionReportedAtMs: 1762650199999 })]);
  const card = h.el('dv-detail').innerHTML;
  assert.ok(card.includes('企微版本'), 'detail card must label the wecom version row');
  assert.ok(card.includes('4.1.27'), 'aggregated wecom version value must render');
  assert.ok(card.includes('企微版本上报时间'), 'detail card must label the wecom version report time');
  assert.ok(card.includes('2025-11-09'), 'report time must render from wecomVersionReportedAtMs');
  assert.ok(card.includes('客户端版本') && card.includes('test-0.1'), 'existing client version row preserved');
});
await test('device detail card shows unreported without a 301 snapshot', async () => {
  const h = harness();
  await finish(h.requests[0], [row('device-a', { clientVersion: 'test-0.1', clientVersionReportedAtMs: 1762650123000 })]);
  const card = h.el('dv-detail').innerHTML;
  const wecomRow = card.split("企微版本</span>")[1]?.split("</div>")[0] || '';
  assert.ok(wecomRow.includes('未上报'), 'absent wecom version must render as unreported, not inferred: ' + wecomRow);
  assert.ok(card.includes('客户端版本') && card.includes('test-0.1'), 'client version still renders');
});
await test('aggregated wecom version is escaped in the detail card', async () => {
  const h = harness();
  await finish(h.requests[0], [row('device-a', { wecomVersion: '<img src=x onerror=alert(1)>' })]);
  const card = h.el('dv-detail').innerHTML;
  assert.ok(card.includes('&lt;img src=x onerror=alert(1)&gt;'), 'wecom version must be escaped');
  assert.ok(!card.includes('<img src=x'), 'raw markup must not enter the card');
});
// The standalone devices-detail view repeats the same aggregation fields.
await test('device detail page renders aggregated wecom version', async () => {
  const h = harness('#/devices-detail?id=device-a');
  await finish(h.requests[0], [row('device-a', { clientVersion: 'test-0.1', wecomVersion: '4.1.27', wecomVersionReportedAtMs: 1762650199999 })]);
  const page = h.el('view').innerHTML;
  assert.ok(page.includes('企微版本'), 'detail page must label the wecom version row');
  assert.ok(page.includes('4.1.27'), 'aggregated wecom version value must render on the detail page');
  assert.ok(page.includes('客户端版本') && page.includes('test-0.1'), 'existing client version row preserved');
});
console.log(`RESULT ${passed} passed, ${failed} failed; unhandled=${rejections.length}`);
process.exitCode = failed ? 1 : 0;
