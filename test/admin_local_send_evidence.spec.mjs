// WP-6 (2026-11-17): LOCAL_SENT cross-end contract, actual page functions only.
// Both ends consume the same protocol fixture: the Android producer field shape
// (metaJson) and this management-console decision input. A rename on either
// side turns this spec red. No real browser, network or device.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import vm from 'node:vm';
const source=readFileSync(new URL('../admin/index.html',import.meta.url),'utf8').replace(/\r\n/g,'\n');
const start=source.indexOf('var STATE_TONE =');
const end=source.indexOf('// 分级漂移表',start);
assert.ok(start>=0&&end>start);
const c={stName:x=>x};vm.createContext(c);vm.runInContext(source.slice(start,end),c);
const fixture=JSON.parse(readFileSync(new URL('../protocol/fixtures/ordinary-send-result-meta.json',import.meta.url),'utf8'));
let failed=0,passed=0;
function test(name,fn){try{fn();passed++;console.log('PASS '+name)}catch(e){failed++;console.error('FAIL '+name+': '+e.message)}}
for(const kase of fixture.cases){
  const command={...kase.command,commandId:fixture.commandId};
  const receipt={...kase.receipt,commandId:fixture.commandId};
  test('shared vector '+kase.id+' evidence flag',()=>
    assert.equal(c.hasLocalSendEvidence(command,receipt),kase.expectHasLocalSendEvidence));
  test('shared vector '+kase.id+' conclusion',()=>
    assert.equal(c.stateConclusion(command,[{kind:'exec_result',payload:receipt}]).title,kase.expectConclusionTitle));
}
// The producer-side metaJson in the fixture must carry exactly the fields the
// console decision reads; if the producer shape and the sample diverge, say so.
test('metaJson local-sent shape matches receipt fields',()=>{
  const local=fixture.cases.find(k=>k.id==='local-sent');
  assert.equal(local.metaJson.executionEvidence,local.receipt.executionEvidence);
  assert.equal(local.metaJson.recipientDelivery,local.receipt.recipientDelivery);
  assert.equal(Object.hasOwn(local.metaJson,'deviceDryRun'),false);
});
test('device dry-run claim never satisfies local evidence',()=>{
  const dry=fixture.cases.find(k=>k.id==='device-dry-run-claim');
  assert.equal(Object.hasOwn(dry.receipt,'deviceDryRun'),true);
  assert.equal(dry.receipt.executionEvidence,undefined);
});
console.log(JSON.stringify({passed,failed}));process.exitCode=failed?1:0;
