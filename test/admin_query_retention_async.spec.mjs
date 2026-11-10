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
{
  const h=harness();h.c.renderSettings();
  assert.equal(h.get('qr-mode').value,'','loading must not imply A or B');
  assert.equal(h.get('qr-mode').disabled,true);
  h.requests.find(r=>r.url.endsWith('/query-retention')).reject(Object.assign(new Error('401'),{status:401}));await settle();
  assert.equal(h.get('qr-mode').value,'','unauthorized mode remains unknown');
  assert.equal(h.get('qr-save').disabled,true);
}
{
  const h=harness();h.c.renderSettings();
  const load=h.requests.find(r=>r.url.endsWith('/query-retention'));assert.ok(load);
  load.resolve({mode:'B',version:1,enabled:true});await settle();
  assert.equal(h.get('qr-mode').value,'B');assert.equal(h.get('qr-save').disabled,false);
  h.get('qr-mode').value='A';h.get('qr-save').onclick();
  const save=h.requests.find(r=>r.method==='PUT'&&r.url.endsWith('/query-retention'));
  assert.deepEqual(JSON.parse(JSON.stringify(save.body)),{mode:'A',expectedVersion:1});
  assert.equal('enabled' in save.body,false);
  h.c.AUTH_REVISION++;save.resolve({mode:'A',version:2});await settle();
  assert.equal(h.requests.filter(r=>r.url.endsWith('/query-retention')).length,2,'old token save must not load new state');
}
{
  const h=harness();h.c.renderSettings();const load=h.requests.find(r=>r.url.endsWith('/query-retention'));
  h.c.location.hash='#/devices';load.resolve({mode:'A',version:2,enabled:false});await settle();
  assert.notEqual(h.get('qr-mode').value,'A','navigation fences stale configuration');
}
{
  const h=harness();h.c.renderSettings();const load=h.requests.find(r=>r.url.endsWith('/query-retention'));
  load.reject(new Error('synthetic disabled'));await settle();assert.equal(h.get('qr-save').disabled,true);
  assert.match(h.get('qr-status').textContent,/未启用/);
}
{
  const h=harness();const cmd={commandId:'synthetic-c',target:'synthetic-t'};
  h.c.renderQueryRetentionResult(cmd,()=>true);
  assert.equal(h.requests.length,1);assert.ok(!h.requests[0].url.includes('/body'));
  h.requests[0].resolve({...cmd,dataState:'provisional',deliveryState:'waiting',mode:'B',bodyExpires:999});await settle();
  assert.match(h.get('tc-query-retention').innerHTML,/未确认/);assert.equal(h.requests.length,1,'metadata never automatically reads body');
  h.get('tc-query-body').onclick();assert.equal(h.requests.length,2);assert.ok(h.requests[1].url.includes('/body?target=synthetic-t'));
  h.c.AUTH_REVISION++;h.requests[1].resolve({...cmd,body:{name:'synthetic-private'}});await settle();
  assert.equal(h.get('tc-query-content').textContent,'','stale body never renders');
}
{
  const h=harness(),cmd={commandId:'synthetic-c',target:'synthetic-t'};
  h.c.renderQueryRetentionResult(cmd,()=>true);h.requests[0].resolve({...cmd,dataState:'confirmed',deliveryState:'pending'});await settle();
  h.get('tc-query-body').onclick();h.requests[1].resolve({...cmd,dataState:'expired'});await settle();
  assert.match(h.get('tc-query-content').textContent,/已过期/);
}
console.log('PASS admin query retention async: config CAS, token/navigation guards, explicit body reads, expiry labels');

// 505 joins the real task-render gate and uses explicit text-only body display.
{
 assert.match(fn('renderTaskCurrentBody'), /\[239, 503, 505, 506, 507\].*renderQueryRetentionResult/);
 const h=harness(),cmd={commandId:'recent-505',target:'synthetic-device',type:505};
 h.c.renderQueryRetentionResult(cmd,()=>true);
 h.requests[0].resolve({...cmd,dataState:'rejected-terminal',deliveryState:'suppressed'});await settle();
 assert.equal(h.requests.length,1,'505 body is not fetched automatically');
 h.get('tc-query-body').onclick();
 const body={type:505,messageList:['<img src=x onerror=alert(1)>']};
 h.requests[1].resolve({...cmd,body});await settle();
 assert.equal(h.get('tc-query-content').textContent,JSON.stringify(body));
 assert.equal(h.get('tc-query-content').innerHTML,'','names are text, not DOM HTML');
}

{
 const h=harness();h.c.renderSettings();
 h.requests.find(r=>r.url.endsWith('/query-retention')).resolve({mode:'B',version:7,enabled:true});await settle();
 h.get('qr-save').onclick();h.requests.find(r=>r.method==='PUT').reject(new Error('401'));await settle();
 const reads=h.requests.filter(r=>r.url.endsWith('/query-retention')&&r.method==='GET');
 assert.equal(h.get('qr-mode').value,'','reload clears stale selection immediately');
 reads.at(-1).reject(new Error('401'));await settle();
 assert.equal(h.get('qr-mode').value,'','failed reload cannot present stale B as current');
 assert.equal(h.get('qr-save').disabled,true);
}

// The existing239 production result uses the same explicit metadata/body consumer.
{
 const h=harness(),cmd={commandId:'qr-239',target:'synthetic-device',type:239};
 h.c.renderQueryRetentionResult(cmd,()=>true);
 assert.equal(h.requests.length,1);assert.ok(!h.requests[0].url.includes('/body'));
 h.requests[0].resolve({...cmd,dataState:'confirmed',deliveryState:'pending'});await settle();
 h.get('tc-query-body').onclick();h.requests[1].resolve({...cmd,body:{type:504,extraText:'239',groupName:'synthetic',qrcode:'<script>not-html</script>'}});await settle();
 assert.match(h.get('tc-query-content').textContent,/not-html/);assert.equal(h.get('tc-query-content').innerHTML,'');
}
