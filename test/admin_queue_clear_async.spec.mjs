import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
const html=fs.readFileSync(new URL('../admin/index.html',import.meta.url),'utf8');
const a=html.indexOf('function installQueueClearAction('),b=html.indexOf('\nfunction renderQueue()',a);
assert.ok(a>=0);assert.match(html.slice(b),/installQueueClearAction\(load\)/);
const tick=async()=>{for(let i=0;i<5;i++)await new Promise(r=>setImmediate(r));};
function harness(){
 const button={disabled:false},input={value:'synthetic-target',addEventListener(k,f){this[k]=f;}},nodes={'q-clear':button,'q-clear-target':input};
 const requests=[],modals=[],messages=[];let reads=0;
 const c={AUTH_REVISION:0,location:{hash:'#/tasks-queue'},Q_STALE:false,QUEUE_CLEAR_ATTEMPTS:Object.create(null),$:id=>nodes[id],esc:String,banner:m=>messages.push(m),okmsg:m=>messages.push(m),confirmBox:(t,b,l,f)=>modals.push(f),api:(method,url,body,tok,current)=>new Promise((resolve,reject)=>requests.push({method,url,current,resolve,reject}))};
 vm.createContext(c);vm.runInContext(html.slice(a,b),c);c.installQueueClearAction(()=>reads++);return{c,button,input,nodes,requests,modals,messages,reads:()=>reads};
}
for(const mutation of ['auth','view','route','target','aba','stale']){
 const h=harness();h.button.onclick();
 if(mutation==='auth')h.c.AUTH_REVISION++;
 if(mutation==='view')h.nodes['q-clear']={};
 if(mutation==='route')h.c.location.hash='#/devices';
 if(mutation==='target')h.input.value='other';
 if(mutation==='aba'){h.input.value='other';h.input.input();h.input.value='synthetic-target';h.input.input();}
 if(mutation==='stale')h.c.Q_STALE=true;
 h.modals[0]();assert.equal(h.requests.length,0,mutation+' old confirmation must not DELETE');
}
for(const failure of ['timeout','500','malformed']){
 const h=harness();h.button.onclick();h.modals[0]();h.modals[0]();assert.equal(h.requests.length,1);
 if(failure==='malformed')h.requests[0].resolve({});else h.requests[0].reject(failure==='500'?{status:500}:{timeout:true});await tick();
 assert.equal(h.c.QUEUE_CLEAR_ATTEMPTS['synthetic-target'],'unknown');assert.match(h.messages.at(-1),/结果待确认/);assert.equal(h.reads(),0);
 h.button.onclick();assert.equal(h.modals.length,1);assert.equal(h.requests.length,1);
}
{
 const h=harness();h.button.onclick();h.modals[0]();h.requests[0].resolve({target:'synthetic-target',cleared:0,commandIds:[]});await tick();
 assert.equal(h.reads(),1);assert.match(h.messages.at(-1),/取消 0 条/);h.modals[0]();assert.equal(h.requests.length,1);
}
{
 const h=harness();h.button.onclick();h.modals[0]();h.requests[0].reject({status:403});await tick();
 assert.equal(h.c.QUEUE_CLEAR_ATTEMPTS['synthetic-target'],undefined);h.button.onclick();assert.equal(h.modals.length,2);
}
{
 const h=harness();h.button.onclick();h.modals[0]();h.c.AUTH_REVISION++;h.requests[0].resolve({target:'synthetic-target',cleared:0,commandIds:[]});await tick();
 assert.equal(h.messages.length,0);assert.equal(h.reads(),0);
}
console.log('PASS actual queue clear handler: stale authority/target ABA, one-shot, unknown locked, 403 recovery, late response, zero-row success');

for(const reply of [{target:'other',cleared:0,commandIds:[]},{target:'synthetic-target',cleared:2,commandIds:['same','same']},{target:'synthetic-target',cleared:1,commandIds:[]}]){
 const h=harness();h.button.onclick();h.modals[0]();h.requests[0].resolve(reply);await tick();assert.equal(h.reads(),0);assert.equal(h.c.QUEUE_CLEAR_ATTEMPTS['synthetic-target'],'unknown');
}
console.log('PASS clear receipt target/count/unique command IDs exact validation');
