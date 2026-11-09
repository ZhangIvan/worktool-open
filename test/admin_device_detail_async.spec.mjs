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

function harness({deferCatalog = false} = {}) {
  const { document, ids } = makeDom(html.slice(0, html.indexOf('<script>')));
  const requests = [], timers = new Map(), listeners = new Map(), storage = new Map();
  let timer = 0;
  const sandbox = {
    console, document, location: { hash: '#/devices-detail?id=A', pathname: '/admin/', search: '' },
    history: { replaceState(_s, _t, hash) { sandbox.location.hash = hash; } }, navigator: {},
    localStorage: { getItem: k => storage.get(k) ?? null, setItem: (k,v) => storage.set(k,v), removeItem: k => storage.delete(k) },
    sessionStorage: { getItem: () => null, setItem() {}, removeItem() {} },
    fetch(url, options) {
      if (url === '/api/v1/admin/tokens') return Promise.resolve(response({ tokens: [] }));
      if (url.startsWith('/api/v1/admin/catalog')) { if (!deferCatalog) return Promise.resolve(response({ commands: [] })); const d=deferred();requests.push({...d,url,options});return d.promise; }
      assert.ok(options.method === 'GET' || (options.method === 'POST' && /^\/api\/v1\/admin\/devices\/[AB]\/(pause|resume|unbind|delete)$/.test(url)), 'only synthetic device operations');
      assert.ok(url === '/api/v1/admin/devices' || url.startsWith('/api/v1/admin/commands?target=') || url === '/api/v1/admin/logs/audit?limit=200' || options.method === 'POST', 'unexpected endpoint');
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

const commands = id => ({commands:[{commandId:id,createdAtMs:1,type:101,state:'queued',riskClass:'L0'}]});
const events = id => ({entries:[{id:1,kind:'device.pause',subject:id,detail:id,atMs:1}]});
const complete = async (req, body, outcome='success') => {
  if(outcome==='network') req.reject(new Error('synthetic network'));
  else if(outcome==='timeout') { const e = new Error('synthetic abort');e.name='AbortError';req.reject(e); }
  else req.resolve(response(body, outcome==='failure' ? 403 : outcome==='unauthorized' ? 401 : 200));
  await settle();
};
const tab = (h,n) => h.sandbox.document.querySelector('[data-dt="'+n+'"]').click();
const snapshot = h => [h.el('view').innerHTML,h.el('banner').textContent,h.el('okmsg').textContent,h.sandbox.location.hash];
const changes = {
  other: h => h.nav('#/devices-detail?id=B'),
  leave: h => h.nav('#/int-api'),
  return: h => {h.nav('#/int-api');h.nav('#/devices-detail?id=A');},
  rerender: h => h.sandbox.renderDeviceDetail(),
  save: h => h.save('synthetic-new-token'),
  clear: h => h.clear(),
  aba: h => {h.save('synthetic-new-token');h.clear();},
};
for(const outcome of ['success','failure','network','timeout']) {
  for(const [name,change] of Object.entries(changes)) {
    await test('detail stale '+name+' '+outcome,async()=>{
      const h=harness(),old=h.requests[0];change(h);await settle();
      const before=snapshot(h);await complete(old,{devices:[row('A')]},outcome);
      assert.deepEqual(snapshot(h),before);assert.equal(h.requests.filter(r=>r.options.method==='POST').length,0);
    });
    for(const [n,key,body] of [[2,'dd-cmds',commands('old-command')],[3,'dd-events',events('A-old-event')]]) {
      await test(key+' stale '+name+' '+outcome,async()=>{
        const h=harness();await finish(h.requests[0],'A');tab(h,n);const old=h.requests.at(-1);
        change(h);await settle();const req=h.requests.at(-1);
        if(req!==old && req.url==='/api/v1/admin/devices') {await finish(req,name==='other'?'B':'A');tab(h,n);}
        const before=snapshot(h);await complete(old,body,outcome);assert.deepEqual(snapshot(h),before);
      });
    }
  }
}
for(const n of [2,3]) {
 await test('tab '+n+' dedupe failure retry success',async()=>{
  const h=harness();await finish(h.requests[0],'A');tab(h,n);const req=h.requests.at(-1),count=h.requests.length;tab(h,n);assert.equal(h.requests.length,count);
  await complete(req,{},'failure');assert.match(h.el(n===2?'dd-cmds':'dd-events').textContent,/403/);
  tab(h,n);assert.equal(h.requests.length,count+1);await complete(h.requests.at(-1),n===2?commands('fresh-command'):events('A-fresh-event'));
  assert.match(h.el(n===2?'dd-cmds':'dd-events').innerHTML,n===2?/fresh-command/:/A-fresh-event/);
 });
 await test('tab '+n+' empty collection',async()=>{const h=harness();await finish(h.requests[0],'A');tab(h,n);await complete(h.requests.at(-1),n===2?{commands:[]}:{entries:[]});assert.doesNotMatch(h.el(n===2?'dd-cmds':'dd-events').textContent,/加载中/);});
}
await test('detail current failure retry',async()=>{const h=harness();await complete(h.requests[0],{},'failure');assert.ok(h.el('dd-retry'));h.el('dd-retry').click();await finish(h.requests.at(-1),'A');assert.ok(h.el('dd-toggle'));});
await test('detail actual empty list',async()=>{const h=harness();await finish(h.requests[0],'');assert.match(h.el('dd-body').textContent,/不存在/);});
for(const button of ['dd-toggle','dd-unbind','dd-delete']) {
 for(const [name,change] of Object.entries(changes)) for(const outcome of ['success','failure','network']) {
  await test(button+' stale '+name+' '+outcome,async()=>{
   const h=harness();await finish(h.requests[0],'A');h.el(button).click();assert.equal(h.requests.length,1);h.el('modal-ok').click();const old=h.requests.at(-1);
   assert.equal(old.options.method,'POST');assert.equal(old.options.body,'{}');assert.equal(old.options.headers.Authorization,'Bearer ');
   change(h);await settle();const before=snapshot(h),count=h.requests.length;
   await complete(old,{changed:true,deleted:true},outcome);assert.deepEqual(snapshot(h),before);assert.equal(h.requests.length,count,'no stale after refresh');
  });
 }
 await test(button+' current success',async()=>{const h=harness();await finish(h.requests[0],'A');h.el(button).click();h.el('modal-ok').click();const op=h.requests.at(-1);await complete(op,{changed:true,deleted:true});assert.match(h.el('okmsg').textContent,/A/);if(button==='dd-delete')assert.equal(h.sandbox.location.hash,'#/devices');else {assert.equal(h.requests.at(-1).url,'/api/v1/admin/devices');await finish(h.requests.at(-1),'A');assert.ok(h.el('dd-toggle'));}});
 await test(button+' current failure',async()=>{const h=harness();await finish(h.requests[0],'A');h.el(button).click();h.el('modal-ok').click();await complete(h.requests.at(-1),{},'failure');assert.match(h.el('banner').textContent,/403/);assert.equal(h.el('okmsg').textContent,'');assert.equal(h.requests.length,2);});
}
await test('concurrent list operations each refresh current owner',async()=>{const h=harness();h.nav('#/devices');await complete(h.requests.at(-1),{devices:[row('A'),row('B')]});h.sandbox.deviceActionConfirm('A','pause','pause',()=>h.el('dv-refresh').click());h.el('modal-ok').click();const a=h.requests.at(-1);h.sandbox.deviceActionConfirm('B','pause','pause',()=>h.el('dv-refresh').click());h.el('modal-ok').click();const b=h.requests.at(-1);await complete(b,{changed:true});assert.equal(h.requests.at(-1).url,'/api/v1/admin/devices');await complete(h.requests.at(-1),{devices:[row('A'),row('B')]});const count=h.requests.length;await complete(a,{changed:true});assert.equal(h.requests.length,count+1);assert.equal(h.requests.at(-1).url,'/api/v1/admin/devices');});
for(const outcome of ['success','failure']) await test('api guarded promise keeps '+outcome,async()=>{const h=harness();const promise=h.sandbox.api('GET','/api/v1/admin/devices',undefined,'explicit-synthetic',()=>false);const req=h.requests.at(-1);assert.equal(req.options.headers.Authorization,'Bearer explicit-synthetic');const result=promise.then(v=>({ok:true,v}),e=>({ok:false,status:e.status}));await complete(req,{devices:[]},outcome);const r=await result;assert.equal(r.ok,outcome==='success');if(r.ok)assert.deepEqual(JSON.parse(JSON.stringify(r.v)),{devices:[]});else assert.equal(r.status,403);assert.equal(h.el('banner').textContent,'');});

for(const outcome of ['success','failure']) {
 for(const state of ['empty','error','loading']) {
  await test('old detail '+outcome+' preserves new '+state,async()=>{const h=harness(),old=h.requests[0];h.sandbox.renderDeviceDetail();if(state!=='loading')await complete(h.requests.at(-1),{devices:[]},state==='error'?'failure':'success');const before=snapshot(h);await complete(old,{devices:[row('A')]},outcome);assert.deepEqual(snapshot(h),before);});
  for(const n of [2,3]) await test('old tab '+n+' '+outcome+' preserves new '+state,async()=>{const h=harness();await finish(h.requests[0],'A');tab(h,n);const old=h.requests.at(-1);h.sandbox.renderDeviceDetail();await finish(h.requests.at(-1),'A');tab(h,n);if(state!=='loading')await complete(h.requests.at(-1),n===2?{commands:[]}:{entries:[]},state==='error'?'failure':'success');const before=snapshot(h);await complete(old,n===2?commands('obsolete'):events('A-obsolete'),outcome);assert.deepEqual(snapshot(h),before);});
 }
 await test('catalog originating detail stale '+outcome,async()=>{const h=harness({deferCatalog:true}),cat=h.requests.find(r=>r.url.startsWith('/api/v1/admin/catalog'));assert.ok(cat);h.nav('#/int-api');await settle();const before=snapshot(h);await complete(cat,{commands:[]},outcome);assert.deepEqual(snapshot(h),before);});
 await test('default api semantics '+outcome,async()=>{const h=harness();const p=h.sandbox.api('POST','/api/v1/admin/devices/A/pause',{synthetic:1},'explicit-synthetic');const req=h.requests.at(-1),result=p.then(v=>({ok:true,v}),e=>({ok:false,status:e.status}));assert.equal(req.options.method,'POST');assert.equal(req.options.body,'{"synthetic":1}');assert.equal(req.options.headers.Authorization,'Bearer explicit-synthetic');await complete(req,{changed:true},outcome);const r=await result;assert.equal(r.ok,outcome==='success');if(r.ok)assert.equal(r.v.changed,true);else {assert.equal(r.status,403);assert.match(h.el('banner').textContent,/403/);}});
}
await test('catalog shared cache and promise remain shared',async()=>{const h=harness({deferCatalog:true}),cat=h.requests.find(r=>r.url.startsWith('/api/v1/admin/catalog'));const a=h.sandbox.loadCatalog(),b=h.sandbox.loadCatalog();assert.equal(a,b);h.nav('#/int-api');await complete(cat,{commands:[]});await a;assert.equal(h.sandbox.CAT.ok,true);assert.equal(h.sandbox.loadCatalog(),a);assert.equal(h.requests.filter(r=>r.url.startsWith('/api/v1/admin/catalog')).length,1);});
await test('default catalog failure keeps feedback and permits retry',async()=>{const h=harness({deferCatalog:true});await complete(h.requests.find(r=>r.url.startsWith('/api/v1/admin/catalog')),{},'failure');h.nav('#/int-api');h.sandbox.loadCatalog();await complete(h.requests.at(-1),{},'failure');assert.match(h.el('banner').textContent,/403/);assert.equal(h.sandbox.CAT_PROMISE,null);});

for(const body of [{},{devices:null},{devices:[null]},{devices:[{deviceId:'A'}]}]) await test('malformed detail '+JSON.stringify(body),async()=>{const h=harness();await complete(h.requests[0],body);assert.ok(h.el('dd-retry'));assert.equal(h.el('dd-toggle'),undefined);});
for(const n of [2,3]) for(const bad of [undefined,null,{},[null],[{}]]) await test('malformed tab '+n+' '+JSON.stringify(bad),async()=>{const h=harness();await finish(h.requests[0],'A');tab(h,n);await complete(h.requests.at(-1),n===2?{commands:bad}:{entries:bad});const el=h.el(n===2?'dd-cmds':'dd-events');assert.match(el.textContent,/Invalid device detail response/);const count=h.requests.length;tab(h,n);assert.equal(h.requests.length,count+1);});

for(const painted of [false,true]) await test('concurrent detail internal refresh '+(painted?'painted':'pending'),async()=>{
 const h=harness();await finish(h.requests[0],'A');h.el('dd-toggle').click();h.el('modal-ok').click();const pause=h.requests.at(-1);h.el('dd-unbind').click();h.el('modal-ok').click();const unbind=h.requests.at(-1);
 await complete(unbind,{changed:true});const earlierGet=h.requests.at(-1);assert.equal(earlierGet.url,'/api/v1/admin/devices');if(painted)await finish(earlierGet,'A');const count=h.requests.length;
 await complete(pause,{changed:true});assert.equal(h.requests.length,count+1,'late pause must refresh same device after internal refresh');await complete(h.requests.at(-1),{devices:[{...row('A'),status:'paused'}]});assert.match(h.el('dd-toggle').textContent,/恢复/);
 if(!painted){const before=snapshot(h);await finish(earlierGet,'A');assert.deepEqual(snapshot(h),before,'older internal GET cannot overwrite newer state');}
});
for(const [name,change] of Object.entries(changes)) await test('internal refresh continuation still invalidated by user '+name,async()=>{
 const h=harness();await finish(h.requests[0],'A');h.el('dd-toggle').click();h.el('modal-ok').click();const pause=h.requests.at(-1);h.el('dd-unbind').click();h.el('modal-ok').click();await complete(h.requests.at(-1),{changed:true});await finish(h.requests.at(-1),'A');change(h);await settle();const before=snapshot(h),count=h.requests.length;await complete(pause,{changed:true});assert.deepEqual(snapshot(h),before);assert.equal(h.requests.length,count);
});
await test('delete navigation never continues pending detail operation',async()=>{const h=harness();await finish(h.requests[0],'A');h.el('dd-toggle').click();h.el('modal-ok').click();const pause=h.requests.at(-1);h.el('dd-delete').click();h.el('modal-ok').click();await complete(h.requests.at(-1),{deleted:true});assert.equal(h.sandbox.location.hash,'#/devices');const before=snapshot(h),count=h.requests.length;await complete(pause,{changed:true});assert.deepEqual(snapshot(h),before);assert.equal(h.requests.length,count);});
await test('resume real paused button sends exact action',async()=>{const h=harness();h.save('synthetic-resume-token');await complete(h.requests.at(-1),{devices:[{...row('A'),status:'paused'}]});h.el('dd-toggle').click();h.el('modal-ok').click();const op=h.requests.at(-1);assert.equal(op.url,'/api/v1/admin/devices/A/resume');assert.equal(op.options.headers.Authorization,'Bearer synthetic-resume-token');assert.equal(op.options.method,'POST');assert.equal(op.options.body,'{}');await complete(op,{changed:true});await finish(h.requests.at(-1),'A');assert.match(h.el('dd-toggle').textContent,/暂停/);});
for(const outcome of ['unauthorized','network','timeout']) for(const stale of [false,true]) await test('operation '+outcome+' '+(stale?'stale':'current'),async()=>{const h=harness();await finish(h.requests[0],'A');h.el('dd-unbind').click();h.el('modal-ok').click();const op=h.requests.at(-1);if(stale){h.nav('#/int-api');await settle();}const before=snapshot(h),count=h.requests.length;h.sandbox.__lastSync=123;await complete(op,{},outcome);assert.equal(h.requests.length,count);assert.equal(h.el('okmsg').textContent,'');if(stale){assert.deepEqual(snapshot(h),before);assert.equal(h.sandbox.__lastSync,123);}else if(outcome==='unauthorized')assert.match(h.el('banner').textContent,/401/);else assert.deepEqual(snapshot(h),before);});
for(const kind of ['detail','commands','events','operation','catalog']) await test(kind+' stale success cannot advance lastSync',async()=>{const h=harness({deferCatalog:kind==='catalog'});let old;if(kind==='catalog')old=h.requests.find(r=>r.url.startsWith('/api/v1/admin/catalog'));else if(kind==='detail')old=h.requests[0];else{await finish(h.requests[0],'A');if(kind==='operation'){h.el('dd-unbind').click();h.el('modal-ok').click();}else tab(h,kind==='commands'?2:3);old=h.requests.at(-1);}h.nav('#/int-api');await settle();h.sandbox.__lastSync=123;await complete(old,kind==='detail'?{devices:[row('A')]}:kind==='commands'?commands('old'):kind==='events'?events('A-old'):kind==='catalog'?{commands:[]}:{changed:true});assert.equal(h.sandbox.__lastSync,123);});

for(const outcome of ['success','failure','unauthorized','network','timeout']) await test('throwing presentation guard preserves api '+outcome,async()=>{const h=harness();await settle();const result=h.sandbox.api('GET','/api/v1/admin/devices',undefined,'synthetic-explicit',()=>{throw new Error('synthetic guard failure');}).then(v=>({ok:true,v}),error=>({ok:false,status:error.status,message:error.message,timeout:error.timeout}));const request=h.requests.at(-1);assert.equal(request.options.headers.Authorization,'Bearer synthetic-explicit');h.sandbox.__lastSync=123;await complete(request,{devices:[]},outcome);const actual=await result;assert.equal(actual.ok,outcome==='success');if(actual.ok)assert.deepEqual(JSON.parse(JSON.stringify(actual.v)),{devices:[]});else if(outcome==='failure')assert.equal(actual.status,403);else if(outcome==='unauthorized')assert.equal(actual.status,401);else if(outcome==='timeout')assert.equal(actual.timeout,true);else assert.equal(actual.message,'synthetic network');assert.equal(h.el('banner').textContent,'');assert.equal(h.sandbox.__lastSync,123);});
// Defensive entry probes, not claims that normal UI can manufacture these handoffs.
for(const invalid of ['null','id','hash','auth','stale','throws','missing']) await test('defensive handoff '+invalid+' cannot render or request',async()=>{const h=harness();await finish(h.requests[0],'A');let owner={deviceId:'A',hash:h.sandbox.location.hash,authRevision:h.sandbox.AUTH_REVISION,current:()=>true};if(invalid==='null')owner=null;else if(invalid==='id')owner.deviceId='B';else if(invalid==='hash')owner.hash='#/devices-detail?id=B';else if(invalid==='auth')owner.authRevision--;else if(invalid==='stale')owner.current=()=>false;else if(invalid==='throws')owner.current=()=>{throw new Error('synthetic owner error');};else delete owner.current;const before=snapshot(h),count=h.requests.length;h.sandbox.renderDeviceDetail(owner);assert.deepEqual(snapshot(h),before);assert.equal(h.requests.length,count);});
await test('captured actual internal handoff cannot revive page after navigation',async()=>{const h=harness();await finish(h.requests[0],'A');const original=h.sandbox.renderDeviceDetail;let owner;h.sandbox.renderDeviceDetail=function(continuation){owner=continuation;return original(continuation);};h.el('dd-unbind').click();h.el('modal-ok').click();await complete(h.requests.at(-1),{changed:true});const captured=owner;assert.ok(captured);h.nav('#/int-api');await settle();const before=snapshot(h),count=h.requests.length;original(captured);assert.deepEqual(snapshot(h),before);assert.equal(h.requests.length,count);});
for (const clientVersion of ['', '<img src=x onerror=alert(1)>']) await test('reported client version rendered safely: '+clientVersion, async () => {
  const h = harness();
  h.requests[0].resolve(response({devices:[{...row('A'), clientVersion, clientVersionReportedAtMs:1762650123000}]})); await settle();
  const html=h.el('view').innerHTML;
  assert.ok(html.includes(clientVersion ? '&lt;img src=x onerror=alert(1)&gt;' : '未上报'));
  assert.ok(!html.includes('<img src=x'));
  assert.ok(h.el('view').textContent.includes('版本上报时间'));
});
await test('legacy v1 registration timestamp does not claim secure pairing', async () => {
  const h = harness();
  h.requests[0].resolve(response({devices:[{...row('A'), deviceName:'v1:legacy-robot', robotId:'legacy-robot', pairedAtMs:1762650123000}]})); await settle();
  const text=h.el('view').textContent;
  assert.ok(text.includes('设备登记'));
  assert.ok(text.includes('已有登记记录'));
  assert.ok(!text.includes('安全配对'));
  assert.ok(!text.includes('已配对'));
});
console.log(`RESULT ${passed} passed; ${failed} failed; ${rejections.length} unhandled rejections`);
process.exitCode = failed || rejections.length ? 1 : 0;
