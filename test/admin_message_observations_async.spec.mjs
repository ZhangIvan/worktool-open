// Actual production consumers with controlled asynchronous DOM; not live acceptance.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import vm from 'node:vm';
const source=readFileSync(new URL('../admin/index.html',import.meta.url),'utf8');
function fn(name){const p=source.indexOf('function '+name+'(');assert.ok(p>=0);const q=source.indexOf('\nfunction ',p+1);return source.slice(p,q);}
const tick=async()=>{for(let i=0;i<5;i++)await new Promise(r=>setImmediate(r));};
function harness(){
 const nodes=new Map(),requests=[],confirms=[];
 class Node{
  constructor(){this.value='';this.textContent='';this.disabled=false;this._html='';}
  set innerHTML(s){this._html=s;for(const m of s.matchAll(/id=['"]([^'"]+)['"]/g))nodes.set(m[1],new Node());}
  get innerHTML(){return this._html;}
 }
 const get=id=>{if(!nodes.has(id))nodes.set(id,new Node());return nodes.get(id);};
 const c={console,Number,String,JSON,Object,Math,AUTH_REVISION:1,ROUTE_Q:{},location:{hash:'#/obs-messages'},$:get,wsTabs:()=>'',pageHead:()=>'',fmtMs:x=>'local:'+x,prettyJSON:JSON.stringify,
  confirmBox(title,body,label,accept){confirms.push({title,body,label,accept});},
  api(method,url,body,tok,current){let resolve,reject;const promise=new Promise((a,b)=>{resolve=a;reject=b;});requests.push({method,url,body,current,resolve,reject});return promise;}};
 vm.createContext(c);vm.runInContext(['esc','queryRetentionState','messageObservationMetadataValid','renderMessageObservations'].map(fn).join('\n'),c);
 c.renderMessageObservations();return{c,get,requests,confirms};
}
const item=(eventId='event-a',more={})=>({eventId,deviceId:'device-a',observedAt:1000,receivedAt:1100,messageCount:2,dataState:'observed',deliveryState:'pending',bodyExpires:86401000,bodyAvailable:true,profileId:'test-profile',appVersion:'test(1)',...more});
const listing=(items=[item()],more={})=>({target:'device-a',enabled:true,policyState:'ready',snapshotSemantics:'visible_incoming_text_not_new_message',items,nextOffset:null,...more});
function query(h){h.get('mo-target').value='device-a';h.get('mo-load').onclick();return h.requests.at(-1);}
function select(h,event='event-a'){
 h.get('mo-choice').value=event;h.get('mo-choice').onchange();h.get('mo-body').onclick();
 const modal=h.confirms.at(-1);modal.accept();modal.accept(); // double-confirm click must still fire exactly one read
 return h.requests.at(-1);
}
{
 assert.match(source,/"obs-messages"\s*:\s*\{[^}]*renderMessageObservations/);
 const h=harness();assert.equal(h.requests.length,0,'render neither fetches private data nor enables capture');
 query(h).resolve(listing());await tick();assert.equal(h.requests.length,1,'metadata must not auto-fetch body');
 assert.match(h.get('mo-status').textContent,/不代表手机端/);
 // G5: sensitive body read requires an explicit second confirmation before any request.
 h.get('mo-choice').value='event-a';h.get('mo-choice').onchange();h.get('mo-body').onclick();
 assert.equal(h.requests.length,1,'no body request before explicit confirmation');
 const modal=h.confirms.at(-1);
 assert.match(modal.title,/敏感/);assert.match(modal.body,/个人信息/);assert.match(modal.body,/不会开启采集/);assert.match(modal.body,/UTC 存储，本地时区展示/);
 modal.accept();modal.accept();assert.equal(h.requests.length,2,'double confirmation fires a single read');
 assert.equal(h.get('mo-content').textContent,'读取正文中');
 const r=h.requests.at(-1);assert.match(r.url,/event-a\/body\?target=device-a$/);assert.equal(r.method,'GET');
 const body={type:101,titleList:['synthetic-room'],messageList:[{text:'<img src=x onerror=alert(1)>'}]};
 r.resolve({...item(),body});await tick();assert.equal(h.get('mo-content').textContent,JSON.stringify(body));assert.equal(h.get('mo-content').innerHTML,'');
}
{
 const h=harness();query(h).resolve(listing([], {enabled:false,policyState:'disabled'}));await tick();assert.match(h.get('mo-status').textContent,/未启用/);assert.equal(h.get('mo-body').disabled,true);
}
{
 // Disabled-server negative, form 1: list endpoint missing -> 404 must render the honest not-enabled empty state.
 const h=harness();query(h).reject(Object.assign(new Error('404'),{status:404}));await tick();
 assert.match(h.get('mo-status').textContent,/服务端未启用/);assert.match(h.get('mo-rows').innerHTML,/未伪造数据/);assert.equal(h.requests.length,1);assert.equal(h.get('mo-body').disabled,true);
}
{
 const h=harness();query(h).reject(Object.assign(new Error('403'),{status:403}));await tick();assert.match(h.get('mo-status').textContent,/读取被拒绝（403/);assert.doesNotMatch(h.get('mo-status').textContent,/服务端未启用/);
}
{
 const h=harness();query(h).reject(new Error('network'));await tick();assert.match(h.get('mo-status').textContent,/状态未知/);assert.equal(h.requests.length,1);
}
for(const corrupt of [listing([item('',{})]),listing([item(),item()]),listing([item('event-a',{deviceId:'other'})]),listing([item('event-a',{titleList:['private']})]),listing([], {enabled:false,policyState:'ready'}),listing([], {nextOffset:0})]){
 const h=harness();query(h).resolve(corrupt);await tick();assert.match(h.get('mo-status').textContent,/状态未知/);assert.equal(h.get('mo-body').disabled,true);
}
for(const fence of ['target','token','route','rerender']){
 const h=harness();const r=query(h);
 if(fence==='target'){h.get('mo-target').value='device-b';h.get('mo-target').oninput();}
 if(fence==='token')h.c.AUTH_REVISION++;
 if(fence==='route')h.c.location.hash='#/robots';
 if(fence==='rerender')h.c.renderMessageObservations();
 r.resolve(listing());await tick();assert.equal(h.get('mo-rows').innerHTML,'',fence+' prevents stale list');
}
for(const fence of ['target','selection','token','refresh']){
 const h=harness();query(h).resolve(listing([item(),item('event-b')]));await tick();const r=select(h);
 if(fence==='target'){h.get('mo-target').value='device-b';h.get('mo-target').oninput();}
 if(fence==='selection'){h.get('mo-choice').value='event-b';h.get('mo-choice').onchange();}
 if(fence==='token')h.c.AUTH_REVISION++;
 if(fence==='refresh')h.get('mo-load').onclick();
 r.resolve({...item(),body:{private:'stale'}});await tick();assert.doesNotMatch(h.get('mo-content').textContent,/stale/,fence+' fences body');
}
{
 // Selection changed while the confirmation modal was open: the accepted read must not fire.
 const h=harness();query(h).resolve(listing([item(),item('event-b')]));await tick();
 h.get('mo-choice').value='event-a';h.get('mo-choice').onchange();h.get('mo-body').onclick();
 h.get('mo-choice').value='event-b';h.get('mo-choice').onchange();h.confirms.at(-1).accept();
 assert.equal(h.requests.length,1,'stale confirmation never reads');assert.match(h.get('mo-content').textContent,/所选观察已变化/);
}
{
 const h=harness();query(h).resolve(listing());await tick();select(h).resolve({...item(),bodyAvailable:false,dataState:'expired'});await tick();assert.match(h.get('mo-content').textContent,/已过期/);
}
{
 const h=harness();query(h).resolve(listing());await tick();select(h).resolve({...item(),bodyAvailable:false,dataState:'revoked'});await tick();assert.match(h.get('mo-content').textContent,/正文已清除/);
}
{
 // Negative: 404 body must be distinguished from expired/cleaned/denied states.
 const h=harness();query(h).resolve(listing());await tick();select(h).reject(Object.assign(new Error('404'),{status:404}));await tick();
 assert.match(h.get('mo-content').textContent,/未找到该观察（404）/);assert.doesNotMatch(h.get('mo-content').textContent,/已过期/);assert.doesNotMatch(h.get('mo-content').textContent,/正文已清除/);
}
{
 const h=harness();query(h).resolve(listing());await tick();select(h).reject(Object.assign(new Error('403'),{status:403}));await tick();assert.match(h.get('mo-content').textContent,/读取被拒绝（403/);
}
{
 const h=harness();query(h).resolve(listing());await tick();const e=new Error('timeout');e.timeout=true;select(h).reject(e);await tick();assert.match(h.get('mo-content').textContent,/超时/);
}
{
 const h=harness();query(h).resolve(listing());await tick();select(h).resolve({...item(),deviceId:'device-b',body:{private:'wrong'}});await tick();assert.match(h.get('mo-content').textContent,/读取失败/);assert.doesNotMatch(h.get('mo-content').textContent,/wrong/);
}
{
 const h=harness();query(h).resolve(listing([item()],{nextOffset:50}));await tick();h.get('mo-next').onclick();assert.match(h.requests.at(-1).url,/offset=50&limit=50$/);h.requests.at(-1).resolve(listing([item('event-b')]));await tick();h.get('mo-prev').onclick();assert.match(h.requests.at(-1).url,/offset=0&limit=50$/);
 assert.ok(h.requests.every(x=>x.method==='GET'),'no grant/capture/binding/task side effects');
}
console.log('PASS message observations actual consumer: confirmed sensitive body read, stale fences, ownership, privacy, pagination, disabled/404/denied/unknown states');

// A confirmation belongs to one observed selection generation, not merely an eventId.
for (const change of ['target', 'selection', 'refresh']) {
 const h=harness();query(h).resolve(listing());await tick();
 h.get('mo-choice').value='event-a';h.get('mo-choice').onchange();h.get('mo-body').onclick();
 const old=h.confirms.at(-1);
 if(change==='target'){
  h.get('mo-target').value='device-b';h.get('mo-target').oninput();h.get('mo-load').onclick();
  h.requests.at(-1).resolve(listing([item('event-a',{deviceId:'device-b'})],{target:'device-b'}));await tick();
 }else if(change==='refresh'){query(h).resolve(listing());await tick();}
 else {h.get('mo-choice').value='';h.get('mo-choice').onchange();}
 h.get('mo-choice').value='event-a';h.get('mo-choice').onchange();
 const before=h.requests.length;old.accept();assert.equal(h.requests.length,before,'old confirmation must not read '+change);
}
{
 const h=harness();query(h).resolve(listing());await tick();
 h.get('mo-choice').value='event-a';h.get('mo-choice').onchange();h.get('mo-body').onclick();
 const modal=h.confirms.at(-1);modal.accept();h.requests.at(-1).resolve({...item(),body:{synthetic:true}});await tick();
 const before=h.requests.length;modal.accept();assert.equal(h.requests.length,before,'completed confirmation cannot be reused');
}
console.log('PASS body consent target/selection/list generations and one-shot completion');
