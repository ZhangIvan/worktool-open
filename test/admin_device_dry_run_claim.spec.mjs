// Actual page functions and synthetic DOM only. No real browser, network or device.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import vm from 'node:vm';
const source=readFileSync(new URL('../admin/index.html',import.meta.url),'utf8').replace(/\r\n/g,'\n');
const start=source.indexOf('var STATE_TONE =');
const end=source.indexOf('// 分级漂移表',start);
assert.ok(start>=0&&end>start);
const c={stName:x=>x};vm.createContext(c);vm.runInContext(source.slice(start,end),c);
vm.runInContext(source.match(/var FIELD_DRIFT_TYPES = \{[\s\S]*?\n\};/)[0],c);
let failed=0,passed=0;
function test(name,fn){try{fn();passed++;console.log('PASS '+name)}catch(e){failed++;console.error('FAIL '+name+': '+e.message)}}
const cmd={commandId:'synthetic-preview',type:203,state:'succeeded',dryRun:false};
const base={type:'exec_result',commandId:cmd.commandId,commandType:203,errorCode:0,failList:null,finalState:'succeeded',dryRun:false};
const conclusion=p=>c.stateConclusion(cmd,[{kind:'exec_result',payload:p}]);
test('device preview is a declaration',()=>{const x=conclusion({...base,deviceDryRun:true});assert.equal(x.title,'设备报告干跑');assert.match(x.detail,/声明/);assert.match(x.detail,/送达/);assert.doesNotMatch(x.detail,/已证实|未发送消息|零副作用/)});
for(const flag of [true,false,null,'true',1])test('preview presence denies local '+String(flag),()=>{const p={...base,deviceDryRun:flag,executionEvidence:'LOCAL_SENT',recipientDelivery:'UNKNOWN'};assert.equal(c.hasLocalSendEvidence(cmd,p),false);assert.notEqual(conclusion(p).title,'本机发送已确认')});
for(const flag of [false,null,'true',1])test('nonboolean true is not a declaration '+String(flag),()=>assert.notEqual(conclusion({...base,deviceDryRun:flag}).title,'设备报告干跑'));
for(const patch of [{commandId:'other'},{commandType:503},{type:'query_result'},{finalState:'failed'},{dryRun:true}])test('mismatched claim '+JSON.stringify(patch),()=>assert.notEqual(conclusion({...base,deviceDryRun:true,...patch}).title,'设备报告干跑'));
test('empty command identity is not a declaration',()=>assert.notEqual(c.stateConclusion({...cmd,commandId:''},[{kind:'exec_result',payload:{...base,commandId:'',deviceDryRun:true}}]).title,'设备报告干跑'));
test('legacy remains unqualified',()=>assert.equal(conclusion(base).title,'执行回执成功'));
test('legacy local remains qualified',()=>assert.equal(conclusion({...base,executionEvidence:'LOCAL_SENT',recipientDelivery:'UNKNOWN'}).title,'本机发送已确认'));
test('server dry-run remains separate',()=>assert.equal(c.stateConclusion({...cmd,dryRun:true},[]).title,'干跑完成'));
test('203 hint matches canonical fields and blocked product',()=>{assert.match(c.FIELD_DRIFT_TYPES[203],/titleList/);assert.match(c.FIELD_DRIFT_TYPES[203],/真实发送暂不可用/);assert.doesNotMatch(c.FIELD_DRIFT_TYPES[203],/端侧当前读取 targetRoom|契约统一前/)});

function actualFunction(name) {
 const begin=source.indexOf('function '+name+'(');assert.ok(begin>=0,name+' missing');
 const next=source.indexOf('\nfunction ',begin+1);
 return source.slice(begin,next<0?source.length:next);
}
const els={};
c.$=id=>els[id]||(els[id]={innerHTML:'',onclick:null});
c.CAT={byType:{}};
for(const name of ['fmtMs','shortIdPlain','stPill','typeCell','riskPill','ico'])c[name]=x=>String(x??'');
c.dpflow=()=>'';c.heroStepperNodes=()=>[];c.errLine=()=>'';
c.copyText=()=>()=>{};
c.taskDeliverySection=async()=>'';c.taskEventStreamSection=async()=>'';
for(const name of ['esc','prettyJSON','taskOutboxKindLabel','taskCallbackStatusText','renderTaskCurrentBody'])vm.runInContext(actualFunction(name),c);
// P2 query-result note dependency: load the real validator (not a stub) so the
// DOM test exercises the delivered admission path for queryPagination claims.
vm.runInContext(source.match(/var QUERY_PAGINATION_REASONS = \{[\s\S]*?\n\};/)[0],c);
vm.runInContext(actualFunction('validQueryPagination'),c);
test('actual task DOM states source and escapes payload',()=>{
 const p={...base,deviceDryRun:true,executionEvidence:'LOCAL_SENT',recipientDelivery:'UNKNOWN',private:'<img src=x onerror=bad()>'};
 c.renderTaskCurrentBody({command:cmd,events:[],results:[{kind:'exec_result',payload:p,status:'pending',attempts:0}]});
 const html=els['tc-body'].innerHTML;
 assert.match(html,/设备报告干跑/);assert.match(html,/客户端声明/);assert.match(html,/服务端干跑/);
 assert.doesNotMatch(html,/设备报告本机发送已确认|<img src=x|已证实零副作用/);
 assert.match(html,/&lt;img/);
});
test('valid queryPagination renders the partial note, prototype keys do not',()=>{
 c.renderTaskCurrentBody({command:{...cmd,type:502},events:[],results:[{kind:'exec_result',payload:{...base,commandType:502,queryPagination:{version:1,partial:true,stopReason:'NO_SCROLL_PROGRESS',observedPages:2}},status:'pending',attempts:0}]});
 assert.match(els['tc-body'].innerHTML,/分页名单读取：partial/);assert.match(els['tc-body'].innerHTML,/停止读取不等于完整名单/);
 c.renderTaskCurrentBody({command:{...cmd,type:502},events:[],results:[{kind:'exec_result',payload:{...base,commandType:502,queryPagination:{version:1,partial:true,stopReason:'constructor',observedPages:2}},status:'pending',attempts:0}]});
 assert.doesNotMatch(els['tc-body'].innerHTML,/分页名单读取：partial/);
});

console.log(JSON.stringify({passed,failed}));process.exitCode=failed?1:0;
