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
    console, document, location: { hash: '#/tasks-current?id=A', pathname: '/admin/', search: '' },
    history: { replaceState(_s, _t, hash) { sandbox.location.hash = hash; } }, navigator: {},
    localStorage: { getItem: k => storage.get(k) ?? null, setItem: (k,v) => storage.set(k,v), removeItem: k => storage.delete(k) },
    sessionStorage: { getItem: () => null, setItem() {}, removeItem() {} },
    fetch(url, options) {
      if (url === '/api/v1/admin/tokens') return Promise.resolve(response({ tokens: [] }));
      if (url.startsWith('/api/v1/admin/catalog')) { if (!deferCatalog) return Promise.resolve(response({ commands: [] })); const d=deferred();requests.push({...d,url,options});return d.promise; }
      assert.ok(options.method === 'GET' || (options.method === 'POST' && /^\/api\/v1\/admin\/devices\/[AB]\/(pause|resume|unbind|delete)$/.test(url)), 'only synthetic device operations');
      assert.ok(url === '/api/v1/admin/devices' || url.startsWith('/api/v1/admin/commands/') || url.startsWith('/api/v1/admin/logs/executions?') || url === '/api/v1/admin/callbacks/logs?limit=200', 'synthetic task endpoint only');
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

// All UI cases invoke actual route, click, token, checkbox or timer handlers.
// VM-only defensive probes are explicitly labelled below. No replacement app functions.
const errors = []; process.on('unhandledRejection', e => errors.push(String(e)));
const body = (id='A', state='running', target='current-device') => ({command:{commandId:id,target,type:101,payload:'{}',state,riskClass:'L0',dryRun:false,createdAtMs:1,dispatchedAtMs:0,ackDeadlineMs:0,terminalAtMs:state==='succeeded'?2:0,terminalState:state==='succeeded'?'succeeded':'',epoch:1,seq:1},events:[],results:[]});
const main = h => h.requests.filter(r=>/\/commands\//.test(r.url));
const callbacks = h => h.requests.filter(r=>r.url.includes('/callbacks/logs'));
const events = h => h.requests.filter(r=>r.url.includes('/logs/executions'));
const latest = list => list.at(-1);
const start = async options => { const h=harness(options); await settle(); return h; };
const good = async (r,id='A',state='running',target='current-device') => { r.resolve(response(body(id,state,target))); await settle(); };
const tick = h => { for (const t of [...h.timers.values()]) if(t.ms===5000) t.fn(); };
const checkCurrent = (h, marker='current-device') => { assert.ok(h.el('tc-body').textContent.includes(marker)); assert.equal(h.el('tc-auto').checked,true); };
const fail = async (r,kind) => { if(kind==='abort') { const e=new Error('synthetic abort');e.name='AbortError';r.reject(e); } else if(kind==='network') r.reject(new Error('synthetic network')); else r.resolve(response({error:'synthetic'},kind)); await settle(); };
let passed=0, failed=0;
async function test(name,fn){try{await fn(); console.log('PASS',name);passed++;}catch(e){console.log('FAIL',name,e.stack);failed++;}}
for(const kind of ['terminal',401,403,500,'abort','network']) await test(`UI A -> B stale ${kind}`,async()=>{
 const h=await start(), old=latest(main(h));h.nav('#/tasks-current?id=B');await settle();await good(latest(main(h)),'B');
 const before=h.el('tc-body').innerHTML, banner=h.el('banner')?.innerHTML, sync=h.sandbox.__lastSync;
 if(kind==='terminal')await good(old,'A','succeeded','old-device');else await fail(old,kind);
 assert.equal(h.el('tc-body').innerHTML,before);assert.equal(h.el('banner')?.innerHTML,banner);assert.equal(h.sandbox.__lastSync,sync);checkCurrent(h);
});
for(const transition of ['ABA','same route','away','save','clear','token ABA'])await test(`UI ownership ${transition}`,async()=>{
 const h=await start(),old=latest(main(h));
 if(transition==='ABA'){h.nav('#/tasks-current?id=B');await settle();h.nav('#/tasks-current?id=A');}
 if(transition==='same route')h.nav('#/tasks-current?id=A');
 if(transition==='away')h.nav('#/devices-detail?id=A');
 if(transition==='save')h.save('synthetic-token');
 if(transition==='clear')h.clear();
 if(transition==='token ABA'){h.save('synthetic-token');await settle();h.clear();}
 await settle();if(transition==='away'){const before=h.el('view').innerHTML;await good(old,'A','succeeded','old-device');assert.equal(h.el('view').innerHTML,before);return;}
 await good(latest(main(h)));const before=h.el('tc-body').innerHTML;await good(old,'A','succeeded','old-device');assert.equal(h.el('tc-body').innerHTML,before);checkCurrent(h);
});
await test('UI manual refresh supersedes same-task old terminal',async()=>{
 const h=await start(),old=latest(main(h));h.el('tc-refresh').click();await settle();assert.equal(main(h).length,2);await good(latest(main(h)));await good(old,'A','succeeded','old-device');checkCurrent(h);
});
await test('UI automatic ticks do not starve slow request and manual wins',async()=>{
 const h=await start(),old=latest(main(h));for(let i=0;i<20;i++)tick(h);await settle();assert.equal(main(h).length,1);
 await good(old);checkCurrent(h);tick(h);await settle();const automatic=latest(main(h));assert.equal(main(h).length,2);
 h.el('tc-refresh').click();await settle();assert.equal(main(h).length,3);for(let i=0;i<20;i++)tick(h);assert.equal(main(h).length,3);
 await good(automatic,'A','succeeded','old-device');await good(latest(main(h)));checkCurrent(h);tick(h);assert.equal(main(h).length,4);
});
await test('UI stale completion does not release newer pending request',async()=>{
 const h=await start(),old=latest(main(h));h.el('tc-refresh').click();await settle();await fail(old,500);tick(h);assert.equal(main(h).length,2);await good(latest(main(h)));checkCurrent(h);
});
for(const kind of [401,403,500,'abort','network'])await test(`UI initial ${kind} retry and last-good retention`,async()=>{
 const h=await start();await fail(latest(main(h)),kind);assert.ok(h.el('tc-retry'));assert.equal(h.el('tc-auto').checked,true);
 h.el('tc-retry').click();await settle();await good(latest(main(h)));const before=h.el('tc-body').innerHTML;
 h.el('tc-refresh').click();await settle();await fail(latest(main(h)),kind);assert.equal(h.el('tc-body').innerHTML,before);assert.ok(h.el('tc-stale').textContent.length);checkCurrent(h);
 h.el('tc-refresh').click();await settle();await good(latest(main(h)),'A','running','recovered-device');assert.equal(h.el('tc-stale').textContent,'');checkCurrent(h,'recovered-device');
});
await test('UI current terminal stops polling and manual remains available',async()=>{
 const h=await start();await good(latest(main(h)),'A','succeeded');assert.equal(h.el('tc-auto').checked,false);tick(h);assert.equal(main(h).length,1);h.el('tc-refresh').click();await settle();assert.equal(main(h).length,2);
});
await test('UI checkbox auto-start coalesces pending request',async()=>{
 const h=await start();h.el('tc-auto').checked=false;h.el('tc-auto').dispatchEvent({type:'change'});h.el('tc-auto').checked=true;h.el('tc-auto').dispatchEvent({type:'change'});assert.equal(main(h).length,1);await good(latest(main(h)));tick(h);assert.equal(main(h).length,2);
});
for(const transition of ['refresh','navigate','save','clear'])for(const kind of ['success',401,'network'])await test(`UI child ${transition} stale ${kind}`,async()=>{
 const h=await start();await good(latest(main(h)));const cb=latest(callbacks(h)),ev=latest(events(h));
 if(transition==='refresh')h.el('tc-refresh').click();if(transition==='navigate')h.nav('#/tasks-current?id=B');if(transition==='save')h.save('synthetic-token');if(transition==='clear')h.clear();await settle();
 await good(latest(main(h)),transition==='navigate'?'B':'A');const cbNode=h.el('tc-cb'),evNode=h.el('tc-ev'),cbBefore=cbNode.innerHTML,evBefore=evNode.innerHTML,sync=h.sandbox.__lastSync;
 if(kind==='success'){cb.resolve(response({logs:[{commandId:'A',kind:'old-kind',status:'delivered',attempts:1}]}));ev.resolve(response({events:[{edge:'E01',fromState:'queued',toState:'running',atMs:1}]}));await settle();}else {await fail(cb,kind);await fail(ev,kind);}
 assert.equal(cbNode.innerHTML,cbBefore);assert.equal(evNode.innerHTML,evBefore);assert.equal(h.sandbox.__lastSync,sync);
 latest(callbacks(h)).resolve(response({logs:[]}));latest(events(h)).resolve(response({events:[]}));await settle();assert.notEqual(cbNode.innerHTML,cbBefore);assert.notEqual(evNode.innerHTML,evBefore);
});
for(const payload of [{},null,{command:{commandId:'A',state:'running'},events:null,results:[]},{...body(),command:{...body().command,commandId:'wrong'}},{...body(),events:[null]}])await test('Defensive malformed main preserves last good',async()=>{
 const h=await start();await good(latest(main(h)));const before=h.el('tc-body').innerHTML;h.el('tc-refresh').click();await settle();latest(main(h)).resolve(response(payload));await settle();assert.equal(h.el('tc-body').innerHTML,before);assert.ok(h.el('tc-stale').textContent.length);
});
for(const payload of [{},null,{logs:null,events:null},{logs:[null],events:[null]}])await test('Defensive malformed children are failures, not empty evidence',async()=>{
 const h=await start();await good(latest(main(h)));latest(callbacks(h)).resolve(response(payload));latest(events(h)).resolve(response(payload));await settle();assert.match(h.el('tc-cb').textContent,/失败/);assert.match(h.el('tc-ev').textContent,/失败/);
});
await test('UI pending catalog cannot load departed page',async()=>{
 const h=await start({deferCatalog:true});assert.equal(main(h).length,0);h.nav('#/devices-detail?id=A');for(const r of h.requests.filter(r=>r.url.includes('/catalog')))r.resolve(response({commands:[]}));await settle();assert.equal(main(h).length,0);
});
await test('UI catalog continuation cannot replace manual request',async()=>{
 const h=await start({deferCatalog:true});h.el('tc-refresh').click();await settle();assert.equal(main(h).length,1);for(const r of h.requests.filter(r=>r.url.includes('/catalog')))r.resolve(response({commands:[]}));await settle();assert.equal(main(h).length,1);await good(latest(main(h)));checkCurrent(h);
});
await test('UI read contract URL, method, auth, body and no cancelled supersession',async()=>{
 const h=await start();h.save('synthetic-token');await settle();const r=latest(main(h));assert.equal(r.url,'/api/v1/admin/commands/A');assert.equal(r.options.method,'GET');assert.equal(r.options.headers.Authorization,'Bearer synthetic-token');assert.equal(r.options.body,undefined);h.el('tc-refresh').click();await settle();assert.equal(r.options.signal.aborted,false);await good(latest(main(h)));assert.equal(latest(callbacks(h)).url,'/api/v1/admin/callbacks/logs?limit=200');assert.equal(latest(events(h)).url,'/api/v1/admin/logs/executions?commandId=A&limit=50');
});
for(const kind of [401,403,500,'abort','network'])await test(`UI same-task old ${kind} cannot alter newer success`,async()=>{
 const h=await start(),old=latest(main(h));h.el('tc-refresh').click();await settle();await good(latest(main(h)));const before=h.el('tc-body').innerHTML,banner=h.el('banner').innerHTML,sync=h.sandbox.__lastSync;await fail(old,kind);assert.equal(h.el('tc-body').innerHTML,before);assert.equal(h.el('tc-stale').textContent,'');assert.equal(h.el('banner').innerHTML,banner);assert.equal(h.sandbox.__lastSync,sync);checkCurrent(h);
});
await test('UI old same-task response arrives before newer pending response',async()=>{
 const h=await start(),old=latest(main(h));h.el('tc-refresh').click();await settle();await good(old,'A','succeeded','old-device');assert.ok(!h.el('tc-body').textContent.includes('old-device'));assert.equal(h.el('tc-auto').checked,true);await good(latest(main(h)));checkCurrent(h);
});
await test('UI latest failed round permits automatic retry',async()=>{
 const h=await start();await fail(latest(main(h)),500);tick(h);assert.equal(main(h).length,2);await good(latest(main(h)));checkCurrent(h);
});
await test('UI last successful children may finish during a failed refresh',async()=>{
 const h=await start();await good(latest(main(h)));const cb=latest(callbacks(h)),ev=latest(events(h));h.el('tc-refresh').click();await settle();await fail(latest(main(h)),500);cb.resolve(response({logs:[]}));ev.resolve(response({events:[]}));await settle();assert.match(h.el('tc-cb').textContent,/暂无/);assert.match(h.el('tc-ev').textContent,/暂无/);assert.ok(h.el('tc-stale').textContent.length);checkCurrent(h);
});
await test('UI catalog A -> B starts only B detail',async()=>{
 const h=await start({deferCatalog:true});h.nav('#/tasks-current?id=B');await settle();for(const r of h.requests.filter(r=>r.url.includes('/catalog')))r.resolve(response({commands:[]}));await settle();assert.equal(main(h).length,1);assert.equal(latest(main(h)).url,'/api/v1/admin/commands/B');
});
await test('Defensive saved detached refresh and retry handlers do not read current page',async()=>{
 const h=await start();await fail(latest(main(h)),500);const refresh=h.el('tc-refresh'),retry=h.el('tc-retry');h.nav('#/tasks-current?id=B');await settle();const n=main(h).length;refresh.click();retry.click();await settle();assert.equal(main(h).length,n);
});

for (const mode of ['qualified','legacy','partial','invalid','wrong-command','failure','unknown','dry-run','wrong-result-command','wrong-result-id','wrong-result-kind','wrong-final','result-dry','failed-targets','malformed-targets','missing-targets','missing-dry']) await test(`UI 203 execution qualification ${mode}`, async()=>{
 const h=await start(), j=body('A','succeeded');j.command.type=203;
 const payload={type:'exec_result',commandId:'A',commandType:203,errorCode:0,failList:[],dryRun:false,finalState:'succeeded',executionEvidence:'LOCAL_SENT',recipientDelivery:'UNKNOWN'};
 if(mode==='legacy'){delete payload.executionEvidence;delete payload.recipientDelivery;}
 if(mode==='partial')delete payload.recipientDelivery;
 if(mode==='invalid')payload.recipientDelivery='<img src=x onerror=synthetic>';
 if(mode==='wrong-command')j.command.type=503;
 if(mode==='failure'){j.command.state='failed';payload.errorCode=201102;}
 if(mode==='unknown')j.command.state='execution_unknown';
 if(mode==='dry-run')j.command.dryRun=true;
 if(mode==='wrong-result-command')payload.commandType=503;
 if(mode==='wrong-result-id')payload.commandId='B';
 if(mode==='wrong-result-kind')payload.type='other_result';
 if(mode==='wrong-final')payload.finalState='failed';
 if(mode==='result-dry')payload.dryRun=true;
 if(mode==='failed-targets')payload.failList=['synthetic-failed-target'];
 if(mode==='malformed-targets')payload.failList='none';
 if(mode==='missing-targets')delete payload.failList;
 if(mode==='missing-dry')delete j.command.dryRun;
 j.results=[{kind:'exec_result',status:'delivered',attempts:1,createdAtMs:2,payload}];
 latest(main(h)).resolve(response(j));await settle();
 const conclusion=h.sandbox.stateConclusion(j.command,j.results);
 const text=h.el('tc-body').textContent;
 if(mode==='qualified'){assert.equal(conclusion.title,'本机发送已确认');assert.match(conclusion.detail,/收件方送达未知/);assert.ok(text.includes('本机发送已确认'));}
 else {assert.notEqual(conclusion.title,'本机发送已确认');assert.ok(!text.includes('本机发送已确认'));}
 if(['legacy','partial','invalid','wrong-result-command','wrong-result-id','wrong-result-kind','wrong-final','result-dry','failed-targets','malformed-targets','missing-targets','missing-dry'].includes(mode)){assert.match(conclusion.detail,/收件方送达未知/);assert.notEqual(conclusion.title,'任务成功');}
 if(mode==='dry-run')assert.match(conclusion.title,/干跑/);
 if(mode==='unknown')assert.equal(conclusion.title,'结果未知，需核对');
 assert.ok(!h.el('tc-body').innerHTML.includes('<img src=x'));
});


// Outbox kind and callback transport status must not become execution evidence.
for (const kind of ['query_result', 'exec_result', undefined, null, '', 'future_result', '__proto__']) await test(`UI outbox kind ${kind}`, async()=>{
 const h=await start(),j=body();j.command.type=503;
 j.results=[{kind,status:'delivered',attempts:1,createdAtMs:2,payload:{errorCode:201102,marker:'synthetic-query'}}];
 latest(main(h)).resolve(response(j));await settle();
 const markup=h.el('tc-body').innerHTML, text=h.el('tc-body').textContent;
 assert.match(text,/结果与查询记录/);assert.ok(!text.includes('outbox exec_result ·'));
 assert.ok(text.includes(kind==='query_result'?'查询结果（query_result）':kind==='exec_result'?'执行回执（exec_result）':(kind===undefined||kind===null||kind==='')?'类型未记录':`未知类型（${kind}）`));
 assert.match(text,/HTTP 已接纳/);assert.match(text,/不代表消息送达或业务完成/);
 if(kind==='query_result')assert.match(text,/查询记录不代表执行成功或查询完整/);
 assert.equal(markup.includes('<div class="errline">errorCode 201102'),kind==='exec_result');
 assert.equal(h.sandbox.stateConclusion(j.command,j.results).title,'执行中');
});
for (const [status,attempts,expected] of [['pending',0,'等待回调投递'],['pending',2,'等待回调重试'],['dead',4,'回调投递失败'],['skipped',0,'回调已跳过'],['future',1,'回调状态未知'],[undefined,0,'回调状态未记录'],['__proto__',0,'回调状态未知']]) await test(`UI callback transport ${status}/${attempts}`,async()=>{
 const h=await start(),j=body();const row={commandId:'A',kind:'query_result',status,attempts,createdAtMs:2,payload:{items:[]}};j.results=[row];
 latest(main(h)).resolve(response(j));await settle();assert.ok(h.el('tc-body').textContent.includes(expected));
 latest(callbacks(h)).resolve(response({logs:[row]}));await settle();assert.ok(h.el('tc-cb').textContent.includes(expected));
 assert.ok(!h.el('tc-cb').textContent.includes('HTTP 已接纳'));
 if(!['pending','dead','skipped'].includes(status)){assert.match(h.el('tc-cb').textContent,/重试计划未知/);assert.ok(!h.el('tc-cb').textContent.includes('不会自动重试'));}
});
await test('UI delivered callback means HTTP accepted only',async()=>{
 const h=await start();await good(latest(main(h)));latest(callbacks(h)).resolve(response({logs:[{commandId:'A',kind:'query_result',status:'delivered',attempts:1}]}));await settle();
 assert.match(h.el('tc-cb').textContent,/HTTP 已接纳/);assert.match(h.el('tc-cb').textContent,/不代表消息送达或业务完成/);
});
for(const state of ['failed','cancelled'])await test(`UI callback failure does not explain execution ${state}`,async()=>{
 const h=await start(),j=body('A',state);j.results=[{kind:'query_result',status:'dead',lastError:'synthetic-callback-http-500',payload:{errorCode:201102}}];
 latest(main(h)).resolve(response(j));await settle();
 assert.ok(!h.sandbox.stateConclusion(j.command,j.results).detail.includes('synthetic-callback-http-500'));
 assert.match(h.el('tc-body').textContent,/回调错误 lastError：synthetic-callback-http-500/);
});
await test('UI outbox empty does not invent callback policy or query availability',async()=>{
 const h=await start();await good(latest(main(h)));assert.match(h.el('tc-body').textContent,/暂无关联 outbox 记录/);assert.match(h.el('tc-body').textContent,/不能据此判断执行成败或是否存在查询内容/);
});
await test('UI outbox metadata and payload escape hostile values',async()=>{
 const h=await start(),j=body(),x='<img src=x onerror=synthetic>';
 const row={commandId:'A',kind:x,status:x,attempts:x,lastError:x,payload:{value:x},secretMetadata:'synthetic-hidden-token'};j.results=[row];
 latest(main(h)).resolve(response(j));await settle();latest(callbacks(h)).resolve(response({logs:[row]}));await settle();
 for(const id of ['tc-body','tc-cb']){assert.ok(!/<img\b/i.test(h.el(id).innerHTML));assert.ok(!h.el(id).innerHTML.includes('synthetic-hidden-token'));}
 assert.ok(h.el('tc-body').innerHTML.includes('&lt;img'));
});


for(const state of ['queued','running','failed','cancelled','execution_unknown','succeeded'])await test(`UI query row does not change command conclusion ${state}`,async()=>{
 const h=await start(),j=body('A',state);j.command.type=503;
 const before=h.sandbox.stateConclusion(j.command,[]).title;
 j.results=[{kind:'query_result',status:'delivered',attempts:1,payload:{errorCode:0,items:[]}}];
 latest(main(h)).resolve(response(j));await settle();assert.equal(h.sandbox.stateConclusion(j.command,j.results).title,before);
 assert.match(h.el('tc-body').textContent,/查询记录不代表执行成功或查询完整/);
});
await test('UI execution payload retains genuine diagnostics while callback error stays separate',async()=>{
 const h=await start(),j=body('A','failed');j.results=[{kind:'exec_result',status:'dead',attempts:4,lastError:'synthetic-http-error',payload:{commandId:'A',errorCode:201102,errorReason:'synthetic-execution-reason'}}];
 latest(main(h)).resolve(response(j));await settle();const text=h.el('tc-body').textContent;
 assert.match(text,/errorCode 201102/);assert.match(text,/synthetic-execution-reason/);assert.match(text,/回调错误 lastError：synthetic-http-error/);
 assert.ok(!h.sandbox.stateConclusion(j.command,j.results).detail.includes('synthetic-http-error'));
});

for (const [name, rawMsg, expected, overrides] of [
 ['repeated observations', '[{"type":502,"nameList":["same","same","later"]}]', /3 条显示名观察/],
 ['empty observation', '[{"type":502,"nameList":[]}]', /可能仍在加载/],
 ['missing body', undefined, /未取得可核对的名单正文/],
 ['request echo', '{"type":502}', /未取得可核对的名单正文/],
 ['wrong list shape', '[{"type":502,"nameList":[null]}]', /未取得可核对的名单正文/],
 ['different command', '[{"type":502,"nameList":[]}]', /未取得可核对的名单正文/, {commandId:'B'}],
]) await test(`502 distinguishes ${name} from completeness`, async () => {
 const h=await start(), j=body('A','succeeded');
 j.command.type=502;
 j.results=[{kind:'exec_result',status:'pending',attempts:0,payload:{type:'exec_result',commandType:502,
   commandId:'A',dryRun:false,finalState:'succeeded',errorCode:0,rawMsg,...overrides}}];
 latest(main(h)).resolve(response(j));await settle();
 const text=h.el('tc-body').textContent;
 assert.match(text,expected);
 assert.match(text,/名单完整性未知/);
 assert.doesNotMatch(text,/任务成功|已读全/);
});
await test('502 server dry run displays no device read', async () => {
 const h=await start(), j=body('A','succeeded');
 Object.assign(j.command,{type:502,dryRun:true});
 latest(main(h)).resolve(response(j));await settle();
 assert.match(h.el('tc-body').textContent,/服务端模拟，未读取设备联系人/);
});


for(const type of [205,208,209,218])for(const receipt of [true,false])await test(`${type} failed send is not safe to copy (receipt=${receipt})`,async()=>{
 const h=await start(),j=body('A','failed');Object.assign(j.command,{type,dryRun:false});
 j.results=receipt?[{kind:'exec_result',status:'pending',attempts:0,payload:{commandId:'A',commandType:type,errorCode:201004,errorReason:'发送结果未知；不得自动重试'}}]:[];
 latest(main(h)).resolve(response(j));await settle();
 assert.match(h.el('tc-body').textContent,/发送未获确认/);assert.match(h.el('tc-body').textContent,/服务端记录为失败/);
 assert.equal(h.el('tc-copynew').disabled,true);
 const before=h.requests.length,route=h.sandbox.location.hash;
 h.el('tc-copynew').onclick(); // handler itself must reject, even when invoked without native disabled behavior
 assert.equal(h.requests.length,before);assert.equal(h.sandbox.location.hash,route);
 assert.equal(j.command.state,'failed');
 assert.ok(!h.sandbox.stateConclusion(j.command,j.results).next.join(' ').includes('重走预检'));
});
await test('dry-run and unrelated failure do not inherit send side-effect lock',async()=>{
 const h=await start();
 assert.ok(!h.sandbox.stateConclusion({type:205,state:'failed',dryRun:true},[]).blockCopy);
 assert.ok(!h.sandbox.stateConclusion({type:503,state:'failed',dryRun:false},[]).blockCopy);
});
await settle();await test('No unhandled rejection' ,async()=>assert.deepEqual(errors,[]));
console.log(JSON.stringify({passed,failed,actualSource:process.env.ADMIN_SOURCE || path.join(root,'admin/index.html')}));
if(failed)process.exitCode=1;
