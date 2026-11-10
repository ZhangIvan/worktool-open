// Synthetic DOM + actual production functions; no browser or network claim.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';
const source = readFileSync(new URL('../admin/index.html', import.meta.url), 'utf8');
function fn(name) {
  const start = source.indexOf('function ' + name + '(');
  assert.ok(start >= 0);
  const next = source.indexOf('\nfunction ', start + 1);
  return source.slice(start, next < 0 ? source.indexOf('</script>', start) : next);
}
const settle = async () => { for (let i=0;i<5;i++) await new Promise(r=>setImmediate(r)); };
function harness() {
  const ids = new Map(), requests = [];
  class Node {
    constructor(){this._html='';this.textContent='';this.value='';this.disabled=false;this.checked=false;}
    set id(v){this._id=v;ids.set(v,this);} get id(){return this._id;}
    set innerHTML(v){this._html=v;for(const m of v.matchAll(/id=['"]([^'"]+)['"]/g)){const n=new Node();n.id=m[1];}for(const m of v.matchAll(/<select\b([^>]*)>([\s\S]*?)<\/select>/g)){const id=m[1].match(/id=['"]([^'"]+)['"]/);if(!id)continue;const options=[...m[2].matchAll(/<option\b([^>]*)>/g)];const selected=options.find(o=>/\bselected\b/.test(o[1]))||options[0];const value=selected?.[1].match(/value=['"]([^'"]*)['"]/);const n=ids.get(id[1]);n.value=value?.[1]||'';n.disabled=/\bdisabled\b/.test(m[1]);}}
    get innerHTML(){return this._html;}
    appendChild(n){if(n.id)ids.set(n.id,n);return n;}
  }
  const get=id=>{if(!ids.has(id)){const n=new Node();n.id=id;}return ids.get(id);};
  const c={console,Number,String,JSON,Math,document:{createElement:()=>new Node()},$:get,AUTH_REVISION:1,location:{hash:'#/settings'},token:'synthetic',
    api(method,url,body,tok,current){let resolve,reject;const p=new Promise((a,b)=>{resolve=a;reject=b;});requests.push({method,url,body,current,resolve,reject});return p;},
    setAuthPill:()=>{},loadCatalog:()=>new Promise(()=>{}),wsTabs:()=>'',pageHead:()=>'',btnPrimary:()=>'',ico:()=>'',esc:v=>String(v??''),fmtMs:v=>'time:'+v,prettyJSON:v=>JSON.stringify(v),forEach:()=>{},okmsg:()=>{},banner:()=>{},confirmBox:()=>{},riskPill:()=>'',setTimeout:()=>{},clearTimeout:()=>{}};
  vm.createContext(c);
  vm.runInContext(fn('renderSettings')+'\n'+fn('renderQueryRetentionResult')+'\n'+fn('queryRetentionState'),c);
  return {c,get,ids,requests};
}
const config={windowSeconds:60,minSamples:10,threshold:0.5,cooldownSeconds:30,closeSamples:3};
const breakerRequest=h=>h.requests.find(r=>r.url==='/api/v1/admin/settings');
{
 const h=harness();h.c.renderSettings();assert.equal(h.get('bk-save').disabled,true);
 assert.equal(h.requests.filter(r=>r.method==='PUT').length,0,'render never changes configuration');
 breakerRequest(h).resolve({breaker:config});await settle();assert.equal(h.get('bk-save').disabled,false);
 h.get('bk-window').value='10.5';h.get('bk-save').onclick();assert.equal(h.requests.filter(r=>r.method==='PUT').length,0);
 h.get('bk-window').value='120';h.get('bk-threshold').value='25';h.get('bk-save').onclick();h.get('bk-save').onclick();
 const saves=h.requests.filter(r=>r.method==='PUT');assert.equal(saves.length,1,'pending clicks cannot duplicate the write');
 assert.equal(saves[0].url,'/api/v1/admin/settings/breaker');
 assert.deepEqual(JSON.parse(JSON.stringify(saves[0].body)),{...config,windowSeconds:120,threshold:0.25});
 saves[0].resolve({applied:true,breaker:{...config,windowSeconds:120,threshold:0.25}});await settle();
 assert.match(h.get('bk-status').textContent,/已保存并应用/);assert.equal(h.get('bk-threshold').value,25);
 assert.equal(h.requests.some(r=>r.url.includes('/reset')),false,'configuration never resets state');
}
{
 const h=harness();h.c.renderSettings();breakerRequest(h).reject(new Error('503'));await settle();
 assert.equal(h.get('bk-save').disabled,true);assert.match(h.get('bk-status').textContent,/未知/);
}
{
 const h=harness();h.c.renderSettings();breakerRequest(h).resolve({breaker:{...config,threshold:0}});await settle();
 assert.equal(h.get('bk-save').disabled,true,'invalid server response cannot become editable known state');
}
{
 const h=harness();h.c.renderSettings();breakerRequest(h).resolve({breaker:config});await settle();
 h.get('bk-save').onclick();h.requests.find(r=>r.method==='PUT').reject(new Error('timeout'));await settle();
 assert.equal(h.get('bk-save').disabled,true);assert.match(h.get('bk-status').textContent,/未确认/);
 const count=h.requests.length;await settle();assert.equal(h.requests.length,count,'no automatic retry');
 h.get('bk-reload').onclick();h.requests.at(-1).resolve({breaker:config});await settle();assert.equal(h.get('bk-save').disabled,false);
}
for(const change of ['auth','route','rerender']) {
 const h=harness();h.c.renderSettings();const old=breakerRequest(h);
 if(change==='auth')h.c.AUTH_REVISION++;else if(change==='route')h.c.location.hash='#/devices';else h.c.renderSettings();
 old.resolve({breaker:config});await settle();assert.notEqual(h.get('bk-window').value,60,'stale load fenced: '+change);
}
{
 const h=harness();h.c.renderSettings();breakerRequest(h).resolve({breaker:config});await settle();h.get('bk-save').onclick();
 const pending=h.requests.find(r=>r.method==='PUT');h.c.AUTH_REVISION++;
 const prior=h.get('bk-status').textContent;pending.resolve({applied:true,breaker:config});await settle();
 assert.equal(h.get('bk-status').textContent,prior,'old identity write response cannot label new identity applied');
}
console.log('PASS production breaker editor: read/write API, validation, double-click, no reset, failure/identity/navigation fences; synthetic DOM only');

// S5 收尾：可折叠容器契约 + GET/PUT source 回显 + 400 后端 message 原样回显（字符串/合成 DOM 断言）
assert.ok(source.includes("<details class='adv' id='bk-editor'>"), 'breaker form ships in the page-standard collapsible details.adv container');
assert.ok(/<summary>[^<]*熔断参数/.test(source), 'summary labels the collapsible breaker form');
{
 const h=harness();h.c.renderSettings();
 breakerRequest(h).resolve({breaker:{...config,source:'default'}});await settle();
 assert.match(h.get('bk-src').textContent,/default/,'GET backfill surfaces the live source');
 h.get('bk-threshold').value='80';h.get('bk-save').onclick();
 const put=h.requests.find(r=>r.method==='PUT');
 assert.equal(JSON.parse(JSON.stringify(put.body)).threshold,0.8,'80% converts to the backend 0.8 decimal on the wire');
 put.resolve({applied:true,breaker:{...config,threshold:0.8,source:'persisted'}});await settle();
 assert.match(h.get('bk-src').textContent,/persisted/,'save success refreshes the source display from the PUT response');
}
{
 const invalid=new Error('400');invalid.status=400;
 invalid.serverMessage='熔断参数越界（windowSeconds 10~3600 / minSamples 1~1000 / threshold (0,1] / cooldownSeconds 5~3600 / closeSamples 1~100）';
 const h=harness();h.c.renderSettings();breakerRequest(h).resolve({breaker:config});await settle();
 h.get('bk-save').onclick();h.requests.find(r=>r.method==='PUT').reject(invalid);await settle();
 assert.ok(h.get('bk-status').textContent.includes(invalid.serverMessage),'400 backend message shown verbatim');
 assert.equal(h.get('bk-save').disabled,false,'400 keeps the known configuration editable for in-place correction');
 const count=h.requests.length;await settle();assert.equal(h.requests.length,count,'no automatic retry after 400');
}
console.log('PASS breaker S5 form: collapsible contract, source=persisted echo, 400 verbatim message; synthetic only');

const settings = {guard:{},breaker:config,encryption:{enabled:false,enforced:false,note:'synthetic'},eventCallbacks:{}};
const settingsRequest = h => h.requests.filter(r=>r.url==='/api/v1/admin/settings').at(-1);
{
 const h=harness(); h.c.renderSettings();
 h.get('enc-toggle').onclick(); assert.equal(h.requests.filter(r=>r.method==='PUT').length,0);
 settingsRequest(h).resolve(settings); await settle();
 assert.equal(h.get('enc-toggle').disabled,false);
 h.get('enc-toggle').onclick(); h.get('enc-toggle').onclick();
 const writes=h.requests.filter(r=>r.method==='PUT'); assert.equal(writes.length,1);
 assert.equal(writes[0].url,'/api/v1/admin/settings/encryption'); assert.equal(writes[0].body.enabled,true);
 writes[0].reject(new Error('timeout'));await settle();
 assert.equal(h.get('enc-toggle').disabled,true);assert.match(h.get('enc-state').textContent,/未确认/);
 const count=h.requests.length;await settle();assert.equal(h.requests.length,count);
}
for(const encryption of [{enabled:true},{enabled:true,enforced:false}]) {
 const h=harness();h.c.renderSettings();settingsRequest(h).resolve({...settings,encryption});await settle();
 assert.equal(h.get('enc-toggle').disabled,true,'old or inconsistent server contract is not presented as enforced');
}
for(const change of ['auth','route','rerender']) {
 const h=harness();h.c.renderSettings();const old=settingsRequest(h);
 if(change==='auth')h.c.AUTH_REVISION++;else if(change==='route')h.c.location.hash='#/devices';else h.c.renderSettings();
 old.resolve(settings);await settle();assert.equal(h.get('enc-toggle').disabled,true,'stale encryption response fenced: '+change);
}
console.log('PASS encryption UI: authoritative contract, unknown-state gate, single pending write, no retry, stale response fences');

const known = {...settings, guard:{l1WindowSeconds:60,l1MaxPerTx:10,whitelistDefaultDeny:false},eventCallbacks:{pushEventCallback:true,pushImage:false}};
const puts = h => h.requests.filter(r=>r.method==='PUT');
async function readySettings() { const h=harness(); h.c.renderSettings(); settingsRequest(h).resolve(known); await settle(); return h; }
{
 const h=harness();h.c.renderSettings();h.get('sv-save-all').onclick();await settle();assert.equal(puts(h).length,0);
 settingsRequest(h).reject(new Error('offline'));await settle();h.get('g-save').onclick();assert.equal(puts(h).length,0);
 assert.equal(h.get('ev-save').disabled,true);
}
for(const value of ['', '0', '10.5', 'abc', '3601']) {
 const h=await readySettings();h.get('g-window').value=value;h.get('sv-save-all').onclick();await settle();assert.equal(puts(h).length,0,'no silent default for '+value);
}
{
 const h=await readySettings();h.get('sv-save-all').onclick();h.get('sv-save-all').onclick();h.get('enc-toggle').onclick();await settle();
 assert.equal(puts(h).length,1);assert.equal(h.get('ev-save').disabled,true);
 puts(h)[0].resolve({applied:true,guard:known.guard});await settle();assert.equal(puts(h).length,2);
 puts(h)[1].reject(new Error('timeout'));await settle();
 assert.match(h.get('sv-applied').textContent,/限流.*已确认保存.*其余.*未确认/);
 assert.equal(h.get('g-save').disabled,true);const count=h.requests.length;await settle();assert.equal(h.requests.length,count);
 h.get('sv-reload').onclick();settingsRequest(h).resolve(known);await settle();assert.equal(h.get('g-save').disabled,false);
}
for(const change of ['auth','route','rerender']) {
 const h=await readySettings();h.get('sv-save-all').onclick();await settle();const first=puts(h)[0];
 if(change==='auth')h.c.AUTH_REVISION++;else if(change==='route')h.c.location.hash='#/devices';else h.c.renderSettings();
 first.resolve({applied:true,guard:known.guard});await settle();assert.equal(puts(h).length,1,'never write second setting under new view/identity: '+change);
}
{
 const h=await readySettings();h.get('g-save').onclick();await settle();puts(h)[0].resolve({applied:true,guard:{...known.guard,l1MaxPerTx:11}});await settle();
 assert.match(h.get('sv-applied').textContent,/未确认/);assert.equal(h.get('sv-save-all').disabled,true);
}
{
 const h=await readySettings();h.get('ev-save').onclick();await settle();puts(h)[0].resolve(known.eventCallbacks);await settle();
 assert.match(h.get('sv-applied').textContent,/事件回调已确认保存/);assert.equal(h.get('g-save').disabled,false);
}
console.log('PASS actual guard/event controls: read gate, strict validation, pending lock, partial commit, identity/route fences, ack comparison and explicit reconciliation; synthetic only');
