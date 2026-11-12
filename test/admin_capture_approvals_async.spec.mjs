// Actual render/approval consumers with controlled asynchronous transport; no live acceptance.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import vm from 'node:vm';
const source=readFileSync(new URL('../admin/index.html',import.meta.url),'utf8');
function fn(name){const p=source.indexOf('function '+name+'(');assert.ok(p>=0);const q=source.indexOf('\nfunction ',p+1);return source.slice(p,q);}
const tick=async()=>{for(let i=0;i<5;i++)await new Promise(r=>setImmediate(r));};
function harness(){
 const nodes=new Map(),requests=[],confirms=[];let clock=1000;
 class Node{constructor(){this.value='';this.checked=false;this.textContent='';this.disabled=false;this._html='';}set innerHTML(s){this._html=s;for(const m of s.matchAll(/id=['"]([^'"]+)['"]/g))nodes.set(m[1],new Node());}get innerHTML(){return this._html;}}
 const get=id=>{if(!nodes.has(id))nodes.set(id,new Node());return nodes.get(id);};
 const c={console,Number,String,JSON,Object,Math,TextEncoder,performance:{now:()=>clock},AUTH_REVISION:1,ROUTE_Q:{},location:{hash:'#/capture-approvals'},$:get,wsTabs:()=>'',pageHead:()=>'',fmtMs:x=>'local:'+x,
 confirmBox(title,body,label,accept){confirms.push({title,body,label,accept});},
 api(method,url,body,tok,current){let resolve,reject;const promise=new Promise((a,b)=>{resolve=a;reject=b;});requests.push({method,url,body,current,resolve,reject});return promise;}};
 vm.createContext(c);vm.runInContext(['esc','captureApprovalPayload','renderCaptureApprovals'].map(fn).join('\n'),c);c.renderCaptureApprovals();return{c,get,requests,confirms,clock:v=>clock=v};
}
const target='device-a',grant='a'.repeat(32),ref='review-a';
const context=()=>({target,enabled:true,policy:'incoming-text-snapshot-24h-v1',maxValidUntil:1800000000000+86400000,expectedOwner:{realm:'realm',incarnation:'incarnation',robotId:'robot'},expectedCallback:{id:1,version:2}});
const row=(more={})=>({target,grantId:grant,approvalRef:'old-ref',revoked:false,approvedAt:1800000000000,validUntil:1800000000000+3600000,profileId:'profile',appVersion:'test(1)',...more});
function fields(h){for(const [id,v] of Object.entries({'ca-target':target,'ca-profile':'profile','ca-profile-hash':'b'.repeat(64),'ca-version':'test(1)','ca-title':'<private-title>','ca-ref':ref,'ca-room':'1','ca-minutes':'15'}))h.get(id).value=v;h.get('ca-visible').checked=true;h.get('ca-same').checked=true;h.get('ca-ref').oninput();}
function load(h){h.get('ca-target').value=target;h.get('ca-load').onclick();return h.requests.slice(-2);}
async function ready(h,rows=[]){fields(h);const r=load(h);r[0].resolve(context());r[1].resolve({target,items:rows});await tick();}
function preview(h){h.get('ca-preview').onclick();return h.confirms.at(-1);}
function choose(h){h.get('ca-choice').value=grant;h.get('ca-choice').onchange();}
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
 const gone=()=>Object.assign(new Error('503'),{status:503,serverCode:'QUERY_RETENTION_DISABLED'});
 req[0].reject(gone());req[1].reject(gone());await tick();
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
 const h=harness();await ready(h);preview(h).accept();const r=h.requests.at(-1);r.resolve({...r.body,grantId:grant});await tick();assert.match(h.get('ca-status').textContent,/审批已创建/);assert.match(h.get('ca-status').textContent,/尚未因此获得采集许可/);
 assert.ok(h.requests.every(x=>x.url.startsWith('/api/v1/admin/message-observations/grants')),'no capture activation, binding, task or body read');
}
console.log('PASS actual capture approvals: explicit dual consent/modal, request-age deadline, stale fences, single mutation, unknown lookup, no device/task side effects');
