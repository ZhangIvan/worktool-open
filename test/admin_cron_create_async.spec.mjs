/* Actual cron create entrypoint, dedicated POST fixture, Node VM / synthetic DOM only.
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
const response = (body, status = 200) => ({ status, ok: status >= 200 && status < 300, statusText: "synthetic", headers:{get:()=>"application/json"}, json: async () => clone(body) });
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

// A deterministic IndexedDB transaction model, not a browser implementation.
// All contexts share one serial transaction queue; changes become durable only
// on transaction completion. This exposes claim races and aborted writes.
function intentDatabase(seed = null) {
 const state = {record:seed,queue:[],busy:false,failOpen:false,failWrite:false,failCommit:false,holdCommit:false,pendingCommits:[],commits:[]};
 const kick = () => {if(state.busy || !state.queue.length)return;state.busy=true;state.queue.shift()();};
 const indexedDB = {open(){const request={};setImmediate(()=>{
  if(state.failOpen){request.onerror?.({});return;}
  request.result={close(){},createObjectStore(){},transaction(_name,mode){
   const tx={read:null,write:undefined,ended:false,objectStore(){return {get(){const q={};tx.read=q;return q;},put(value){if(state.failWrite)throw new Error('synthetic write failure');tx.write=clone(value);}};},
    abort(){if(tx.ended)return;tx.ended=true;setImmediate(()=>{tx.onabort?.({});release();});}};
   let active=false,released=false;
   const release=()=>{if(released)return;released=true;if(active){state.busy=false;kick();}};
   state.queue.push(()=>{active=true;if(tx.ended){release();return;}setImmediate(()=>{
    if(tx.ended){release();return;}tx.read.result=state.record==null?undefined:clone(state.record);tx.read.onsuccess?.({});
    const commit=()=>{if(tx.ended)return;if(state.failCommit && mode==='readwrite'){tx.abort();return;}
     tx.ended=true;if(tx.write!==undefined){state.record=clone(tx.write);state.commits.push(clone(tx.write));}
     tx.oncomplete?.({});release();};
    if(state.holdCommit && mode==='readwrite')state.pendingCommits.push(commit);else setImmediate(commit);
   });});kick();return tx;
  }};request.onsuccess?.({});
 });return request;}};
 return {state,indexedDB};
}
function harness({database=intentDatabase(),noStorage=false,capability,cryptoMissing=false}={}) {
 const {document,ids}=makeDom(html.slice(0,html.indexOf('<script>')));
 const requests=[],posts=[],lookups=[],caps=[],timers=new Map(),listeners=new Map(),storage=new Map();let timer=0,random=0;
 const sandbox={console,document,location:{hash:'#/tasks-cron',pathname:'/admin/',search:'',origin:'https://synthetic.invalid'},
 history:{replaceState(_s,_t,hash){sandbox.location.hash=hash;}},navigator:{},
 localStorage:{getItem:k=>storage.get(k)??null,setItem:(k,v)=>storage.set(k,v),removeItem:k=>storage.delete(k)},
 sessionStorage:{getItem:()=>null,setItem(){},removeItem(){}},
 indexedDB:noStorage?undefined:database.indexedDB,
 crypto:cryptoMissing?undefined:{getRandomValues(bytes){for(let i=0;i<bytes.length;i++)bytes[i]=(++random)%256;return bytes;}},
 fetch(url,options){
  if(url==='/api/v1/admin/cron-jobs' && options.method==='POST'){const d=deferred();posts.push({...d,url,options});return d.promise;}
  assert.equal(options.method,'GET','synthetic test permits only the exact create POST; other writes forbidden');
  if(url==='/api/v1/admin/cron-jobs/creation?capabilities=1'){caps.push({url,options});return capability?capability(url,options):Promise.resolve(response({protocolVersion:1,serverTimeMs:1794216600000,windowMs:86400000}));}
  if(url.startsWith('/api/v1/admin/cron-jobs/creation?idempotencyKey=')){const d=deferred();lookups.push({...d,url,options});return d.promise;}
  if(url==='/api/v1/admin/tokens')return Promise.resolve(response({tokens:[]}));
  if(url.startsWith('/api/v1/admin/catalog'))return Promise.resolve(response({commands:[]}));
  if(url==='/api/v1/admin/devices')return Promise.resolve(response({devices:[]}));
  assert.equal(url,'/api/v1/admin/cron-jobs');const d=deferred();requests.push({...d,url,options});return d.promise;
 },
 setTimeout:(fn,ms)=>{timers.set(++timer,{fn,ms});return timer;},clearTimeout:id=>timers.delete(id),
 setInterval:(fn,ms)=>{timers.set(++timer,{fn,ms});return timer;},clearInterval:id=>timers.delete(id),
 addEventListener:(kind,fn)=>listeners.set(kind,fn),AbortController,URL,URLSearchParams,Date,Math,JSON,Promise,Object,Array,String,Number,Boolean,RegExp,Error,Uint8Array,isFinite,parseInt,parseFloat};
 sandbox.window=sandbox;sandbox.globalThis=sandbox;vm.createContext(sandbox);vm.runInContext(script,sandbox,{filename:'actual-admin#cron-creation-intents'});
 const h={sandbox,requests,posts,lookups,caps,timers,database,storage,el:id=>ids.get(id),nav(hash){sandbox.location.hash=hash;listeners.get('hashchange')();},save(value){ids.get('open-session').click();ids.get('token').value=value;ids.get('save-token').click();}};
 h.messages=[];const showBanner=sandbox.banner;sandbox.banner=message=>{h.messages.push(message);showBanner(message);};
 h.fill=()=>{for(const [id,value] of Object.entries({'cjr-name':'synthetic inspection','cjr-target':'synthetic-device','cjr-type':'503','cjr-expr':'30 9 * * *','cjr-params':'{}'}))h.el(id).value=value;};
 h.begin=async()=>{await settle();h.fill();h.el('cjr-create').click();h.el('modal-ok')?.click();await settle();};
 h.recover=async()=>{h.el('cjr-recover').click();await settle();};
 return h;
}
const jobId='c0000000-0000-4000-8000-000000000001';
function receiptFor(h,{lookup=false,state='enabled',expired=false,replayed=lookup}={}) {
 const key=h.database.state.record.idempotencyKey,at=Number(key.split('.')[1]);
 return response({creation:{idempotencyKey:key,jobId,createdAtMs:at+10,expiresAtMs:at+86400000,replayed,expired},serverTimeMs:expired?at+86400001:at+20,
  current:{state,job:state==='deleted'?null:{jobId,enabled:state==='enabled',name:'synthetic inspection',target:'synthetic-device',type:503,cronExpr:'30 9 * * *',nextFireMs:at+60000}}},lookup?200:201);
}
const assertUnknown=h=>{assert.equal(h.el('cjr-create').disabled,true);assert.equal(h.el('cjr-create').getAttribute('aria-busy'),'false');assert.ok(/未知|未确认/.test(h.el('cjr-create-state').textContent),h.el('cjr-create-state').textContent);};
const assertMinimal=h=>{const records=h.database.state.commits;assert.ok(records.length);for(const r of records){assert.ok(Object.keys(r).every(k=>['version','idempotencyKey','status','createdAtMs','updatedAtMs','jobId'].includes(k)));assert.ok(!JSON.stringify(r).includes('synthetic'));}};
let passed=0,failed=0;const rejections=[];process.on('unhandledRejection',e=>rejections.push(String(e)));
async function test(name,fn){try{await fn();await settle();assert.deepEqual(rejections,[]);passed++;console.log('ok '+name);}catch(e){failed++;console.error('FAIL '+name+'\n'+e.stack);}}
await test('actual create action confirms activation and persists an opaque key before its single POST',async()=>{
 const h=harness();await settle();h.fill();h.el('cjr-create').click();assert.equal(h.posts.length,0);assert.ok(h.el('modal-box').textContent.includes('立即启用'));h.el('modal-ok').click();await settle();
 assert.equal(h.posts.length,1);const body=JSON.parse(h.posts[0].options.body);assert.match(body.idempotencyKey,/^cc1\.1794216600000\.[0-9a-f]{32}$/);assert.equal(h.database.state.record.idempotencyKey,body.idempotencyKey);assert.equal(h.database.state.record.status,'pending');assertMinimal(h);
 assert.equal(h.posts[0].options.redirect,'error');assert.equal(h.posts[0].options.cache,'no-store');assert.equal(h.el('cjr-create').disabled,true);assert.ok(h.el('cjr-intent-id').textContent.includes(body.idempotencyKey));
});
await test('transaction must commit before any creation POST',async()=>{
 const database=intentDatabase();const h=harness({database});await settle();database.state.holdCommit=true;h.fill();h.el('cjr-create').click();h.el('modal-ok').click();await settle();assert.equal(h.posts.length,0);assert.equal(database.state.record,null);assert.equal(database.state.pendingCommits.length,1);
 database.state.pendingCommits[0]();await settle();assert.equal(h.posts.length,1);
});
await test('rapid clicks and retained confirmation callbacks cannot duplicate or reuse a completed intent',async()=>{
 const h=harness();await settle();h.fill();const submit=h.el('cjr-create').onclick;submit();const accept=h.el('modal-ok').onclick;accept();submit();accept();await settle();assert.equal(h.posts.length,1);
 h.posts[0].resolve(receiptFor(h));await settle();accept();await settle();assert.equal(h.posts.length,1);assert.equal(h.database.state.record.status,'committed');
});
await test('cancel Escape and dialog replacement leave no durable unknown gate or POST',async()=>{
 for(const dismiss of ['close','Escape','replace']){const h=harness();await settle();h.fill();h.el('cjr-create').click();const accept=h.el('modal-ok').onclick;
  if(dismiss==='Escape')h.sandbox.document.listeners.get('keydown')({key:'Escape'});else if(dismiss==='replace')h.el('open-session').click();else h.sandbox.closeModal();
  accept();await settle();assert.equal(h.posts.length,0);assert.equal(h.database.state.record,null);assert.equal(h.el('cjr-create').disabled,false);}
});
await test('invalid local input never persists or confirms and never echoes JSON data',async()=>{
 const h=harness();await settle();h.el('cjr-create').click();assert.ok(!h.el('modal-ok'));h.fill();h.el('cjr-type').value='bad';h.el('cjr-create').click();h.fill();h.el('cjr-params').value='{synthetic-private-marker';h.el('cjr-create').click();await settle();assert.equal(h.posts.length,0);assert.equal(h.database.state.record,null);assert.equal(h.el('cjr-create').disabled,false);assert.ok(!h.el('banner').textContent.includes('synthetic-private'));
});
await test('provably invalid params type name and field count fail before the durable intent claim',async()=>{
 const cases=[...['null','[]','"text"','42','true','{"type":999}'].map(value=>['cjr-params',value]),
  ...['503bad','503.5','0','-1','9007199254740993'].map(value=>['cjr-type',value]),
  ['cjr-name','x'.repeat(129)],['cjr-name','中'.repeat(43)],['cjr-name','\ud800'],['cjr-expr','* * * *'],['cjr-expr','* * * * * *'],['cjr-params',JSON.stringify({x:'x'.repeat(65536)})]];
 for(const [id,value] of cases){const h=harness();await settle();h.fill();h.el(id).value=value;h.el('cjr-create').click();await settle();assert.ok(!h.el('modal-ok'),id);assert.equal(h.posts.length,0);assert.equal(h.caps.length,0);assert.equal(h.database.state.record,null);assert.equal(h.el('cjr-create').disabled,false);}
 const h=harness();await settle();h.fill();h.el('cjr-name').value='中'.repeat(42);h.el('cjr-params').value='{"type":503}';h.el('cjr-create').click();assert.ok(h.el('modal-ok'));
});
await test('reviewed snapshot is escaped and persisted metadata never contains payload approval or credentials',async()=>{
 const h=harness();await h.save('synthetic-secret');await settle();h.fill();h.el('cjr-name').value='<img src=x onerror=bad>';h.el('cjr-approval').value='synthetic-approval';h.el('cjr-create').click();assert.equal(h.el('modal-box').querySelectorAll('img,script').length,0);
 // W4 L5b M3-2 期望值同步：创建体现在恒含 timezone（时区选择缺省 UTC）——
 // 字段新增（additive），既有键断言不降。
 h.el('cjr-name').value='later';h.el('cjr-params').value='{"later":true}';h.el('modal-ok').click();await settle();const body=JSON.parse(h.posts[0].options.body);assert.deepEqual({...body,idempotencyKey:undefined},{name:'<img src=x onerror=bad>',target:'synthetic-device',cronExpr:'30 9 * * *',type:503,params:{},approvalId:'synthetic-approval',timezone:'UTC',idempotencyKey:undefined});assertMinimal(h);
});
for(const failure of ['missing','open','write','commit'])await test('storage '+failure+' fails closed without a volatile/keyless POST',async()=>{
 const database=intentDatabase();if(failure==='open')database.state.failOpen=true;const h=harness({database,noStorage:failure==='missing'});await settle();if(failure==='write')database.state.failWrite=true;if(failure==='commit')database.state.failCommit=true;await h.begin();assert.equal(h.posts.length,0);assert.equal(h.el('cjr-create').disabled,true);assert.ok(h.el('cjr-create-state').textContent.includes('持久存储不可用'));assert.equal(database.state.record,null);
});
for(const result of [response({},404),response({protocolVersion:0,serverTimeMs:1794216600000,windowMs:86400000}),response({protocolVersion:1,serverTimeMs:'1794216600000',windowMs:86400000}),response({protocolVersion:1,serverTimeMs:1794216600000,windowMs:123})])await test('old or malformed capability never sends create or leaves a sent-unknown lock',async()=>{
 const h=harness({capability:()=>Promise.resolve(result)});await h.begin();assert.equal(h.posts.length,0);assert.equal(h.database.state.record,null);assert.equal(h.el('cjr-create').disabled,false);assert.ok(h.el('cjr-create-state').textContent.includes('不会退回'));
});
await test('CSPRNG unavailable fails before durable claim and POST',async()=>{const h=harness({cryptoMissing:true});await h.begin();assert.equal(h.posts.length,0);assert.equal(h.database.state.record,null);assert.equal(h.el('cjr-create').disabled,false);});
await test('capability in flight cannot survive navigation or auth ABA into a creation',async()=>{
 for(const kind of ['nav','auth']){const d=deferred(),h=harness({capability:()=>d.promise});await h.begin();if(kind==='nav'){h.nav('#/int-api');h.nav('#/tasks-cron');}else{h.save('synthetic-B');h.save('');}d.resolve(response({protocolVersion:1,serverTimeMs:1794216600000,windowMs:86400000}));await settle();assert.equal(h.posts.length,0);assert.equal(h.database.state.record,null);assert.equal(h.el('cjr-create').disabled,false);}
});
await test('two same-origin tabs race one atomic intent claim, not two equal-body POSTs',async()=>{
 const database=intentDatabase(),a=harness({database}),b=harness({database});await settle();a.fill();b.fill();a.el('cjr-create').click();b.el('cjr-create').click();a.el('modal-ok').click();b.el('modal-ok').click();await settle();
 assert.equal(a.posts.length+b.posts.length,1);assert.equal(database.state.commits.filter(r=>r.status==='pending').length,1);assert.equal(a.el('cjr-create').disabled,true);assert.equal(b.el('cjr-create').disabled,true);assert.ok(!a.el('cjr-retry')&&!b.el('cjr-retry'));
});
for(const outcome of ['network','abort',400,401,403,409,500,'malformed','legacy201'])await test('POST '+outcome+' stays durable unknown and never retries or rotates',async()=>{
 const h=harness();await h.begin();const key=h.database.state.record.idempotencyKey;
 if(outcome==='network'||outcome==='abort'){const error=new Error('synthetic-private-network');if(outcome==='abort')error.name='AbortError';h.posts[0].reject(error);}
 else if(outcome==='malformed')h.posts[0].resolve({...response(null,201),json:()=>Promise.reject(new Error('synthetic-private-json'))});
 else if(outcome==='legacy201')h.posts[0].resolve(response({job:{jobId,enabled:true},nextFireMs:1794216660000},201));
 else h.posts[0].resolve(response({error:'INVALID_NAME',message:'synthetic-private-detail'},outcome));
 await settle();assertUnknown(h);assert.equal(h.database.state.record.idempotencyKey,key);assert.equal(h.database.state.record.status,'unknown');assert.equal(h.posts.length,1);assert.ok(h.messages.every(m=>!String(m).includes('synthetic-private')));assert.equal(h.el('cjr-name').value,'synthetic inspection');
 h.el('cj-refresh').click();h.requests.at(-1).resolve(response({jobs:[],occurrences:[]}));await settle();assertUnknown(h);h.el('cjr-create').onclick();assert.equal(h.posts.length,1);assertMinimal(h);
});
await test('reload resumes exact saved intent via authenticated GET, never lost-body POST',async()=>{
 const a=harness();await a.begin();a.posts[0].reject(new Error('lost'));await settle();const b=harness({database:a.database});b.save('synthetic-current');await settle();assertUnknown(b);assert.equal(b.el('cjr-name').value,'');assert.equal(b.posts.length,0);await b.recover();assert.equal(b.lookups.length,1);assert.ok(b.lookups[0].url.endsWith(encodeURIComponent(a.database.state.record.idempotencyKey)));assert.equal(b.lookups[0].options.headers.Authorization,'Bearer synthetic-current');
 b.lookups[0].resolve(receiptFor(b,{lookup:true,state:'disabled'}));await settle();assert.equal(b.database.state.record.status,'committed');assert.equal(b.posts.length,0);assert.ok(b.el('cjr-create-state').textContent.includes('已停用，不会重新启用'));assert.ok(b.el('cjr-create').textContent.includes('新意图'));
});
for(const result of [response({error:'CRON_CREATION_UNRESOLVED',message:'unknown'},404),response({},401),response({},500)])await test('absent foreign or failed receipt does not authorize replacement',async()=>{
 const a=harness();await a.begin();a.posts[0].reject(new Error('lost'));await settle();const key=a.database.state.record.idempotencyKey,b=harness({database:a.database});await settle();await b.recover();b.lookups[0].resolve(result);await settle();assertUnknown(b);assert.equal(b.posts.length,0);assert.equal(b.database.state.record.idempotencyKey,key);assert.equal(b.database.state.record.status,'unknown');
});
for(const state of ['enabled','disabled','deleted'])await test('historical committed receipt is separate from current '+state+' snapshot',async()=>{
 const h=harness();await h.begin();h.posts[0].resolve(receiptFor(h,{state,replayed:true}));await settle();assert.equal(h.database.state.record.status,'committed');assert.equal(h.posts.length,1);assert.ok(h.el('cjr-create-state').textContent.includes('历史创建已确认'));assert.ok(!h.el('okmsg').textContent.includes('计划已创建并启用'));if(state==='deleted')assert.ok(h.el('okmsg').textContent.includes('已删除，不会恢复'));
});
await test('expired historical receipt remains lookup-only and permits only explicit new intent',async()=>{
 const h=harness();await h.begin();h.posts[0].reject(new Error('lost'));await settle();await h.recover();h.lookups[0].resolve(receiptFor(h,{lookup:true,expired:true,state:'deleted'}));await settle();assert.ok(h.el('cjr-create-state').textContent.includes('超过 24 小时'));assert.equal(h.posts.length,1);
});
await test('identical content explicitly confirmed as a new intent gets a new key',async()=>{
 const h=harness();await h.begin();const first=JSON.parse(h.posts[0].options.body);h.posts[0].resolve(receiptFor(h));await settle();h.el('cjr-create').click();assert.ok(h.el('modal-box').textContent.includes('新的创建意图'));assert.equal(h.posts.length,1);h.el('modal-ok').click();await settle();assert.equal(h.posts.length,2);const second=JSON.parse(h.posts[1].options.body);assert.notEqual(first.idempotencyKey,second.idempotencyKey);delete first.idempotencyKey;delete second.idempotencyKey;assert.deepEqual(first,second);
});
await test('late stale committed response cannot release or paint a newer view',async()=>{
 const h=harness();await h.begin();h.nav('#/int-api');await settle();h.nav('#/tasks-cron');await settle();const list=h.el('cj-body').innerHTML,gets=h.requests.length,auth=h.el('auth-state').textContent;h.posts[0].resolve(receiptFor(h));await settle();assertUnknown(h);assert.equal(h.database.state.record.status,'unknown');assert.equal(h.el('cj-body').innerHTML,list);assert.equal(h.requests.length,gets);assert.equal(h.el('auth-state').textContent,auth);assert.equal(h.el('okmsg').textContent,'');
});
for(const change of ['auth-ABA','clear-auth'])await test('pending '+change+' retains neutral unknown and does not expose old result',async()=>{
 const h=harness();h.save('synthetic-A');await settle();await h.begin();if(change==='auth-ABA'){h.save('synthetic-B');h.save('synthetic-A');}else{h.el('open-session').click();h.el('clear-token').click();}await settle();const ok=h.el('okmsg').textContent,auth=h.el('auth-state').textContent;h.posts[0].resolve(receiptFor(h));await settle();assertUnknown(h);assert.equal(h.el('okmsg').textContent,ok);assert.equal(h.el('auth-state').textContent,auth);assert.equal(h.posts.length,1);
});
await test('stale receipt lookup does not release or repaint after auth change',async()=>{
 const h=harness();await h.begin();h.posts[0].reject(new Error('lost'));await settle();await h.recover();h.save('synthetic-B');await settle();h.lookups[0].resolve(receiptFor(h,{lookup:true}));await settle();assertUnknown(h);assert.equal(h.database.state.record.status,'unknown');assert.equal(h.posts.length,1);
});
for(const bodyStalled of [false,true])await test('watchdog covers '+(bodyStalled?'body':'headers')+' and ignores late acknowledgments',async()=>{
 const h=harness();await h.begin();const d=deferred();if(bodyStalled){h.posts[0].resolve({...response(null,201),json:()=>d.promise});await settle();}h.requests[0].resolve(response({jobs:[],occurrences:[]}));await settle();const watchdog=[...h.timers.values()].filter(x=>x.ms===20000);assert.equal(watchdog.length,1);watchdog[0].fn();await settle();assertUnknown(h);if(bodyStalled)d.resolve((await receiptFor(h).json()));else h.posts[0].resolve(receiptFor(h));await settle();assertUnknown(h);assert.equal(h.database.state.record.status,'unknown');assert.equal(h.posts.length,1);
});
await test('malformed mismatched and non201 receipts cannot release the durable gate',async()=>{
 const changes=[j=>j.creation.idempotencyKey='cc1.1794216600000.'+'f'.repeat(32),j=>j.creation.jobId='bad',j=>j.creation.expiresAtMs=1,j=>j.creation.replayed='false',j=>j.current.state='unknown',j=>j.current.job.enabled=false,j=>j.current.job.jobId='bad'];
 for(const change of changes){const h=harness();await h.begin();const j=await receiptFor(h).json();change(j);h.posts[0].resolve(response(j,201));await settle();assertUnknown(h);}
 for(const status of [200,202,204]){const h=harness();await h.begin();h.posts[0].resolve(response(await receiptFor(h).json(),status));await settle();assertUnknown(h);}
});
await test('receipt storage failure keeps a durable pending gate and blocks new creation',async()=>{
 const h=harness();await h.begin();h.database.state.failWrite=true;h.posts[0].resolve(receiptFor(h));await settle();assert.equal(h.el('cjr-create').disabled,true);assert.ok(h.el('cjr-create-state').textContent.includes('持久存储不可用'));assert.equal(h.database.state.record.status,'pending');assert.equal(h.posts.length,1);
});
await test('corrupt metadata cannot silently erase the unresolved intent',async()=>{
 const database=intentDatabase({version:0,status:'unknown',payload:'synthetic-private'}),h=harness({database});await settle();assert.equal(h.el('cjr-create').disabled,true);assert.ok(h.el('cjr-create-state').textContent.includes('持久存储不可用'));assert.equal(h.posts.length,0);assert.equal(database.state.record.payload,'synthetic-private');
});
await test('strict receipt shape clock bounds expiry and replay flags apply to both POST and GET',async()=>{
 const changes=[j=>j.creation=null,j=>j.creation=[],j=>j.current=[],j=>j.current.job=[],
  j=>j.creation.createdAtMs=j.creation.expiresAtMs,j=>j.creation.createdAtMs=j.creation.expiresAtMs+1,
  j=>j.creation.createdAtMs=1794216599999,j=>j.creation.createdAtMs='1794216600010',
  j=>delete j.serverTimeMs,j=>j.serverTimeMs=Infinity,j=>j.serverTimeMs=1794216600009,
  j=>delete j.creation.expired,j=>j.creation.expired='false',j=>j.creation.expired=true,
  j=>j.serverTimeMs=j.creation.expiresAtMs,j=>j.creation.expiresAtMs++];
 for(const lookup of [false,true])for(const change of changes){
  const h=harness();await h.begin();if(lookup){h.posts[0].reject(new Error('lost'));await settle();await h.recover();}
  const j=await receiptFor(h,{lookup}).json();change(j);(lookup?h.lookups[0]:h.posts[0]).resolve(response(j,lookup?200:201));await settle();assertUnknown(h);assert.notEqual(h.database.state.record.status,'committed');assert.equal(h.posts.length,1);
 }
 const h=harness();await h.begin();h.posts[0].reject(new Error('lost'));await settle();await h.recover();h.lookups[0].resolve(receiptFor(h,{lookup:true,replayed:false}));await settle();assertUnknown(h);
 const expired=harness();await expired.begin();expired.posts[0].resolve(receiptFor(expired,{expired:true}));await settle();assertUnknown(expired);
});
await test('redirects nonJSON and synchronous transport errors never release or leak raw details',async()=>{
 for(const kind of ['redirect','html','throw']){const h=harness();
  if(kind==='throw'){const fetch=h.sandbox.fetch;h.sandbox.fetch=(url,opt)=>{if(opt.method==='POST')throw new Error('synthetic-private-throw');return fetch(url,opt);};}
  await h.begin();if(kind!=='throw')h.posts[0].resolve({...receiptFor(h),...(kind==='redirect'?{redirected:true}:{headers:{get:()=> 'text/html'}})});await settle();assertUnknown(h);assert.equal(h.database.state.record.status,'unknown');assert.ok(h.messages.every(x=>!String(x).includes('synthetic-private')));
 }
});
await test('stalled capability and aborted storage transaction never send an unclaimed POST',async()=>{
 const cap=deferred(),h=harness({capability:()=>cap.promise});await h.begin();h.requests[0].resolve(response({jobs:[],occurrences:[]}));await settle();[...h.timers.values()].find(x=>x.ms===20000).fn();await settle();assert.equal(h.posts.length,0);assert.equal(h.database.state.record,null);assert.equal(h.el('cjr-create').disabled,false);
 cap.resolve(response({protocolVersion:1,serverTimeMs:1794216600000,windowMs:86400000}));await settle();assert.equal(h.posts.length,0);
 const database=intentDatabase(),s=harness({database});await settle();database.state.holdCommit=true;await s.begin();s.requests[0].resolve(response({jobs:[],occurrences:[]}));await settle();[...s.timers.values()].find(x=>x.ms===20000).fn();await settle();database.state.pendingCommits[0]();await settle();assert.equal(s.posts.length,0);assert.equal(database.state.record,null);assert.equal(s.el('cjr-create').disabled,true);
});
await test('auth or navigation after claim but before send keeps a neutral unresolved record without a POST',async()=>{
 for(const kind of ['nav','auth']){const database=intentDatabase(),h=harness({database});await settle();database.state.holdCommit=true;await h.begin();if(kind==='nav'){h.nav('#/int-api');h.nav('#/tasks-cron');}else h.save('synthetic-B');database.state.holdCommit=false;database.state.pendingCommits[0]();await settle();assertUnknown(h);assert.equal(h.posts.length,0);assert.equal(database.state.record.status,'unknown');assert.ok(!h.el('cjr-create-state').textContent.includes('已发送'));}
});
await test('completion away from cron cannot paint unrelated UI or request a list',async()=>{
 const h=harness();await h.begin();h.nav('#/int-api');await settle();const view=h.el('view').innerHTML,gets=h.requests.length;h.posts[0].resolve(receiptFor(h));await settle();assert.equal(h.el('view').innerHTML,view);assert.equal(h.requests.length,gets);assert.equal(h.database.state.record.status,'unknown');
});
await test('late previous-intent lookup cannot overwrite a new intent claimed by another tab',async()=>{
 const a=harness();await a.begin();a.posts[0].reject(new Error('lost'));await settle();const b=harness({database:a.database});await settle();await b.recover();const oldReceipt=receiptFor(b,{lookup:true});await a.recover();a.lookups[0].resolve(receiptFor(a,{lookup:true}));await settle();a.el('cjr-create').click();a.el('modal-ok').click();await settle();const newKey=a.database.state.record.idempotencyKey;b.lookups[0].resolve(oldReceipt);await settle();assert.equal(a.database.state.record.idempotencyKey,newKey);assert.equal(a.database.state.record.status,'pending');assert.equal(b.el('cjr-create').disabled,true);assert.equal(b.posts.length,0);assert.ok(!b.el('cjr-create-state').textContent.includes('持久存储不可用'));
});
await test('late stale response cannot downgrade another tabs recovered receipt',async()=>{
 const a=harness();await a.begin();const b=harness({database:a.database});await settle();await b.recover();b.lookups[0].resolve(receiptFor(b,{lookup:true,state:'disabled'}));await settle();a.nav('#/int-api');a.posts[0].reject(new Error('lost'));await settle();assert.equal(a.database.state.record.status,'committed');assert.equal(a.database.state.record.jobId,jobId);assert.equal(a.posts.length,1);
});
console.log(`Cron creation intent UI: ${passed} passed, ${failed} failed`);process.exitCode=failed?1:0;
