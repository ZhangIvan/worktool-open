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
  const requests = [], listeners = new Map(), storage = new Map();
  let timer = 0;
  const sandbox = {
    console, document, location: { hash: '#/robots', pathname: '/admin/', search: '' },
    history: { replaceState(_s, _t, hash) { sandbox.location.hash = hash; } }, navigator: {},
    localStorage: { getItem: k => storage.get(k) ?? null, setItem: (k,v) => storage.set(k,v), removeItem: k => storage.delete(k) },
    sessionStorage: { getItem: () => null, setItem() {}, removeItem() {} },
    fetch(url, options) {
      if (url === '/api/v1/admin/tokens') return Promise.resolve(response({ tokens: [] }));
      assert.ok(url === '/api/v1/admin/devices' || /^\/api\/v1\/admin\/robots(?:\/[A-Za-z0-9_-]+\/binding)?$/.test(url), 'only synthetic registry/device requests: ' + url);
      const d = deferred(); requests.push({ ...d, url, options }); return d.promise;
    },
    setTimeout: () => ++timer, clearTimeout() {}, setInterval: () => ++timer, clearInterval() {},
    addEventListener: (kind, fn) => listeners.set(kind, fn),
    AbortController, URL, URLSearchParams, Date, Math, JSON, Promise, Object, Array, Set, String, Number, Boolean, RegExp, Error, isFinite, parseInt, parseFloat,
  };
  sandbox.window = sandbox; sandbox.globalThis = sandbox;
  vm.createContext(sandbox); vm.runInContext(script, sandbox, { filename: 'actual-admin#robot-registry' });
  return { sandbox, requests, el: id => ids.get(id),
    nav(hash) { sandbox.location.hash = hash; listeners.get('hashchange')(); },
    save(value) { ids.get('open-session').click(); ids.get('token').value = value; ids.get('save-token').click(); },
    clear() { ids.get('open-session').click(); ids.get('clear-token').click(); },
  };
}
const robot = (robotId='robot-A',deviceId='') => ({robotId,deviceId,createdMs:1});
const device = (deviceId='device-A',robotId='') => ({deviceId,robotId,deviceName:'Phone <img src=x>',online:false,status:'active',pairedAtMs:1});
const list = robots => ({enabled:true,robots,count:robots.length});
const complete = async (req, body, status=200) => {req.resolve(response(body,status));await settle();};
const load = async (h, robots=[robot()], devices=[device()]) => {
  await complete(h.requests.at(-1),list(robots));
  assert.equal(h.requests.at(-1).url,'/api/v1/admin/devices');
  await complete(h.requests.at(-1),{devices});
};
const mutations = h => h.requests.filter(r=>r.options.method!=='GET');
const snap = h => [h.el('view').innerHTML,h.el('banner').textContent,h.el('okmsg').textContent,h.sandbox.location.hash];
let passed=0,failed=0;const rejections=[];
process.on('unhandledRejection',e=>rejections.push(String(e)));
async function test(name,fn){const n=rejections.length;try{await fn();await settle();assert.deepEqual(rejections.slice(n),[]);passed++;console.log('ok '+name);}catch(e){failed++;console.error('FAIL '+name+'\n'+e.stack);}}
await test('gate off denies every new mutation and does not read devices',async()=>{
 const h=harness();assert.equal(h.el('rr-register').disabled,true);
 await complete(h.requests[0],{error:'ROBOT_REGISTRY_DISABLED'},409);
 assert.match(h.el('rr-status').textContent,/未启用/);
 for(const id of ['rr-register','rr-bind','rr-unbind']){assert.equal(h.el(id).disabled,true);h.el(id).onclick();}
 assert.equal(h.requests.length,1);assert.equal(mutations(h).length,0);
});
for(const status of [401,403,404,405,500,501])await test('unavailable '+status+' fails closed',async()=>{
 const h=harness();await complete(h.requests[0],{},status);
 for(const id of ['rr-register','rr-bind','rr-unbind'])assert.equal(h.el(id).disabled,true);
 assert.equal(mutations(h).length,0);assert.doesNotMatch(h.el('rr-status').textContent,/正在检查/);
});
for(const invalid of [{enabled:false,robots:[],count:0},{enabled:true,robots:[]},{enabled:true,robots:[robot(),robot()],count:2},{enabled:true,robots:[robot('admin')],count:1}, {enabled:true,robots:[robot("<img>")],count:1}])await test('invalid registry response '+JSON.stringify(invalid),async()=>{
 const h=harness();await complete(h.requests[0],invalid);assert.equal(h.el('rr-register').disabled,true);assert.equal(h.requests.length,1);
});
await test('real empty directory supports explicit registration, not invented identity',async()=>{
 const h=harness();await load(h,[],[device()]);assert.equal(h.el('rr-register').disabled,false);assert.equal(h.el('rr-bind').disabled,true);assert.equal(h.el('rr-robot').options.length,0);
 h.el('rr-id').value='robot-new';h.el('rr-register').click();h.el('rr-register').onclick();
 assert.equal(mutations(h).length,1);const req=h.requests.at(-1);assert.equal(req.url,'/api/v1/admin/robots');assert.deepEqual(JSON.parse(req.options.body),{robotId:'robot-new'});
 await complete(req,robot('robot-new'),201);assert.equal(h.el('rr-bind').disabled,true,'must re-read actual state');await load(h,[robot('robot-new')]);
 assert.equal(h.el('rr-bind').disabled,false);assert.match(h.el('rr-status').textContent,/未签发 token/);assert.equal(mutations(h).length,1);
});
for(const id of ['admin','approver',' bad','bad/robot','设备','a'.repeat(129),''])await test('invalid ID rejected '+id,async()=>{
 const h=harness();await load(h);h.el('rr-id').value=id;h.el('rr-register').click();assert.equal(mutations(h).length,0);
});
await test('binding comes only from actual selections, then re-read result',async()=>{
 const h=harness();await load(h);assert.equal(h.el('rr-bind').disabled,false);assert.match(h.el('rr-binding').textContent,/未绑定/);
 assert.equal(h.el('rr-device').querySelectorAll('img').length,0);assert.match(h.el('rr-device').textContent,/<img src=x>/);
 h.el('rr-bind').click();h.el('rr-bind').onclick();assert.equal(mutations(h).length,1);const req=h.requests.at(-1);
 assert.equal(req.url,'/api/v1/admin/robots/robot-A/binding');assert.deepEqual(JSON.parse(req.options.body),{deviceId:'device-A'});
 await complete(req,{robotId:'robot-A',deviceId:'device-A',changed:true});assert.equal(h.el('rr-bind').disabled,true);
 await load(h,[robot('robot-A','device-A')],[device('device-A','robot-A')]);
 assert.match(h.el('rr-binding').textContent,/robot-A → device-A/);assert.equal(h.el('rr-bind').disabled,true);assert.equal(h.el('rr-unbind').disabled,false);
 h.el('rr-unbind').click();h.el('rr-unbind').onclick();assert.equal(mutations(h).length,2);assert.equal(h.requests.at(-1).options.method,'DELETE');
 await complete(h.requests.at(-1),{robotId:'robot-A',deviceId:'',changed:true});await load(h);assert.match(h.el('rr-binding').textContent,/未绑定/);
});
await test('occupied robot or device never implicitly rebinds',async()=>{
 const h=harness();await load(h,[robot('robot-A','device-A'),robot('robot-B','device-B'),robot('robot-C')],[device(),device('device-B','robot-B')]);
 assert.equal(h.el('rr-bind').disabled,true);h.el('rr-bind').onclick();assert.equal(mutations(h).length,0);
 h.el('rr-robot').value='robot-C';h.el('rr-device').value='device-B';h.el('rr-device').onchange();assert.equal(h.el('rr-bind').disabled,true);assert.match(h.el('rr-eligibility').textContent,/占用/);
});
await test('unpaired and inactive rows cannot become binding candidates',async()=>{
 const h=harness();await load(h,[robot()],[{...device(),pairedAtMs:0},{...device('deleted'),status:'deleted'}]);assert.equal(h.el('rr-device').options.length,0);assert.equal(h.el('rr-bind').disabled,true);
});
for(const code of ['ROBOT_BINDING_BLOCKED','ROBOT_BINDING_CONFLICT','ROBOT_NOT_REGISTERED','DEVICE_NOT_FOUND','ROBOT_REGISTRY_DISABLED','ROBOT_REGISTRY_UNAVAILABLE'])await test('mutation blocked '+code+' keeps no optimistic binding and requires refresh',async()=>{
 const h=harness();await load(h);h.el('rr-bind').click();await complete(h.requests.at(-1),{error:code},409);
 assert.equal(h.el('rr-bind').disabled,true);assert.equal(h.el('rr-unbind').disabled,true);assert.equal(h.el('rr-refresh').disabled,false);assert.equal(mutations(h).length,1);
 assert.match(h.el('rr-binding').textContent,/未核实/);assert.doesNotMatch(h.el('rr-status').textContent,/正在提交/);
 h.el('rr-bind').onclick();assert.equal(mutations(h).length,1);h.el('rr-refresh').click();await load(h);assert.equal(h.el('rr-bind').disabled,false);
});
const changes={leave:h=>h.nav('#/int-api'),return:h=>{h.nav('#/int-api');h.nav('#/robots');},rerender:h=>h.sandbox.renderRobotRegistry(),save:h=>h.save('new-synthetic-token'),clear:h=>h.clear(),aba:h=>{h.save('new');h.clear();}};
for(const stage of ['registry','devices','mutation'])for(const [name,change] of Object.entries(changes))for(const outcome of ['success','failure','network'])await test('stale '+stage+' '+name+' '+outcome,async()=>{
 const h=harness();let old=h.requests[0];
 if(stage==='devices'){await complete(old,list([robot()]));old=h.requests.at(-1);}
 if(stage==='mutation'){await load(h);h.el('rr-bind').click();old=h.requests.at(-1);}
 change(h);await settle();const before=snap(h),count=h.requests.length;
 if(outcome==='network'){old.reject(new Error('synthetic network'));await settle();}
 else await complete(old,outcome==='failure'?{error:'ROBOT_BINDING_BLOCKED'}:stage==='registry'?list([robot()]):stage==='devices'?{devices:[device()]}:{robotId:'robot-A',deviceId:'device-A',changed:true},outcome==='failure'?409:200);
 assert.deepEqual(snap(h),before);assert.equal(h.requests.length,count,'no detached follow-up request');
});
await test('navigate back during mutation blocks duplicate then allows deliberate refresh',async()=>{
 const h=harness();await load(h);h.el('rr-bind').click();const op=h.requests.at(-1);h.nav('#/int-api');h.nav('#/robots');assert.equal(h.el('rr-bind').disabled,true);assert.match(h.el('rr-status').textContent,/先前提交/);
 await complete(op,{robotId:'robot-A',deviceId:'device-A',changed:true});assert.equal(h.el('rr-bind').disabled,true);h.el('rr-refresh').click();await load(h,[robot('robot-A','device-A')],[device('device-A','robot-A')]);assert.equal(h.el('rr-unbind').disabled,false);assert.equal(mutations(h).length,1);
});
await test('network failure never auto retries and malformed mutation never displays success',async()=>{
 const h=harness();await load(h);h.el('rr-bind').click();h.requests.at(-1).reject(new Error('offline'));await settle();assert.equal(mutations(h).length,1);assert.equal(h.el('rr-bind').disabled,true);
 h.el('rr-refresh').click();await load(h);h.el('rr-bind').click();await complete(h.requests.at(-1),{robotId:'other',deviceId:'device-A',changed:true});assert.equal(h.el('rr-bind').disabled,true);assert.match(h.el('rr-status').textContent,/可能已提交/);
});

await test('refresh repeated clicks are coalesced and stale prior state locked',async()=>{
 const h=harness();h.el('rr-refresh').onclick();assert.equal(h.requests.length,1);await load(h);h.el('rr-refresh').click();h.el('rr-refresh').onclick();assert.equal(h.requests.length,3);assert.equal(h.el('rr-bind').disabled,true);await load(h);assert.equal(h.el('rr-bind').disabled,false);
});
for(const devices of [null,[device(),device()],[{...device(),pairedAtMs:'1'}],[{...device(),robotId:null}]])await test('malformed device list fails closed '+JSON.stringify(devices),async()=>{
 const h=harness();await complete(h.requests[0],list([robot()]));await complete(h.requests.at(-1),{devices});assert.equal(h.el('rr-register').disabled,true);assert.equal(h.el('rr-bind').disabled,true);assert.equal(mutations(h).length,0);
});
await test('explicit credential survives new operations and is never included in body',async()=>{
 const h=harness();h.save('synthetic-admin');await load(h);h.el('rr-bind').click();const req=h.requests.at(-1);assert.equal(req.options.headers.Authorization,'Bearer synthetic-admin');assert.equal(req.options.body,'{"deviceId":"device-A"}');
});
console.log(`Robot registry actual-script synthetic tests: ${passed} passed, ${failed} failed. No authenticated browser/device business acceptance.`);
process.exitCode=failed?1:0;
