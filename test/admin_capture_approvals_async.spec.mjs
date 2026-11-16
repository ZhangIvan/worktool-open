// Actual approval page and API consumers with a controlled fetch transport.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import vm from 'node:vm';
const source=readFileSync(new URL('../admin/index.html',import.meta.url),'utf8');
function fn(name){const p=source.indexOf('function '+name+'(');assert.ok(p>=0);const q=source.indexOf('\nfunction ',p+1);return source.slice(p,q);}
const tick=async()=>{for(let i=0;i<5;i++)await new Promise(r=>setImmediate(r));};
const approvalPage=source.slice(source.indexOf('var CAPTURE_MODE_SINGLE ='),source.indexOf('\nfunction retainedLogBytes('));
assert.ok(approvalPage.includes('function renderCaptureApprovals('));
function harness(){
 const nodes=new Map(),requests=[],confirms=[],timers=[];let clock=1000;
 class Node{constructor(){this.value='';this.checked=false;this.textContent='';this.disabled=false;this._html='';}set innerHTML(s){this._html=s;for(const m of s.matchAll(/id=['"]([^'"]+)['"]/g))nodes.set(m[1],new Node());}get innerHTML(){return this._html;}}
 const get=id=>{if(!nodes.has(id))nodes.set(id,new Node());return nodes.get(id);};
 const c={console,Number,String,JSON,Object,Math,TextEncoder,performance:{now:()=>clock},AUTH_REVISION:1,ADMIN_AUTH_REQUEST:0,token:'fixture',window:{},ROUTE_Q:{},location:{hash:'#/capture-approvals'},$:get,wsTabs:()=>'',pageHead:()=>'',fmtMs:x=>'local:'+x,
 setTimeout(fn,delay){timers.push({fn,due:clock+delay});},
 recordAdminAuth(){},banner(){},
 confirmBox(title,body,label,accept){confirms.push({title,body,label,accept});},
 fetch(url,opt){
   let respond,reject;
   const promise=new Promise((a,b)=>{respond=a;reject=b;});
   const {method}=opt;
   const body=opt.body===undefined?undefined:JSON.parse(opt.body);
   function resolve(value,status=method==='POST'?201:200){
     respond({status,ok:status>=200&&status<300,json:()=>Promise.resolve(value)});
   }
   requests.push({method,url,body,resolve,reject});
   return promise;
 }};
 vm.createContext(c);
 vm.runInContext([fn('esc'),fn('api'),approvalPage,fn('queryRetentionState')].join('\n'),c);
 c.renderCaptureApprovals();
 return {c,get,requests,confirms,clock(v){
   clock=v;
   for (const timer of timers.splice(0)) {if(timer.due<=v)timer.fn();else timers.push(timer);}
 }};
}
const target='device-a',grant='a'.repeat(32),ref='review-a',single='single_snapshot_v1';
const context=()=>({target,enabled:true,policy:'incoming-text-snapshot-24h-v1',maxValidUntil:1800000000000+86400000,expectedOwner:{realm:'realm',incarnation:'incarnation',robotId:'robot'},expectedCallback:{id:1,version:2}});
const singleContext=()=>({...context(),supportedCaptureModes:[single]});
const row=(more={})=>({target,grantId:grant,approvalRef:'old-ref',revoked:false,approvedAt:1800000000000,validUntil:1800000000000+3600000,profileId:'profile',appVersion:'test(1)',...more});
function fields(h){for(const [id,v] of Object.entries({'ca-target':target,'ca-profile':'profile','ca-profile-hash':'b'.repeat(64),'ca-version':'test(1)','ca-title':'<private-title>','ca-ref':ref,'ca-room':'1','ca-minutes':'15'}))h.get(id).value=v;h.get('ca-visible').checked=true;h.get('ca-same').checked=true;h.get('ca-ref').oninput();}
function load(h){h.get('ca-target').value=target;h.get('ca-load').onclick();return h.requests.slice(-2);}
async function ready(h,rows=[],cfg=context()){fields(h);const r=load(h);r[0].resolve(cfg);r[1].resolve({target,items:rows});await tick();}
function preview(h){h.get('ca-preview').onclick();return h.confirms.at(-1);}
function choose(h){h.get('ca-choice').value=grant;h.get('ca-choice').onchange();}
function mode(h,value){h.get('ca-mode').value=value;h.get('ca-mode').onchange();}
function receipt({body},more={}){
 const {target,validUntil,policy,scopeKind,allowSameTitleRooms,allowVisibleSnapshots}=body;
 return {grantId:grant,target,validUntil,policy,scopeKind,allowSameTitleRooms,allowVisibleSnapshots,...more};
}
function readFor(h,cfg,items){
 const [contextRequest,listRequest]=load(h);
 contextRequest.resolve(cfg);
 listRequest.resolve({target,items});
 return tick();
}
{
 const h=harness();assert.equal(h.requests.length,0);await ready(h);assert.equal(h.get('ca-preview').disabled,false);
 for(const id of ['ca-visible','ca-same']){h.get(id).checked=false;h.get(id).onchange();assert.equal(h.get('ca-preview').disabled,true);h.get('ca-preview').onclick();assert.equal(h.confirms.length,0);h.get(id).checked=true;}
 const modal=preview(h);assert.match(modal.body,/&lt;private-title&gt;/);assert.equal(h.requests.length,2,'preview never submits');modal.accept();modal.accept();
 assert.equal(h.requests.length,3);const r=h.requests[2];assert.equal(r.method,'POST');assert.equal(r.body.target,target);assert.equal(r.body.allowSameTitleRooms,true);assert.equal(r.body.allowVisibleSnapshots,true);assert.equal(r.body.validUntil,1800000000000+900000);
 for(const id of ['ca-target','ca-profile','ca-title','ca-ref','ca-room','ca-visible','ca-same','ca-choice'])assert.equal(h.get(id).disabled,true,id+' frozen during mutation');
 r.reject(new Error('timeout'));await tick();assert.match(h.get('ca-status').textContent,/结果不明/);assert.match(h.get('ca-status').textContent,/原审批引用/);assert.equal(h.requests.length,3);assert.equal(h.get('ca-target').disabled,false);
 const req=load(h);req[0].resolve(context());req[1].resolve({target,items:[row({approvalRef:ref})]});await tick();preview(h);assert.equal(h.requests.filter(x=>x.method==='POST').length,1,'unknown original ref never resent');
 assert.doesNotMatch(h.get('ca-rows').innerHTML,/服务端记录有效/);assert.match(h.get('ca-rows').innerHTML,/未标记撤销/);
}
{
 const h=harness();fields(h);const req=load(h);h.clock(31001);req[0].resolve(context());req[1].resolve({target,items:[]});await tick();assert.equal(h.get('ca-preview').disabled,true,'30s measured from request, not receipt');preview(h);assert.equal(h.confirms.length,0);
}
{
 // G5 negative: server without the observation flag answers 503 QUERY_RETENTION_DISABLED; honest not-enabled empty state, nothing fabricated.
 const h=harness();fields(h);const req=load(h);
 for(const r of req)r.resolve({error:'QUERY_RETENTION_DISABLED'},503);
 await tick();
 assert.match(h.get('ca-status').textContent,/服务端未启用/);assert.match(h.get('ca-rows').innerHTML,/未伪造数据/);
 assert.equal(h.get('ca-preview').disabled,true);assert.equal(h.get('ca-revoke').disabled,true);assert.equal(h.requests.length,2);
 h.get('ca-preview').onclick();assert.equal(h.confirms.length,0,'no confirmation offered while disabled');
}
{
 // G5 negative: retention on but observations off -> context responds 200 enabled:false; create precheck refuses honestly.
 const h=harness();fields(h);const req=load(h);
 req[0].resolve({target,enabled:false,policy:'incoming-text-snapshot-24h-v1'});req[1].resolve({target,items:[]});await tick();
 assert.match(h.get('ca-context').textContent,/未启用/);assert.equal(h.get('ca-preview').disabled,true);
 h.get('ca-preview').onclick();assert.equal(h.confirms.length,0);
 assert.match(h.get('ca-rows').innerHTML,/暂无审批记录/);
}
for(const fence of ['target','auth','route','rerender']){
 const h=harness();fields(h);const req=load(h);
 if(fence==='target'){h.get('ca-target').value='device-b';h.get('ca-target').oninput();}if(fence==='auth')h.c.AUTH_REVISION++;if(fence==='route')h.c.location.hash='#/robots';if(fence==='rerender')h.c.renderCaptureApprovals();
 req[0].resolve(context());req[1].resolve({target,items:[row()]});await tick();assert.equal(h.get('ca-rows').innerHTML,'',fence+' stale response blocked');
}
for(const fence of ['target','auth','route','fields','expiry','context','rerender']){
 const h=harness();await ready(h);const modal=preview(h);
 if(fence==='target'){h.get('ca-target').value='device-b';h.get('ca-target').oninput();}if(fence==='auth')h.c.AUTH_REVISION++;if(fence==='route')h.c.location.hash='#/robots';if(fence==='fields')h.get('ca-title').value='changed';if(fence==='expiry')h.clock(31001);if(fence==='context')h.get('ca-load').onclick();if(fence==='rerender')h.c.renderCaptureApprovals();
 modal.accept();assert.equal(h.requests.filter(x=>x.method==='POST').length,0,fence+' fences confirmation');
}
{
 const h=harness();await ready(h,[row()]);choose(h);h.get('ca-revoke').onclick();const modal=h.confirms.at(-1);assert.equal(h.requests.length,2);modal.accept();modal.accept();assert.equal(h.requests.filter(x=>x.method==='DELETE').length,1);assert.equal(h.get('ca-title').disabled,true);h.requests.at(-1).reject(new Error('network'));await tick();assert.match(h.get('ca-status').textContent,/撤销结果不明/);
 const r=load(h);r[0].resolve(context());r[1].resolve({target,items:[row()]});await tick();choose(h);h.get('ca-revoke').onclick();assert.equal(h.requests.filter(x=>x.method==='DELETE').length,1,'unknown revoke not resent');
}
for(const fence of ['target','auth','route','selection']){
 const h=harness();await ready(h,[row()]);choose(h);h.get('ca-revoke').onclick();const modal=h.confirms.at(-1);
 if(fence==='target'){h.get('ca-target').value='device-b';h.get('ca-target').oninput();}if(fence==='auth')h.c.AUTH_REVISION++;if(fence==='route')h.c.location.hash='#/robots';if(fence==='selection')h.get('ca-choice').value='';modal.accept();assert.equal(h.requests.filter(x=>x.method==='DELETE').length,0);
}
{
 const h=harness();await ready(h);preview(h).accept();const r=h.requests.at(-1);r.resolve(receipt(r));await tick();assert.match(h.get('ca-status').textContent,/审批已创建/);assert.match(h.get('ca-status').textContent,/尚未因此获得采集许可/);
 assert.ok(h.requests.every(x=>x.url.startsWith('/api/v1/admin/message-observations/grants')),'no capture activation, binding, task or body read');
}

{
 const h=harness();
 assert.equal(h.get('ca-mode').value,'continuous');
 assert.match(h.get('view').innerHTML,/id='ca-mode-single' value='single_snapshot_v1' disabled/);
 assert.equal(h.get('ca-mode-single').disabled,true);
 await ready(h,[],singleContext());
 assert.equal(h.get('ca-mode-single').disabled,false);
 assert.equal(h.get('ca-mode').value,'continuous','support never selects bounded automatically');
 assert.doesNotMatch(h.get('ca-mode-note').textContent,/1 次 HTTP/);
 const modal=preview(h);
 assert.match(modal.body,/连续采集/);
 modal.accept();
 const r=h.requests.at(-1);
 assert.equal(r.method,'POST');
 assert.equal(Object.hasOwn(r.body,'captureMode'),false,'continuous POST stays compatible');
 assert.equal(Object.hasOwn(r.body,'budgetSpent'),false);
 r.resolve(receipt(r));
 await tick();
 assert.match(h.get('ca-status').textContent,/审批已创建/);
}
for(const cfg of [context(),{...context(),supportedCaptureModes:single},{...context(),supportedCaptureModes:['single_snapshot_v2']}]){
 const h=harness();
 await ready(h,[],cfg);
 assert.equal(h.get('ca-mode-single').disabled,true);
 assert.equal(h.get('ca-mode').value,'continuous');
 mode(h,single);
 assert.equal(h.get('ca-mode').value,'','an unavailable selection requires another explicit choice');
 assert.equal(h.get('ca-preview').disabled,true);
 preview(h);
 assert.equal(h.confirms.length,0);
 assert.equal(h.requests.length,2);
 mode(h,'continuous');
 assert.equal(h.get('ca-preview').disabled,false,'continuous remains available on old servers');
}
for(const fence of ['changed','changed back','expiry','target','refresh','old context','auth']){
 const h=harness();
 await ready(h,[],singleContext());
 mode(h,single);
 const modal=preview(h);
 if(fence==='changed'||fence==='changed back')mode(h,'continuous');
 if(fence==='changed back')mode(h,single);
 if(fence==='expiry')h.clock(31001);
 if(fence==='target'){h.get('ca-target').value='device-b';h.get('ca-target').oninput();}
 if(fence==='refresh')await readFor(h,singleContext(),[]);
 if(fence==='old context')await readFor(h,context(),[]);
 if(fence==='auth')h.c.AUTH_REVISION++;
 modal.accept();
 modal.accept();
 assert.equal(h.requests.filter(x=>x.method==='POST').length,0,fence+' invalidates the preview');
 if(['expiry','target','refresh','old context'].includes(fence)){
   assert.equal(h.get('ca-mode').value,'',fence+' clears the selection without falling back');
   assert.equal(h.get('ca-preview').disabled,true);
 }
}
{
 const h=harness();
 await ready(h,[],singleContext());
 mode(h,single);
 const modal=preview(h);
 assert.match(modal.body,/一次有界可见快照/);
 assert.match(modal.body,/旧内容或多条入向消息/);
 assert.match(modal.body,/失败或结果未知也耗本机次数/);
 assert.match(modal.body,/最多接纳 1 条观察，最多发起 1 次 HTTP 回调尝试，不自动补投/);
 assert.match(h.get('ca-mode-note').textContent,/不自动补投/);
 assert.equal(h.requests.length,2);
 modal.accept();
 modal.accept();
 assert.equal(h.requests.length,3);
 const r=h.requests[2];
 assert.equal(r.method,'POST');
 assert.equal(r.body.captureMode,single);
 assert.equal(Object.hasOwn(r.body,'budgetSpent'),false);
 assert.equal(h.get('ca-mode').disabled,true);
 r.resolve(receipt(r,{captureMode:single,budgetSpent:false}));
 await tick();
 assert.match(h.get('ca-status').textContent,/审批已创建/);
 assert.match(h.get('ca-status').textContent,/手机尚未因此获得采集许可/);
 assert.equal(h.get('ca-mode').value,'');
 assert.ok(h.requests.every(x=>/^\/api\/v1\/admin\/message-observations\/grants(?:\/context)?(?:\?|$)/.test(x.url)));
}
for(const [fields,status] of [
 [{},201],
 [{captureMode:single},201],
 [{budgetSpent:false},201],
 [{captureMode:'single_snapshot_v2',budgetSpent:false},201],
 [{captureMode:single,budgetSpent:0},201],
 [{captureMode:single,budgetSpent:true},201],
 [{captureMode:single,budgetSpent:false},200]
]){
 const h=harness();
 await ready(h,[],singleContext());
 mode(h,single);
 preview(h).accept();
 const r=h.requests.at(-1);
 r.resolve(receipt(r,fields),status);
 await tick();
 assert.match(h.get('ca-status').textContent,/结果不明/);
 assert.doesNotMatch(h.get('ca-status').textContent,/审批已创建/);
 assert.equal(h.requests.filter(x=>x.method==='POST').length,1);
 await readFor(h,singleContext(),[]);
 mode(h,single);
 assert.equal(h.get('ca-preview').disabled,true,'original ref stays blocked after unknown even with an empty list');
 preview(h);
 assert.equal(h.confirms.length,1);
 assert.equal(h.requests.filter(x=>x.method==='POST').length,1);
}
{
 const h=harness();
 await ready(h,[],singleContext());
 preview(h).accept();
 const r=h.requests.at(-1);
 r.resolve(receipt(r,{captureMode:single,budgetSpent:false}));
 await tick();
 assert.match(h.get('ca-status').textContent,/结果不明/,'bounded metadata cannot confirm a continuous request');
}
{
 const h=harness();
 const spent=row({captureMode:single,budgetSpent:true,bodyExpires:1800000000000});
 const unused=row({grantId:'b'.repeat(32),approvalRef:'unused',captureMode:single,budgetSpent:false});
 const continuous=row({grantId:'c'.repeat(32),approvalRef:'continuous'});
 await ready(h,[spent,unused,continuous],singleContext());
 const table=h.get('ca-rows').innerHTML;
 assert.match(table,/<td>一次有界可见快照<\/td><td>已耗尽（已接纳 1 条观察）<\/td><td>记录未标记撤销/);
 assert.match(table,/<td>一次有界可见快照<\/td><td>尚未接纳观察<\/td>/);
 assert.match(table,/<td>连续采集<\/td><td>—<\/td>/);
 assert.match(table,/手机本机尝试与 HTTP 回调状态分别核对/);
 assert.equal(h.c.queryRetentionState('delivery_unknown'),'投递结果未知，未确认 HTTP 接纳');
 assert.doesNotMatch(table,/bodyExpires|正文|仍可采集|HTTP 已送达/);
 choose(h);
 assert.equal(h.get('ca-revoke').disabled,false,'a spent budget can still be revoked');
 h.get('ca-revoke').onclick();
 h.confirms.at(-1).accept();
 const r=h.requests.at(-1);
 assert.equal(r.method,'DELETE');
 r.resolve({grantId:grant,revoked:true});
 await tick();
 assert.match(h.get('ca-status').textContent,/服务端撤销已确认/);
 assert.match(h.get('ca-rows').innerHTML,/已耗尽（已接纳 1 条观察）<\/td><td>已撤销\/失效/);
}
{
 const h=harness();
 const spent=row({captureMode:single,budgetSpent:true});
 await ready(h,[spent],singleContext());
 choose(h);
 h.get('ca-revoke').onclick();
 h.confirms.at(-1).accept();
 h.requests.at(-1).reject(new Error('timeout'));
 await tick();
 assert.match(h.get('ca-status').textContent,/撤销结果不明/);
 await readFor(h,singleContext(),[spent]);
 assert.match(h.get('ca-rows').innerHTML,/已耗尽（已接纳 1 条观察）<\/td><td>撤销结果不明/);
 choose(h);
 assert.equal(h.get('ca-revoke').disabled,true);
 assert.equal(h.requests.filter(x=>x.method==='DELETE').length,1);
 await readFor(h,singleContext(),[{...spent,revoked:true}]);
 assert.match(h.get('ca-rows').innerHTML,/已耗尽（已接纳 1 条观察）<\/td><td>已撤销\/失效/);
}
for(const metadata of [
 {captureMode:single},
 {budgetSpent:false},
 {captureMode:single,budgetSpent:'false'},
 {captureMode:null,budgetSpent:null},
 {captureMode:'single_snapshot_v2',budgetSpent:true},
 {captureMode:single,budgetSpent:true,body:'private body'}
]){
 const h=harness();
 await ready(h,[row(metadata)],singleContext());
 assert.match(h.get('ca-status').textContent,/状态未知/);
 assert.doesNotMatch(h.get('ca-rows').innerHTML,/已耗尽|连续采集|private body/);
 assert.equal(h.get('ca-preview').disabled,true);
 assert.equal(h.get('ca-revoke').disabled,true);
}
console.log('PASS actual capture approvals: legacy and bounded selection, request and receipt fences, independent observation and revoke states, unknown lookup, no device/task side effects');
