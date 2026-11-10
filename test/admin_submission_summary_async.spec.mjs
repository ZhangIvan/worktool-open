// Actual submission/updateGate consumers with deferred synthetic transport.
// No browser layout, live device or business acceptance claim.
import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
const html=fs.readFileSync(new URL('../admin/index.html',import.meta.url),'utf8');
function source(name){const start=html.indexOf('function '+name+'(');assert.ok(start>=0);return html.slice(start,html.indexOf('\nfunction ',start+1));}
const settle=async()=>{for(let i=0;i<8;i++)await new Promise(r=>setImmediate(r));};
function harness(){
 const nodes=new Map();for(const id of ['send-go','send-dryrun','send-confirm','send-gate','send-notewarn','send-result','send-summary','send-actor'])nodes.set(id,{innerHTML:'',value:'',checked:true});
 const requests=[], messages=[];let rotations=0;
 const ctx={CAT:{byType:{}},WIZ:{deviceId:'synthetic-lab',type:502,submitting:false,submitOutcome:'',devicesStale:false,manual:false},
  $:id=>nodes.get(id),ico:()=>'',esc:String,currentEntry:()=>({type:502,name:'query',risk:'L0'}),currentPayload:()=>({v:{type:502}}),currentDevice:()=>({online:true,status:'active'}),missingRequired:()=>[],TYPED_FORMS:{},wizardGate:()=>({blocked:false,reasons:[]}),markSteps:()=>{},riskPill:()=>'',objCount:()=>0,
  buildBody:()=>({target:'synthetic-lab',type:502,idempotencyKey:'same-key'}),idemKey:()=> 'same-key',idemDone:()=>rotations++,renderApprovalCard:()=>{},okmsg:msg=>messages.push(msg),banner:msg=>messages.push(msg),location:{hash:'#/tasks-send'},
  api:(method,path,body)=>new Promise((resolve,reject)=>requests.push({method,path,body,resolve,reject})),
 };
 vm.createContext(ctx);for(const name of ['queryBindingReason','commandUnavailableReason','submitRouteDecision','submissionSummaryNote','updateGate','doSubmit','submitWithApproval'])vm.runInContext(source(name),ctx);
 return {ctx,nodes,requests,messages,rotations:()=>rotations};
}
for(const route of ['ordinary','approval'])for(const failure of ['timeout','network','500','unrecognized']){
 const h=harness();h.ctx.updateGate();assert.match(h.nodes.get('send-notewarn').innerHTML,/尚未提交/);
 if(route==='approval'){h.ctx.WIZ.approval={approvalId:'approval-one'};h.ctx.WIZ.lastBody={target:'synthetic-lab',type:502,payload:{type:502}};h.ctx.submitWithApproval();}else h.ctx.doSubmit();
 assert.equal(h.requests.length,1);assert.match(h.nodes.get('send-notewarn').innerHTML,/正在提交/);
 if(failure==='unrecognized')h.requests[0].resolve({});else{const e=new Error(failure);if(failure==='500')e.status=500;if(failure==='timeout')e.name='AbortError';h.requests[0].reject(e);}
 await settle();h.ctx.updateGate(); // A later draft/UI refresh must not erase uncertainty.
 const note=h.nodes.get('send-notewarn').innerHTML;
 assert.match(note,/上一次提交结果待确认/);assert.match(note,/任务中心/);assert.ok(!note.includes('尚未提交'));assert.ok(!note.includes('不会发送'));
 if(route==='approval'){assert.match(h.messages.at(-1),/结果待确认/);assert.match(h.messages.at(-1),/先到.*任务中心/);assert.ok(!h.messages.at(-1).includes('未受理执行'));}
 assert.equal(h.requests.length,1,'no automatic retry');assert.equal(h.rotations(),0,'idempotency key retained');
 console.log('PASS',route,failure,'summary remains uncertain without resend');
}
for(const reply of [{commandId:'command-one'},{approvalId:'approval-one',state:'awaiting_approval'}]){
 const h=harness();h.ctx.doSubmit();h.requests[0].resolve(reply);await settle();
 assert.ok(!h.nodes.get('send-notewarn').innerHTML.includes('尚未提交'));
 assert.equal(h.ctx.WIZ.submitOutcome,reply.commandId?'accepted':'approval');
 assert.equal(h.rotations(),1);
 h.ctx.WIZ.deviceId='new-draft-device';h.ctx.WIZ.type=503;h.ctx.updateGate();
 const note=h.nodes.get('send-notewarn').innerHTML;
 assert.match(note,/上一次提交/);assert.match(note,/当前编辑不代表再次提交/);
 assert.equal(h.requests.length,1,'editing a new draft never submits it');
}
console.log('PASS submission summary actual async consumers');

// Exercise the actual updateGate producer, not just wizardGate with a hand-made numeric type.
for (const type of [215,216,217,231,232,241,242,239,508,514]) {
 const h=harness();
 for(const name of ['queryBindingReason','commandUnavailableReason','wizardGate','buildBody'])vm.runInContext(source(name),h.ctx);
 h.ctx.WIZ.type=type;h.ctx.currentEntry=()=>({type,name:'synthetic',risk:'L0'});h.ctx.currentPayload=()=>({v:{type}});
 h.ctx.updateGate();assert.equal(h.nodes.get('send-go').disabled,true);assert.equal(h.nodes.get('send-dryrun').disabled,true);
 assert.match(h.nodes.get('send-gate').innerHTML,/不可用/);
 assert.equal(h.ctx.buildBody(false),null);assert.equal(h.ctx.buildBody(true),null);
 assert.equal(h.requests.length,0);
}
{
 const h=harness();for(const name of ['queryBindingReason','commandUnavailableReason','wizardGate'])vm.runInContext(source(name),h.ctx);
 h.ctx.currentDevice=()=>({deviceId:'synthetic-lab',robotId:'synthetic-robot',online:true,status:'active'});h.ctx.WIZ.type=239;h.ctx.currentEntry=()=>({type:239,name:'synthetic',risk:'L0',runtimeAvailable:true});
 h.ctx.updateGate();assert.equal(h.nodes.get('send-go').disabled,false,'explicit runtime capability clears only the availability gate');
}
console.log('PASS unavailable commands and opt-in239 through actual updateGate/buildBody; no requests');

for (const type of [215,216,217,231,232,241,242,239,508,514]) {
 const h=harness();h.ctx.WIZ.approval={approvalId:'old-approval'};h.ctx.WIZ.lastBody={target:'synthetic-lab',type,payload:{type}};
 h.ctx.submitWithApproval();assert.equal(h.requests.length,0,'approval path respects unavailable type '+type);
 assert.match(h.messages.at(-1),/不可用/);
}
{
 const h=harness();h.ctx.WIZ.approval={approvalId:'approval-one'};h.ctx.WIZ.lastBody={target:'synthetic-lab',type:502,payload:{type:502}};
 h.ctx.submitWithApproval();h.ctx.submitWithApproval();assert.equal(h.requests.length,1,'approval double-click is single flight');
}
console.log('PASS actual approved submission respects unavailable capability and single-flight');

for(const type of [239,508,514]) {
 const h=harness();for(const name of ['queryBindingReason','commandUnavailableReason','wizardGate','buildBody'])vm.runInContext(source(name),h.ctx);
 h.ctx.WIZ.type=type;h.ctx.currentEntry=()=>({type,name:'synthetic',risk:'L0',runtimeAvailable:true});h.ctx.currentPayload=()=>({v:{type}});
 h.ctx.CAT.byType[type]=h.ctx.currentEntry();h.ctx.WIZ.approval={approvalId:'old'};h.ctx.WIZ.lastBody={target:'synthetic-lab',type,payload:{type}};
 h.ctx.updateGate();assert.equal(h.nodes.get('send-go').disabled,true);assert.match(h.nodes.get('send-gate').innerHTML,/不会自动绑定/);
 assert.equal(h.ctx.buildBody(false),null);h.ctx.submitWithApproval();assert.equal(h.requests.length,0);
 // Approval must use the original target, not a newly selected bound draft device.
 h.ctx.WIZ.devices=[{deviceId:'different',robotId:'bound'}];h.ctx.submitWithApproval();assert.equal(h.requests.length,0);
}
console.log('PASS trusted binding readiness on actual query creation/approval; no automatic binding or request');
