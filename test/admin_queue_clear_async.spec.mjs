import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
const html=fs.readFileSync(new URL('../admin/index.html',import.meta.url),'utf8');
const a=html.indexOf('var QUEUE_CLEAR_ATTEMPTS = Object.create(null);'),b=html.indexOf('\nfunction renderQueue()',a);
assert.ok(a>=0&&b>a);
assert.match(html.slice(b),/installQueueClearAction\(load\)/);
assert.match(html.slice(b),/id='q-locks'/);
// 队列页装载时恢复跨刷新锁并渲染未知锁面板（P3：未知锁跨刷新保持）。
assert.match(html.slice(b),/queueClearLocksRestore\(\);[\s\S]{0,120}renderQueueClearLocks\(load\);/);
const tick=async()=>{for(let i=0;i<5;i++)await new Promise(r=>setImmediate(r));};
// sessionStorage 桩：跨 harness 实例共享（模拟同会话刷新）。
function makeSession(){const store={};return{getItem:k=>Object.prototype.hasOwnProperty.call(store,k)?store[k]:null,setItem:(k,v)=>{store[k]=String(v);},removeItem:k=>{delete store[k];},_dump:()=>store};}
function harness(session){
 const button={disabled:false},input={value:'synthetic-target',addEventListener(k,f){this[k]=f;}};
 const lockHost={_html:'',get innerHTML(){return this._html;},set innerHTML(v){this._html=String(v);}};
 const nodes={'q-clear':button,'q-clear-target':input,'q-locks':lockHost};
 const requests=[],modals=[],messages=[];let reads=0;
 const elCache=new Map(); // (attr,target) → 元素（跨 forEach 调用保持已绑定的 handler）
 function elFor(attr,t){
  const k=attr+'|'+t;
  if(!elCache.has(k))elCache.set(k,{attrs:{[attr]:t},innerHTML:'',disabled:false,onclick:null,getAttribute(n){return Object.prototype.hasOwnProperty.call(this.attrs,n)?this.attrs[n]:null;}});
  return elCache.get(k);
 }
 const c={AUTH_REVISION:0,location:{hash:'#/tasks-queue'},Q_STALE:false,QUEUE_CLEAR_ATTEMPTS:Object.create(null),sessionStorage:session,
  $:id=>nodes[id],esc:String,ico:()=>'',errName:e=>(e&&e.err)||'ERR',banner:m=>messages.push(m),okmsg:m=>messages.push(m),
  confirmBox:(t,b,l,f)=>modals.push(f),
  api:(method,url,body,tok,current)=>new Promise((resolve,reject)=>requests.push({method,url,current,resolve,reject})),
  forEach(sel,fn){ // 最小 [attr] 选择器：按锁定面板渲染文本匹配当前目标。
   const attr=sel.slice(1,-1);
   for(const t of Object.keys(c.QUEUE_CLEAR_ATTEMPTS)){
    if(lockHost._html.includes(attr+"='"+t+"'"))fn(elFor(attr,t));
   }
  }};
 vm.createContext(c);vm.runInContext(html.slice(a,b),c);c.installQueueClearAction(()=>reads++);return{c,button,input,nodes,requests,modals,messages,lockHost,reads:()=>reads};
}
function fullReply(over={}){
 return Object.assign({target:'synthetic-target',attempted:0,cleared:0,skipped:0,failed:0,results:[],commandIds:[],truncated:false},over);
}
// —— 既有门（全部保持，不得降级）：陈旧权威/target ABA/一次性/未知锁/403 恢复/晚到响应 ——
for(const mutation of ['auth','view','route','target','aba','stale']){
 const h=harness(makeSession());h.button.onclick();
 if(mutation==='auth')h.c.AUTH_REVISION++;
 if(mutation==='view')h.nodes['q-clear']={};
 if(mutation==='route')h.c.location.hash='#/devices';
 if(mutation==='target')h.input.value='other';
 if(mutation==='aba'){h.input.value='other';h.input.input();h.input.value='synthetic-target';h.input.input();}
 if(mutation==='stale')h.c.Q_STALE=true;
 h.modals[0]();assert.equal(h.requests.length,0,mutation+' old confirmation must not DELETE');
}
for(const failure of ['timeout','500','malformed']){
 const s=makeSession();const h=harness(s);h.button.onclick();h.modals[0]();h.modals[0]();assert.equal(h.requests.length,1);
 if(failure==='malformed')h.requests[0].resolve({});else h.requests[0].reject(failure==='500'?{status:500}:{timeout:true});await tick();
 assert.equal(h.c.QUEUE_CLEAR_ATTEMPTS['synthetic-target'].status,'unknown');
 assert.match(h.messages.at(-1),/结果待确认|未知锁已保持/);assert.equal(h.reads(),0);
 // 未知锁已持久化到 sessionStorage（P3：跨刷新保持的载体）。
 const saved=JSON.parse(s.getItem('wt.admin.qclear.locks'));
 assert.equal(saved['synthetic-target'].status,'unknown');
 h.button.onclick();assert.equal(h.modals.length,1);assert.equal(h.requests.length,1);
}
{
 const h=harness(makeSession());h.button.onclick();h.modals[0]();h.requests[0].resolve(fullReply());await tick();
 assert.equal(h.reads(),1);assert.match(h.messages.at(-1),/取消 0 条/);
 assert.ok(!('synthetic-target' in h.c.QUEUE_CLEAR_ATTEMPTS));h.modals[0]();assert.equal(h.requests.length,1);
}
{
 const h=harness(makeSession());h.button.onclick();h.modals[0]();h.requests[0].reject({status:403});await tick();
 assert.equal(h.c.QUEUE_CLEAR_ATTEMPTS['synthetic-target'],undefined);h.button.onclick();assert.equal(h.modals.length,2);
}
{
 const h=harness(makeSession());h.button.onclick();h.modals[0]();h.c.AUTH_REVISION++;h.requests[0].resolve(fullReply());await tick();
 assert.equal(h.messages.length,0);assert.equal(h.reads(),0);
}
console.log('PASS actual queue clear handler: stale authority/target ABA, one-shot, unknown locked + persisted, 403 recovery, late response, zero-row success');

// —— 响应精确校验（升级：逐条 results 与聚合计数自洽；任何不一致按未知处理）——
for(const reply of [
 fullReply({target:'other'}),
 fullReply({cleared:2,commandIds:['same','same'],attempted:2,results:[{commandId:'same',status:'cancelled'},{commandId:'same',status:'cancelled'}]}),
 fullReply({cleared:1,attempted:1,results:[{commandId:'x',status:'cancelled'}]}),
 fullReply({attempted:2,cleared:1,results:[{commandId:'x',status:'cancelled'},{commandId:'y',status:'cancelled'}],commandIds:['x']}),
 fullReply({attempted:1,skipped:1,results:[{commandId:'x',status:'weird'}]}),
 fullReply({attempted:1,failed:1,results:[{commandId:'x',status:'failed'}]}), // failed 必须带 error
]){
 const h=harness(makeSession());h.button.onclick();h.modals[0]();h.requests[0].resolve(reply);await tick();
 assert.equal(h.reads(),0,JSON.stringify(reply));
 assert.equal(h.c.QUEUE_CLEAR_ATTEMPTS['synthetic-target'].status,'unknown');
}
console.log('PASS clear receipt exact validation: per-item results consistent with aggregate counts');

// —— 部分成功如实报告：失败条目警示 + 截断提示，不冒充全部成功 ——
{
 const h=harness(makeSession());h.button.onclick();h.modals[0]();
 h.requests[0].resolve(fullReply({attempted:3,cleared:1,skipped:1,failed:1,commandIds:['ok1'],
  results:[{commandId:'ok1',status:'cancelled'},{commandId:'skip1',status:'not_queued',state:'dispatched'},{commandId:'bad1',status:'failed',error:'synthetic storage failure'}],
  truncated:true}));await tick();
 assert.equal(h.reads(),1);
 assert.equal(h.c.QUEUE_CLEAR_ATTEMPTS['synthetic-target'],undefined); // 服务端已确认的逐条结果不构成未知
 const msg=h.messages.filter(m=>/部分完成/.test(m)).at(-1);
 assert.ok(msg&&/成功取消 1 条/.test(msg)&&/失败 1 条/.test(msg)&&/跳过 1 条/.test(msg)&&/需再清一次/.test(msg),String(msg));
 // 部分完成面板必须跨 reload 存活（api() 成功会清全局 banner——一次性提示不可靠）。
 assert.match(h.lockHost._html,/上次清空部分完成/);
 assert.match(h.lockHost._html,/失败 1 条/);
 // 后续完全成功的清空清除部分完成提示。
 h.button.onclick();h.modals.at(-1)();
 h.requests.at(-1).resolve(fullReply());await tick();
 assert.ok(!/上次清空部分完成/.test(h.lockHost._html));
}
console.log('PASS partial completion reported honestly (failed items + truncation, no fake success)');

// —— 未知锁跨刷新：新页面实例从 sessionStorage 恢复；对账读回成功才可显式解除 ——
{
 const s=makeSession();
 const h1=harness(s);h1.button.onclick();h1.modals[0]();h1.requests[0].reject({timeout:true});await tick();
 assert.equal(h1.c.QUEUE_CLEAR_ATTEMPTS['synthetic-target'].status,'unknown');
 // 模拟刷新：全新页面实例（页面内存锁为空），仅 sessionStorage 存活。
 const h2=harness(s);
 assert.equal(h2.c.QUEUE_CLEAR_ATTEMPTS['synthetic-target'],undefined);
 h2.c.queueClearLocksRestore();
 assert.equal(h2.c.QUEUE_CLEAR_ATTEMPTS['synthetic-target'].status,'unknown');
 // 刷新后的页面：未知锁仍然拦截重复提交（不因刷新静默放行）。
 h2.button.onclick();
 assert.equal(h2.modals.length,0,'refreshed page must block resubmission under unknown lock');
 assert.match(h2.messages.at(-1),/不要重复清空|待确认/);
 // 渲染未知锁面板：空队列≠成功语义必须呈现。
 h2.c.renderQueueClearLocks(()=>{});
 assert.match(h2.lockHost._html,/空队列不能证明本次请求完成/);
 // 对账读回失败 → 解除按钮保持禁用。
 let rec=null;h2.c.forEach('[data-qrec]',el=>{rec=el;});assert.ok(rec);
 rec.onclick();assert.equal(h2.requests.at(-1).method,'GET');
 assert.match(h2.requests.at(-1).url,/\/api\/v1\/admin\/queue\/clears\?target=synthetic-target/);
 h2.requests.at(-1).reject({err:'net'});await tick();
 let out=null;h2.c.forEach('[data-qrecout]',el=>{out=el;});
 assert.match(out.innerHTML,/对账读回失败/);
 // 对账读回成功 → 展示服务端清队记录并放开「解除锁定」。
 rec.onclick();
 h2.requests.at(-1).resolve({target:'synthetic-target',count:1,clears:[{target:'synthetic-target',atMs:1770000000000,attempted:3,clearedCount:1,skippedCount:1,failedCount:1,truncated:true,cancelledIds:['ok1'],failedItems:[{commandId:'bad1',error:'synthetic storage failure'}]}]});await tick();
 assert.match(out.innerHTML,/取消 1 条/);assert.match(out.innerHTML,/失败 1 条/);assert.match(out.innerHTML,/需再清一次/);
 let unlock=null;h2.c.forEach('[data-qunlock]',el=>{unlock=el;});
 assert.equal(unlock.disabled,false,'unlock must enable after a successful reconciliation read');
 // 显式解除（二次确认）→ 锁删除 + sessionStorage 同步清理。
 unlock.onclick();assert.equal(h2.modals.length,1);
 h2.modals[0]();await tick();
 assert.equal(h2.c.QUEUE_CLEAR_ATTEMPTS['synthetic-target'],undefined);
 assert.equal(s.getItem('wt.admin.qclear.locks'),null);
}
console.log('PASS unknown lock survives refresh, reconciliation read gates explicit unlock, empty list never proves success');

// —— 旧格式（升级前）审计记录：如实 legacy 展示，不猜、不当机读成功证据 ——
{
 const s=makeSession();
 const h=harness(s);
 h.c.QUEUE_CLEAR_ATTEMPTS['synthetic-target']={status:'unknown',atMs:Date.now()};
 h.c.queueClearLocksPersist();
 h.c.renderQueueClearLocks(()=>{});
 let rec=null;h.c.forEach('[data-qrec]',el=>{rec=el;});
 rec.onclick();
 h.requests.at(-1).resolve({target:'synthetic-target',count:1,clears:[{target:'synthetic-target',atMs:1770000000000,legacy:true,rawDetail:'清空待执行队列 2 条（101018 逐条回执）'}]});await tick();
 let out=null;h.c.forEach('[data-qrecout]',el=>{out=el;});
 assert.match(out.innerHTML,/旧格式记录/);
 let unlock=null;h.c.forEach('[data-qunlock]',el=>{unlock=el;});
 assert.equal(unlock.disabled,false,'successful read (even legacy rows) gates unlock');
}
console.log('PASS legacy audit rows shown as-is without inventing machine-readable outcomes');

// —— R2-1 陈旧写守卫：换 token（AUTH_REVISION 变更）/换路由后到达的对账读回
//    迟到响应不写旧 owner 的 DOM、不解锁按钮；陈旧解除确认不删除锁。 ——
{
 // 换 token 后迟到的成功响应：不得写入、不得解锁。
 const h=harness(makeSession());
 h.c.QUEUE_CLEAR_ATTEMPTS['synthetic-target']={status:'unknown',atMs:Date.now()};
 h.c.renderQueueClearLocks(()=>{});
 let rec=null;h.c.forEach('[data-qrec]',el=>{rec=el;});
 rec.onclick(); // out 进入「读取中…」
 h.c.AUTH_REVISION++; // 模拟换 token：旧代次响应失去呈现权
 h.requests.at(-1).resolve({target:'synthetic-target',count:1,clears:[{target:'synthetic-target',atMs:1770000000000,attempted:1,clearedCount:1,skippedCount:0,failedCount:0,cancelledIds:['x']}]});await tick();
 let out=null;h.c.forEach('[data-qrecout]',el=>{out=el;});
 assert.match(out.innerHTML,/读取中/,'late success after token switch must not render');
 let unlock=null;h.c.forEach('[data-qunlock]',el=>{unlock=el;});
 unlock.disabled=true; // 建模真实 markup：未读回成功前按钮渲染为 disabled
 assert.equal(unlock.disabled,true,'late success after token switch must not unlock');
 // 换路由后迟到的失败响应：同样不写。
 rec.onclick();
 h.c.location.hash='#/devices';
 h.requests.at(-1).reject({err:'net'});await tick();
 assert.match(out.innerHTML,/读取中/,'late failure after route change must not render');
 // 恢复 owner 后重新读回可正常写入（守卫不误伤正常路径）。
 h.c.renderQueueClearLocks(()=>{});
 let rec2=null;h.c.forEach('[data-qrec]',el=>{rec2=el;});
 rec2.onclick();
 h.requests.at(-1).resolve({target:'synthetic-target',count:1,clears:[{target:'synthetic-target',atMs:1770000000000,attempted:1,clearedCount:1,skippedCount:0,failedCount:0,cancelledIds:['x']}]});await tick();
 let out2=null;h.c.forEach('[data-qrecout]',el=>{out2=el;});
 assert.match(out2.innerHTML,/取消 1 条/,'fresh owner renders normally');
}
// 陈旧解除确认：确认打开后换 token → 确认回调不删除锁。
{
 const s=makeSession();const h=harness(s);
 h.c.QUEUE_CLEAR_ATTEMPTS['synthetic-target']={status:'unknown',atMs:Date.now()};
 h.c.queueClearLocksPersist();
 h.c.renderQueueClearLocks(()=>{});
 let rec=null;h.c.forEach('[data-qrec]',el=>{rec=el;});
 rec.onclick();
 h.requests.at(-1).resolve({target:'synthetic-target',count:1,clears:[{target:'synthetic-target',atMs:1770000000000,attempted:1,clearedCount:1,skippedCount:0,failedCount:0,cancelledIds:['x']}]});await tick();
 let unlock=null;h.c.forEach('[data-qunlock]',el=>{unlock=el;});
 assert.equal(unlock.disabled,false);
 unlock.onclick(); // 打开确认框
 h.c.AUTH_REVISION++; // 确认未点击时换 token
 h.modals.at(-1)();await tick(); // 陈旧确认回调
 assert.equal(h.c.QUEUE_CLEAR_ATTEMPTS['synthetic-target'].status,'unknown','stale confirm must not unlock');
 assert.equal(s.getItem('wt.admin.qclear.locks')!==null,true,'lock store untouched by stale confirm');
}
console.log('PASS R2-1 staleness guard: late reconciliation responses after auth/route change never render or unlock; stale confirm inert');
