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
  const c={console,Number,String,JSON,Math,atob,Uint8Array,Blob,URL,document:{createElement:()=>new Node()},$:get,AUTH_REVISION:1,location:{hash:'#/settings'},token:'synthetic',
    api(method,url,body,tok,current){let resolve,reject;const p=new Promise((a,b)=>{resolve=a;reject=b;});requests.push({method,url,body,current,resolve,reject});return p;},
    setAuthPill:()=>{},loadCatalog:()=>new Promise(()=>{}),wsTabs:()=>'',pageHead:()=>'',btnPrimary:()=>'',ico:()=>'',esc:v=>String(v??''),fmtMs:v=>'time:'+v,prettyJSON:v=>JSON.stringify(v),forEach:()=>{},okmsg:()=>{},banner:()=>{},confirmBox:()=>{},riskPill:()=>'',setTimeout:()=>{},clearTimeout:()=>{}};
  vm.createContext(c);
  vm.runInContext(fn('renderSettings')+'\n'+fn('renderQueryRetentionResult')+'\n'+fn('queryRetentionState')+'\n'+fn('retainedLogBytes')+'\n'+fn('downloadRetainedLog')+'\n'+fn('queryItemsMetadataValid')+'\n'+fn('renderMultiQueryResult'),c);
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
 assert.match(fn('renderTaskCurrentBody'), /\[239, 503, 505, 506, 507, 514\].*renderQueryRetentionResult/);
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

{
 const h=harness(),cmd={commandId:'log-514',target:'synthetic-device',type:514};
 const log=Buffer.from([31,139,8,0,0,0,0,0,0,0]).toString('base64');
 h.c.renderQueryRetentionResult(cmd,()=>true);h.requests[0].resolve({...cmd,dataState:'confirmed',deliveryState:'pending'});await settle();
 assert.equal(h.requests.length,1);h.get('tc-query-body').onclick();h.requests[1].resolve({...cmd,dataState:'confirmed',body:{type:514,errorCode:0,log,metaJson:'{}'}});await settle();
 assert.equal(h.get('tc-query-download').disabled,false);assert.equal(h.requests.length,2);
 h.c.AUTH_REVISION++;let invoked=0;h.c.downloadRetainedLog=()=>invoked++;h.get('tc-query-download').onclick();assert.equal(invoked,0,'stale view cannot download old private body');
 for(const body of [{type:514,errorCode:0,log:'not base64'}, {type:514,errorCode:0,log:'A'.repeat(131076)}, {type:514,errorCode:1,log}, {type:503,errorCode:0,log}])assert.throws(()=>h.c.retainedLogBytes(body));
}
console.log('PASS 514 explicit bounded compressed-body download gate, malformed data and identity fences; no automatic decompression');

const multiCommand={commandId:'multi-508',target:'synthetic-device',type:508};
function page(overrides={}) { return {...multiCommand,queryResultVersion:1,expectedItems:null,receivedItems:2,transportComplete:false,coverage:'unverified',items:[0,1].map(resultItemIndex=>({resultItemIndex,dataState:'provisional',deliveryState:'waiting',itemOutcome:'observed',bodyAvailable:true,bodyBytes:100})),nextOffset:null,...overrides}; }
{
 const h=harness();h.c.renderMultiQueryResult(multiCommand,()=>true);assert.equal(h.requests.length,1);
 h.requests[0].resolve(page());await settle();assert.match(h.get('tc-qi-status').textContent,/尚未收到.*数量声明/);assert.equal(h.requests.length,1,'metadata never loads any private item body');
 h.get('tc-qi-choice').value='0';h.get('tc-qi-choice').onchange();h.get('tc-qi-read').onclick();h.get('tc-qi-read').onclick();assert.equal(h.requests.length,2);
 h.get('tc-qi-choice').value='1';h.get('tc-qi-choice').onchange();h.requests[1].resolve({...multiCommand,resultItemIndex:0,body:{type:501,queryResultVersion:1,resultItemIndex:0,groupName:'old-private'}});await settle();assert.equal(h.get('tc-qi-content').textContent,'','late previous selection cannot reveal body');
 h.get('tc-qi-read').onclick();h.requests[2].resolve({...multiCommand,resultItemIndex:1,body:{type:501,queryResultVersion:1,resultItemIndex:1,groupName:'<img src=x>',nameList:['same-name','same-name']}});await settle();
 assert.match(h.get('tc-qi-content').textContent,/same-name/);assert.equal(h.get('tc-qi-content').innerHTML,'','observed names are text only');
}
for (const change of ['auth','route','rerender']) {
 const h=harness();h.c.renderMultiQueryResult(multiCommand,()=>true);
 if(change==='auth')h.c.AUTH_REVISION++;else if(change==='route')h.c.location.hash='#/devices';else h.c.renderMultiQueryResult(multiCommand,()=>true);
 h.requests[0].resolve(page());await settle();assert.ok(!h.get('tc-qi-status').textContent.includes('收到 2'),'stale metadata is fenced '+change);
}
{
 const h=harness();h.c.renderMultiQueryResult(multiCommand,()=>true);h.requests[0].resolve(page({nextOffset:50}));await settle();
 h.get('tc-qi-next').onclick();assert.match(h.requests[1].url,/offset=50/);h.requests[1].resolve(page({items:[],nextOffset:null}));await settle();
 assert.equal(h.get('tc-qi-next').disabled,true);assert.match(h.get('tc-qi-rows').innerHTML,/不能据此判断/);
 h.get('tc-qi-prev').onclick();assert.match(h.requests[2].url,/offset=0/);
}
{
 const h=harness();h.c.renderMultiQueryResult(multiCommand,()=>true);h.requests[0].reject(new Error('503'));await settle();
 assert.match(h.get('tc-qi-status').textContent,/数量与完整性未知/);assert.equal(h.get('tc-qi-read').disabled,true);assert.equal(h.requests.length,1);
}
{
 const h=harness();assert.equal(h.c.queryItemsMetadataValid(page({transportComplete:true}),multiCommand,0),false);
 assert.equal(h.c.queryItemsMetadataValid(page({expectedItems:2,transportComplete:true}),multiCommand,0),true);
 assert.equal(h.c.queryItemsMetadataValid(page({target:'other'}),multiCommand,0),false);
 assert.equal(h.c.queryItemsMetadataValid(page({items:[{...page().items[0],body:{groupName:'unexpected-private'}}]}),multiCommand,0),false);
}
console.log('PASS 508 production multi-result metadata/pagination/body consumers, no name dedup, no complete-list inference, no automatic retry');
