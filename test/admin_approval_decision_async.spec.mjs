import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';
const html=fs.readFileSync(new URL('../admin/index.html',import.meta.url),'utf8');
const start=html.indexOf('function renderApprovals()');
const source=html.slice(start,html.indexOf('/* ============ 任务工作区 · 定时任务',start));
const settle=async()=>{for(let i=0;i<6;i++)await new Promise(r=>setImmediate(r));};
function harness(){
 const nodes=new Map(),requests=[],messages=[];
 const $=id=>{if(!nodes.has(id))nodes.set(id,{value:id==='ap-status'?'pending':'',checked:true,innerHTML:'',textContent:'',addEventListener(){}});return nodes.get(id);};
 const c={$ ,AUTH_REVISION:0,APPROVER_REVISION:0,AP_DECISIONS:Object.create(null),AP_CACHE:[],AP_SEL:'',approverToken:'synthetic',APPROVER_KEY:'a',APPROVER_TOKEN_KEY:'b',CAT:{ok:false,riskLegend:{}},localStorage:{getItem:()=>'',setItem(){},removeItem(){}},loadCatalog:()=>Promise.resolve(),setState(){},clearStale(id){$(id).innerHTML='';},setStaleKeep(id,why){$(id).innerHTML=String(why||'stale');},forEach(){},banner:m=>messages.push(m),okmsg:m=>messages.push(m),errName:()=>'',api:(method,path,body,tok,current)=>new Promise((resolve,reject)=>requests.push({method,path,body,resolve,reject,current}))};
 for(const n of ['wsTabs','pageHead','esc','vsteps','fmtMs','shortId','shortIdPlain','typeCell','riskPill','ico'])c[n]=v=>String(v??'');
 vm.createContext(c);vm.runInContext(source,c);c.renderApprovals();return {c,$,nodes,requests,messages};
}
const row=(status='pending')=>({approvalId:'test-approval',status,type:203,target:'synthetic',actor:'synthetic',riskClass:'L2'});
{
 const h=harness();await settle();h.$('ap-status').value='approved';h.$('ap-status').onchange();await settle();
 h.requests[1].resolve({approvals:[row('approved')]});await settle();h.requests[0].resolve({approvals:[row()]});await settle();
 assert.equal(h.c.AP_CACHE[0].status,'approved');console.log('PASS stale filter response ignored');
}
for(const kind of ['auth','view']){
 const h=harness();await settle();if(kind==='auth')h.c.AUTH_REVISION++;else h.nodes.set('approvals-body',{});
 h.requests[0].resolve({approvals:[row()]});await settle();assert.equal(h.c.AP_CACHE.length,0);console.log('PASS stale '+kind+' read ignored');
}
for(const failure of ['timeout','network','409']){
 const h=harness();await settle();h.requests[0].resolve({approvals:[row()]});await settle();h.$('ap-ok').onclick();
 const post=h.requests.find(r=>r.method==='POST');assert.ok(post);post.reject(failure==='409'?{status:409}:new Error(failure));await settle();
 h.$('ap-ok').onclick();assert.equal(h.requests.filter(r=>r.method==='POST').length,1);assert.equal(h.c.AP_DECISIONS['test-approval'],'unknown');assert.ok(h.messages.some(m=>m.includes('结果待确认')));
 if(failure==='409')assert.equal(h.requests.filter(r=>r.method==='GET').length,2);
 h.$('refresh-approvals').onclick();await settle();h.requests.at(-1).resolve({approvals:[row()]});await settle();assert.equal(h.$('ap-ok').disabled,true,'pending read does not erase unknown outcome');
 h.$('ap-status').value='approved';h.$('ap-status').onchange();await settle();h.requests.at(-1).resolve({approvals:[row('approved')]});await settle();assert.equal(h.c.AP_DECISIONS['test-approval'],undefined);console.log('PASS '+failure+' no resubmit; terminal read reconciles');
}
{
 const h=harness();await settle();h.requests[0].resolve({approvals:[row()]});await settle();h.$('ap-ok').onclick();h.$('clear-approver-token').onclick();const count=h.messages.length;
 h.requests[1].resolve({approver:'synthetic'});await settle();assert.equal(h.messages.length,count);assert.equal(h.requests.length,2);assert.equal(h.c.AP_DECISIONS['test-approval'],'unknown');console.log('PASS old approver reply cannot claim current success');
}

for(const reply of [{}, {approvalId:'other',status:'approved'}, {approvalId:'test-approval',status:'rejected'}]){
 const h=harness();await settle();h.requests[0].resolve({approvals:[row()]});await settle();h.$('ap-ok').onclick();h.requests[1].resolve(reply);await settle();assert.ok(!h.messages.some(m=>m.includes('决议完成')));assert.equal(h.c.AP_DECISIONS['test-approval'],'unknown');
}
console.log('PASS malformed or mismatched success never claims decision completion');
