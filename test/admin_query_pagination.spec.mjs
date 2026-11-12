// Actual page validator against the delivered admin source. No browser/backend.
// W6 finding regression: prototype-chain keys must not pass the queryPagination
// stop-reason enum check (停止读取≠完整名单; invalid claims never render).
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import vm from 'node:vm';
const source=readFileSync(new URL('../admin/index.html',import.meta.url),'utf8').replace(/\r\n/g,'\n');
const c={};vm.createContext(c);
vm.runInContext(source.match(/var QUERY_PAGINATION_REASONS = \{[\s\S]*?\n\};/)[0],c);
const fn=source.match(/function validQueryPagination\(\w+\) \{[\s\S]*?\n\}/);
assert.ok(fn,'validQueryPagination missing from delivered source');
vm.runInContext(fn[0],c);
let failed=0,passed=0;
function test(name,fn){try{fn();passed++;console.log('PASS '+name)}catch(e){failed++;console.error('FAIL '+name+': '+e.message)}}

const valid={version:1,partial:true,stopReason:'NO_SCROLL_PROGRESS',observedPages:2};
for(const reason of ['NOT_REACHED','EMPTY_REGION','SCROLL_REJECTED','NO_SCROLL_PROGRESS','REPEATED_PAGE','PAGE_BUDGET_EXHAUSTED'])
  test('frozen reason accepted '+reason,()=>assert.deepEqual(c.validQueryPagination({...valid,stopReason:reason}),{...valid,stopReason:reason}));
// W6 finding: inherited Object.prototype keys are not enum members.
for(const key of ['constructor','toString','valueOf','hasOwnProperty','isPrototypeOf','propertyIsEnumerable','toLocaleString','__defineGetter__','__proto__'])
  test('prototype-chain key rejected '+key,()=>assert.equal(c.validQueryPagination({...valid,stopReason:key}),null));
for(const patch of [{version:2},{partial:false},{partial:'true'},{observedPages:-1},{observedPages:10001},{observedPages:1.5},{observedPages:'2'},{stopReason:123}])
  test('invalid shape rejected '+JSON.stringify(patch),()=>assert.equal(c.validQueryPagination({...valid,...patch}),null));
for(const bad of [null,undefined,'x',[],0])
  test('non-object rejected '+String(bad),()=>assert.equal(c.validQueryPagination(bad),null));
test('missing stop reason rejected',()=>assert.equal(c.validQueryPagination({version:1,partial:true,observedPages:1}),null));
// Source-level guard: the delivered validator must use the own-property check.
test('delivered source uses hasOwnProperty enum check',()=>{
  assert.match(fn[0],/hasOwnProperty\.call\(QUERY_PAGINATION_REASONS/);
  assert.doesNotMatch(fn[0].replace(/\/\/[^\n]*/g,''),/QUERY_PAGINATION_REASONS\[\w+\.stopReason\]/);
});
console.log(JSON.stringify({passed,failed}));process.exitCode=failed?1:0;
