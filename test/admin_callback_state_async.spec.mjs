/* Actual task tracking asynchronous scope admin script, Node VM / synthetic DOM only.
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

function harness({deferCatalog = false} = {}) {
  const { document, ids } = makeDom(html.slice(0, html.indexOf('<script>')));
  const requests = [], timers = new Map(), listeners = new Map(), storage = new Map();
  let timer = 0;
  const sandbox = {
    console, document, location: { hash: '#/int-callbacks', pathname: '/admin/', search: '' },
    history: { replaceState(_s, _t, hash) { sandbox.location.hash = hash; } }, navigator: {},
    localStorage: { getItem: k => storage.get(k) ?? null, setItem: (k,v) => storage.set(k,v), removeItem: k => storage.delete(k) },
    sessionStorage: { getItem: () => null, setItem() {}, removeItem() {} },
    fetch(url, options) {
      if (url === '/api/v1/admin/tokens') return Promise.resolve(response({ tokens: [] }));
      if (url.startsWith('/api/v1/admin/catalog')) { if (!deferCatalog) return Promise.resolve(response({ commands: [] })); const d=deferred();requests.push({...d,url,options});return d.promise; }
      assert.ok(url.startsWith('/api/v1/admin/'), 'synthetic admin only');
      const d = deferred(); requests.push({ ...d, url, options }); return d.promise;
    },
    setTimeout: (fn, ms) => { timers.set(++timer, {fn, ms}); return timer; }, clearTimeout: id => timers.delete(id),
    setInterval: (fn, ms) => { timers.set(++timer, {fn, ms}); return timer; }, clearInterval: id => timers.delete(id),
    addEventListener: (kind, fn) => listeners.set(kind, fn),
    AbortController, URL, URLSearchParams, Date, Math, JSON, Promise, Object, Array, String, Number, Boolean, RegExp, Error, isFinite, parseInt, parseFloat,
  };
  sandbox.window = sandbox; sandbox.globalThis = sandbox;
  vm.createContext(sandbox); vm.runInContext(script, sandbox, { filename: 'actual-admin#task-async' });
  return { sandbox, requests, timers, el: id => ids.get(id),
    nav(hash) { sandbox.location.hash = hash; listeners.get('hashchange')(); },
    save(value) { ids.get('open-session').click(); ids.get('token').value = value; ids.get('save-token').click(); },
    clear() { ids.get('open-session').click(); ids.get('clear-token').click(); },
  };
}


const errors=[];process.on('unhandledRejection', e=>errors.push(String(e)));
const latest=xs=>xs.at(-1);
let passed=0,failed=0;
async function test(name,fn){try{await fn();console.log('PASS',name);passed++;}catch(e){console.log('FAIL',name,e.stack);failed++;}}
const calls=(h,method)=>h.requests.filter(r=>r.url==='/api/v1/admin/callbacks'&&r.options.method===method);
async function start(){const h=harness();await settle();return h;}
async function readback(h,rows=[]){latest(calls(h,'GET')).resolve(response({callbacks:rows}));latest(h.requests.filter(r=>r.url==='/api/v1/admin/devices')).resolve(response({devices:[]}));await settle();}
function save(h){h.el('cb-robot').value='test-robot';h.el('cb-url').value='http://127.0.0.1/cb';h.el('cb-save').click();}
const row={robotId:'test-robot',type:1,callbackUrl:'http://127.0.0.1/cb'};
await test('missing update target never becomes a create request',async()=>{
 const h=await start();await readback(h,[row]);save(h);await settle();assert.equal(calls(h,'PUT').length,1);
 latest(calls(h,'PUT')).resolve(response({},404));await settle();assert.equal(calls(h,'POST').length,0);assert.equal(h.el('cb-save').disabled,false);
 assert.match(h.el('view').textContent,/不自动新建/);
});
await test('explicit replace freezes method and payload and holds lock',async()=>{
 const h=await start();await readback(h);h.el('cb-write-mode').value='replace';save(h);await settle();
 assert.equal(calls(h,'PUT').length,0);assert.equal(calls(h,'POST').length,1);assert.equal(h.el('cb-save').disabled,true);
 h.el('cb-write-mode').value='update';h.el('cb-robot').value='different';h.el('cb-save').click();await settle();
 assert.equal(calls(h,'PUT').length,0);assert.equal(calls(h,'POST').length,1);assert.equal(JSON.parse(latest(calls(h,'POST')).options.body).robotId,'test-robot');
 latest(calls(h,'POST')).resolve(response({}));await settle();assert.equal(h.el('cb-save').disabled,false);
});
for(const transition of ['route','same-route','token'])await test('stale PUT404 cannot issue POST '+transition,async()=>{
 const h=await start();await readback(h);save(h);await settle();const pending=latest(calls(h,'PUT'));
 if(transition==='token')h.save('new-token');else h.nav(transition==='route'?'#/tasks-current?id=B':'#/int-callbacks');
 await settle();const before=h.el('view').innerHTML;pending.resolve(response({},404));await settle();assert.equal(calls(h,'POST').length,0);assert.equal(h.el('view').innerHTML,before);
});
await test('ambiguous POST needs explicit acceptance after readback and never replays',async()=>{
 const h=await start();await readback(h);h.el('cb-write-mode').value='replace';save(h);await settle();latest(calls(h,'POST')).reject(new Error('network'));await settle();
 assert.equal(h.el('cb-save').disabled,true);await readback(h,[]);assert.equal(h.el('cb-save').disabled,true);
 h.el('cb-save').click();assert.equal(calls(h,'POST').length,1);h.el('cb-recheck').click();await settle();await readback(h,[row]);assert.equal(h.el('cb-save').disabled,true);assert.equal(calls(h,'POST').length,1);h.el('cb-accept-current').click();h.el('modal-ok').click();assert.equal(h.el('cb-save').disabled,false);assert.equal(calls(h,'POST').length,1);
});
await test('same URL old readback never proves unknown update succeeded',async()=>{
 const h=await start();await readback(h,[row]);save(h);await settle();latest(calls(h,'PUT')).reject(new Error('network'));await settle();
 assert.equal(h.el('cb-accept-current').disabled,true);await readback(h,[row]);assert.equal(h.el('cb-save').disabled,true);
 h.el('cb-write-mode').value='replace';h.el('cb-save').click();await settle();assert.equal(calls(h,'POST').length,0);assert.equal(calls(h,'PUT').length,1);
 h.el('cb-accept-current').click();const confirmation=h.el('modal-ok');h.nav('#/int-callbacks');await settle();confirmation.onclick();assert.equal(h.el('cb-save').disabled,true);
});
await test('old read cannot replace fresh callback list',async()=>{
 const h=await start();const old=latest(calls(h,'GET')),dev=latest(h.requests.filter(r=>r.url==='/api/v1/admin/devices'));
 h.el('cb-recheck').click();await settle();await readback(h,[row]);const before=h.el('cb-groups').innerHTML;old.resolve(response({callbacks:[]}));dev.resolve(response({devices:[]}));await settle();assert.equal(h.el('cb-groups').innerHTML,before);
});
await test('unknown is not terminal and absent evidence stays absent',async()=>{
 const h=await start();assert.equal(h.sandbox.TERMINAL_STATES.execution_unknown,undefined);
 for(const state of ['created','awaiting_approval','failed','cancelled','execution_unknown','expired','rejected','future','__proto__','']){
  const nodes=h.sandbox.heroStepperNodes({state},[]);assert.notEqual(nodes[1].st,'done');assert.notEqual(nodes[2].st,'done');assert.ok(!nodes[3].d.includes('终态已确认'));
 }
 const nodes=h.sandbox.heroStepperNodes({state:'execution_unknown',dispatchedAtMs:1},[{event:'dispatch'}]);assert.equal(nodes[1].st,'done');assert.notEqual(nodes[2].st,'done');assert.match(nodes[3].d,/未知/);
 const ack=h.sandbox.heroStepperNodes({state:'execution_unknown'},[{event:'transport_ack'}]);assert.equal(ack[2].st,'done');assert.match(ack[2].d,/不等于执行完成/);
});
await test('callback copy does not promise anonymization or recall',async()=>{
 const h=await start();assert.doesNotMatch(h.el('view').textContent,/所有敏感字段已|删除即停用/);assert.match(h.el('view').textContent,/在途请求/);assert.match(h.el('view').textContent,/业务正文/);
});
await settle();await test('no unhandled rejection',async()=>assert.deepEqual(errors,[]));
console.log(JSON.stringify({passed,failed}));if(failed)process.exitCode=1;
