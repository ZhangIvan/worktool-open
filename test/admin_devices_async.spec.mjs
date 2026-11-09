/* Actual device asynchronous scope admin script, Node VM / synthetic DOM only.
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

function harness() {
  const { document, ids } = makeDom(html.slice(0, html.indexOf('<script>')));
  const requests = [], timers = new Map(), listeners = new Map(), storage = new Map();
  let timer = 0;
  const sandbox = {
    console, document, location: { hash: '#/devices', pathname: '/admin/', search: '' },
    history: { replaceState(_s, _t, hash) { sandbox.location.hash = hash; } }, navigator: {},
    localStorage: { getItem: k => storage.get(k) ?? null, setItem: (k,v) => storage.set(k,v), removeItem: k => storage.delete(k) },
    sessionStorage: { getItem: () => null, setItem() {}, removeItem() {} },
    fetch(url, options) {
      assert.equal(options.method, 'GET', 'mock harness forbids mutations');
      if (url === '/api/v1/admin/tokens') return Promise.resolve(response({ tokens: [] }));
      if (url === '/api/v1/admin/catalog') return Promise.resolve(response({ commands: [] }));
      assert.equal(url, '/api/v1/admin/devices', 'mock harness forbids other endpoints');
      const d = deferred(); requests.push({ ...d, url, options }); return d.promise;
    },
    setTimeout: (fn, ms) => { timers.set(++timer, {fn, ms}); return timer; }, clearTimeout: id => timers.delete(id),
    setInterval: (fn, ms) => { timers.set(++timer, {fn, ms}); return timer; }, clearInterval: id => timers.delete(id),
    addEventListener: (kind, fn) => listeners.set(kind, fn),
    AbortController, URL, URLSearchParams, Date, Math, JSON, Promise, Object, Array, String, Number, Boolean, RegExp, Error, isFinite, parseInt, parseFloat,
  };
  sandbox.window = sandbox; sandbox.globalThis = sandbox;
  vm.createContext(sandbox); vm.runInContext(script, sandbox, { filename: 'actual-admin#device-async' });
  return { sandbox, requests, timers, el: id => ids.get(id),
    nav(hash) { sandbox.location.hash = hash; listeners.get('hashchange')(); },
    save(value) { ids.get('open-session').click(); ids.get('token').value = value; ids.get('save-token').click(); },
    clear() { ids.get('open-session').click(); ids.get('clear-token').click(); },
  };
}
const row = name => ({ deviceId: name, deviceName: name, online: false, status: 'active', robotId: '', lastSessionMs: 0, pairedAtMs: 0 });
const finish = async (req, name) => { req.resolve(response({devices: name ? [row(name)] : []})); await settle(); };
let passed = 0, failed = 0;
const rejections = [];
process.on('unhandledRejection', error => { rejections.push(String(error)); console.error('UNHANDLED ' + String(error)); });
async function test(name, fn) {
  const before = rejections.length;
  try { await fn(); await settle(); assert.deepEqual(rejections.slice(before), [], 'no detached callback rejection'); passed++; console.log('ok ' + name); }
  catch (e) { failed++; console.error('FAIL ' + name + '\n' + e.stack); }
}
for (const outcome of ['success', 'failure']) {
  await test('leave devices delayed ' + outcome, async () => {
    const h = harness(), old = h.requests[0]; h.nav('#/int-api');
    await settle(); const snapshot = h.el('view').innerHTML;
    if (outcome === 'success') await finish(old, 'obsolete'); else { old.reject(new Error('mock failure')); await settle(); }
    assert.ok(h.el('view').innerHTML === snapshot, 'view must remain unchanged'); assert.equal(h.sandbox.DEV_SEL, '');
  });
  await test('return to devices delayed ' + outcome, async () => {
    const h = harness(), old = h.requests[0]; h.nav('#/int-api'); h.nav('#/devices');
    await finish(h.requests[1], 'current'); await settle(); const snapshot = h.el('view').innerHTML;
    if (outcome === 'success') await finish(old, 'obsolete'); else { old.reject(new Error('old failure')); await settle(); }
    assert.ok(h.el('view').innerHTML === snapshot, 'view must remain unchanged'); assert.equal(h.sandbox.DEV_SEL, 'current');
  });
  await test('overlapping refresh delayed ' + outcome, async () => {
    const h = harness(), old = h.requests[0]; h.el('dv-refresh').click();
    await finish(h.requests[1], 'newest'); await settle(); const snapshot = h.el('view').innerHTML;
    if (outcome === 'success') await finish(old, 'obsolete'); else { old.reject(new Error('old failure')); await settle(); }
    assert.ok(h.el('view').innerHTML === snapshot, 'view must remain unchanged'); assert.equal(h.el('dv-refresh').disabled, false);
  });
}
await test('old settlement cannot clear newer loading', async () => {
  const h = harness(); h.el('dv-refresh').click(); const pending = h.el('dv-body').innerHTML;
  await finish(h.requests[0], 'obsolete'); assert.ok(h.el('dv-body').innerHTML === pending, 'newer loading must remain');
  await finish(h.requests[1], 'newest'); assert.ok(h.el('dv-body').textContent.includes('newest'));
});
for (const action of ['save', 'clear', 'A-B-A']) {
  await test('real credential buttons fence ' + action, async () => {
    const h = harness(); h.save('A'); const old = h.requests.at(-1);
    if (action === 'clear') h.clear(); else { h.save('B'); if (action === 'A-B-A') h.save('A'); }
    const current = h.requests.at(-1);
    assert.equal(current.options.headers.Authorization, 'Bearer ' + (action === 'clear' ? '' : action === 'save' ? 'B' : 'A'));
    await finish(current, 'authorized'); const snapshot = h.el('view').innerHTML;
    for (const req of h.requests.filter(x => x !== current)) await finish(req, 'obsolete');
    assert.ok(h.el('view').innerHTML === snapshot, 'view must remain unchanged'); assert.equal(h.sandbox.DEV_SEL, 'authorized');
  });
}
await test('credential revision alone fences pending callbacks', async () => {
  const h = harness(); const snapshot = h.el('view').innerHTML; h.sandbox.AUTH_REVISION++;
  await finish(h.requests[0], 'obsolete'); assert.ok(h.el('view').innerHTML === snapshot, 'view must remain unchanged');
});
await test('retained refresh callback cannot start after navigation or reentry', async () => {
  const h = harness(), refresh = h.el('dv-refresh').onclick;
  h.nav('#/int-api'); await settle(); const n = h.requests.length;
  refresh(); assert.equal(h.requests.length, n);
  h.nav('#/devices'); const snapshot = h.el('view').innerHTML;
  refresh(); assert.equal(h.requests.length, n + 1); assert.ok(h.el('view').innerHTML === snapshot);
  await finish(h.requests.at(-1), 'current'); await finish(h.requests[0], 'obsolete');
});
await test('automatic refresh never starves slow requests; manual refresh still supersedes', async () => {
  const h = harness(); const box = h.el('dv-auto'); box.checked = true; box.dispatchEvent({type:'change'});
  const auto = h.timers.get(h.sandbox.autoTimers['dv-auto']);
  assert.ok(auto, 'actual bindAuto schedules the load callback');
  for (let i = 0; i < 5; i++) auto.fn(); assert.equal(h.requests.length, 1);
  h.el('dv-refresh').click(); assert.equal(h.requests.length, 2);
  await finish(h.requests[0], 'obsolete'); auto.fn(); assert.equal(h.requests.length, 2, 'stale completion cannot release newer pending');
  await finish(h.requests[1], 'manual-current'); auto.fn(); assert.equal(h.requests.length, 3);
  h.requests[2].reject(new Error('auto failure')); await settle(); auto.fn(); assert.equal(h.requests.length, 4, 'current failure releases pending');
  await finish(h.requests[3], 'recovered');
  h.nav('#/int-api'); await settle(); const n = h.requests.length; auto.fn(); assert.equal(h.requests.length, n);
});
await test('retained refresh callback cannot start after credential edit', async () => {
  const h = harness(), refresh = h.el('dv-refresh').onclick; h.save('B');
  const n = h.requests.length, snapshot = h.el('view').innerHTML;
  refresh(); assert.equal(h.requests.length, n); assert.ok(h.el('view').innerHTML === snapshot);
  await finish(h.requests.at(-1), 'current'); await finish(h.requests[0], 'obsolete');
});
await test('request success preserves actual offline task gating', async () => {
  const h = harness(); await finish(h.requests[0], 'offline-current');
  const task = h.el('dv-body').querySelector('[data-newtask]');
  assert.ok(task); assert.equal(task.disabled, false);
  h.el('dv-refresh').click(); h.requests[1].reject(new Error('refresh failed')); await settle();
  assert.equal(h.el('dv-body').querySelector('[data-newtask]'), null, 'existing loading/error behavior replaces rows');
  assert.equal(h.el('dv-refresh').disabled, false);
});
await test('legal empty list settles loading and leaves refresh enabled', async () => {
  const h = harness(); await finish(h.requests[0], null);
  assert.equal(h.el('dv-total').textContent, '0'); assert.equal(h.el('dv-body').querySelector('.slowhint'), null);
  assert.equal(h.el('dv-refresh').disabled, false); assert.equal(h.el('dv-body').querySelector('[data-newtask]'), null);
});
for (const status of [401,403,500]) await test('active HTTP ' + status + ' settles error and can retry', async () => {
  const h = harness(); h.requests[0].resolve(response({}, status)); await settle();
  assert.ok(h.el('dv-body').textContent.includes(String(status))); assert.equal(h.el('dv-body').querySelector('.slowhint'), null);
  assert.equal(h.el('dv-refresh').disabled, false); h.el('dv-refresh').click(); await finish(h.requests[1], 'retry');
  assert.ok(h.el('dv-body').textContent.includes('retry'));
});
await test('network rejection settles error', async () => {
  const h = harness(); h.requests[0].reject(new Error('mock network')); await settle();
  assert.ok(h.el('dv-body').textContent.includes('mock network')); assert.equal(h.el('dv-refresh').disabled, false);
});
await test('JSON rejection becomes local error without changing shared api', async () => {
  const h = harness(); h.requests[0].resolve({status:200,ok:true,json:async()=>{throw new Error('invalid JSON');}}); await settle();
  assert.ok(h.el('dv-body').textContent.includes('Invalid devices response')); assert.equal(h.el('dv-body').querySelector('.slowhint'), null);
});
for (const body of [{}, null, {devices:null}, {devices:{}}, {devices:[null]}, {devices:[{}]}, {devices:[{...row('bad'), deviceName:123}]}]) await test('reject malformed device response ' + JSON.stringify(body), async () => {
  const h = harness(); await finish(h.requests[0], 'previous'); h.el('dv-refresh').click();
  h.requests[1].resolve(response(body)); await settle();
  assert.ok(h.el('dv-body').textContent.includes('Invalid devices response')); assert.equal(h.sandbox.DEV_SEL, 'previous');
  assert.equal(h.el('dv-total').textContent, '1'); assert.equal(h.el('dv-refresh').disabled, false);
  h.el('dv-search').value = 'previous'; h.el('dv-search').dispatchEvent({type:'input'});
  assert.ok(h.el('dv-body').textContent.includes('Invalid devices response'), 'filter must preserve invalid-response error');
  h.el('dv-search').value = ''; h.el('dv-conn').dispatchEvent({type:'change'});
  h.el('dv-refresh').click(); await finish(h.requests[2], 'recovered'); assert.equal(h.sandbox.DEV_SEL, 'recovered');
});
for (const outcome of ['success', 'failure']) await test('direct same-token same-page render fences old ' + outcome, async () => {
  const h = harness(), old = h.requests[0], oldBody = h.el('dv-body'); h.sandbox.renderDevices();
  assert.notEqual(h.el('dv-body'), oldBody); await finish(h.requests[1], 'current');
  const snapshot = h.el('view').innerHTML;
  if (outcome === 'success') await finish(old, 'obsolete'); else { old.reject(new Error('old failure')); await settle(); }
  assert.ok(h.el('view').innerHTML === snapshot); assert.equal(h.sandbox.DEV_SEL, 'current');
});
await test('filters preserve pending and error; successful retry applies current filter', async () => {
  const h = harness(); await finish(h.requests[0], 'previous'); h.el('dv-refresh').click();
  const loading = h.el('dv-body').innerHTML;
  h.el('dv-search').value = 'current'; h.el('dv-search').dispatchEvent({type:'input'});
  h.el('dv-conn').value = 'off'; h.el('dv-conn').dispatchEvent({type:'change'});
  assert.equal(h.el('dv-body').innerHTML, loading);
  h.requests[1].reject(new Error('current failure')); await settle(); const error = h.el('dv-body').innerHTML;
  h.el('dv-search').dispatchEvent({type:'input'}); h.el('dv-conn').dispatchEvent({type:'change'});
  assert.equal(h.el('dv-body').innerHTML, error); assert.ok(h.el('dv-body').textContent.includes('current failure'));
  h.el('dv-refresh').click(); await finish(h.requests[2], 'current');
  assert.ok(h.el('dv-body').textContent.includes('current'));
  h.el('dv-search').value = 'no-match'; h.el('dv-search').dispatchEvent({type:'input'});
  assert.equal(h.el('dv-body').querySelector('[data-newtask]'), null);
  h.el('dv-search').value = ''; h.el('dv-conn').dispatchEvent({type:'change'});
  assert.ok(h.el('dv-body').textContent.includes('current'));
});
await test('empty success remains filterable', async () => {
  const h = harness(); await finish(h.requests[0], null);
  h.el('dv-search').value = 'none'; h.el('dv-search').dispatchEvent({type:'input'});
  h.el('dv-conn').value = 'off'; h.el('dv-conn').dispatchEvent({type:'change'});
  assert.equal(h.el('dv-total').textContent, '0'); assert.equal(h.el('dv-body').querySelector('[data-newtask]'), null);
  assert.equal(h.el('dv-body').querySelector('.slowhint'), null);
});
await test('synthetic AbortError is rendered as timeout and remains retryable', async () => {
  const h = harness(); const abort = new Error('simulated abort'); abort.name = 'AbortError';
  h.requests[0].reject(abort); await settle();
  assert.ok(h.el('dv-body').querySelector('.errline')); assert.ok(h.el('dv-body').textContent.includes('20s')); assert.equal(h.el('dv-refresh').disabled, false);
  const error = h.el('dv-body').innerHTML; h.el('dv-search').dispatchEvent({type:'input'});
  assert.equal(h.el('dv-body').innerHTML, error);
  h.el('dv-refresh').click(); await finish(h.requests[1], 'recovered'); assert.ok(h.el('dv-body').textContent.includes('recovered'));
});
await test('obsolete simulated abort cannot clear current loading', async () => {
  const h = harness(); h.el('dv-refresh').click(); const pending = h.el('dv-body').innerHTML;
  const abort = new Error('old simulated abort'); abort.name = 'AbortError'; h.requests[0].reject(abort); await settle();
  assert.equal(h.el('dv-body').innerHTML, pending); await finish(h.requests[1], 'current');
});
await test('device list distinguishes explicit unbind from same-identity pairing', async () => {
  const h = harness(); await finish(h.requests[0], 'synthetic-device');
  const text = h.el('view').querySelector('.infoband').textContent;
  assert.ok(text.includes('解绑') && text.includes('清空') && text.includes('v1'));
  assert.ok(text.includes('同身份重配对') && text.includes('保留') && text.includes('不会新增绑定'));
  assert.ok(!text.includes('重配对同语义'));
  assert.ok(h.el('dv-body').textContent.includes('未绑定'), 'fresh device remains unbound, not inferred from pairing');
});
await test('unbind confirmation explains consequences and preserves unknown binding state', async () => {
  const h = harness(); await finish(h.requests[0], 'synthetic-device');
  const before = h.requests.length;
  for (let attempt = 0; attempt < 2; attempt++) {
    h.sandbox.deviceActionConfirm('synthetic-device', 'unbind', '解绑');
    const text = h.el('modal-box').textContent;
    for (const fact of ['清空', 'v1', '历史指令/回调配置保留', '回调寻址', '同身份重配对', '保留', '不会新增绑定']) assert.ok(text.includes(fact), fact);
    assert.ok(!text.includes('重配对同语义'));
    assert.equal(h.el('modal-ok').textContent, '确认解绑');
    h.sandbox.closeModal();
    assert.equal(h.el('modal-box').textContent, '');
  }
  assert.equal(h.requests.length, before, 'opening and dismissing confirmation sends no mutation');
  assert.ok(h.el('dv-body').textContent.includes('未绑定'));
});
for (const clientVersion of ['', '<img src=x onerror=alert(1)>']) await test('reported client version rendered safely: '+clientVersion, async () => {
  const h = harness();
  h.requests[0].resolve(response({devices:[{...row('A'), clientVersion, clientVersionReportedAtMs:1762650123000}]})); await settle();
  const html=h.el('view').innerHTML;
  assert.ok(html.includes(clientVersion ? '&lt;img src=x onerror=alert(1)&gt;' : '未上报'));
  assert.ok(!html.includes('<img src=x'));
  assert.ok(h.el('view').textContent.includes('版本上报时间'));
});
console.log(`RESULT ${passed} passed, ${failed} failed; unhandled=${rejections.length}`);
process.exitCode = failed ? 1 : 0;
