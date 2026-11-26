import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import {execFileSync} from 'node:child_process';
const html=fs.readFileSync(new URL('../admin/index.html',import.meta.url),'utf8');
const tick=async()=>{for(let i=0;i<5;i++)await new Promise(r=>setImmediate(r));};
function storage(){const m={};return{getItem:k=>m[k]||null,setItem:(k,v)=>m[k]=v};}
function harness(source,shared=storage(),legacy=false){
 const nodes={};for(const id of ['tk-issue','tk-robot','tk-tenant','tk-issued','tk-state','tk-state2'])nodes[id]={value:'',innerHTML:'',disabled:false,addEventListener(k,f){this[k]=f;}};
 nodes['tk-robot'].value='synthetic-robot';
 const requests=[],messages=[];let reload=0;
 const c={AUTH_REVISION:0,location:{hash:'#/int-api'},sessionStorage:shared,$:id=>nodes[id],esc:String,banner:s=>messages.push(s),okmsg:s=>messages.push(s),tkLoad:()=>reload++,api:(method,path,body,tok,current)=>new Promise((resolve,reject)=>requests.push({method,path,body,current,resolve,reject}))};
 vm.createContext(c);
 if(legacy){const a=source.indexOf('  $("tk-issue").onclick = function () {',source.indexOf('function renderApi()'));const b=source.indexOf('  tkLoad();\n}',a);assert.ok(a>=0&&b>a);vm.runInContext(source.slice(a,b),c);}
 else {const a=source.indexOf('var TOKEN_ISSUE_ATTEMPTS ='),b=source.indexOf('function renderApi()',a);assert.ok(a>=0&&b>a);vm.runInContext(source.slice(a,b),c);c.installTokenIssueAction(()=>reload++);}
 return{c,nodes,requests,messages,reload:()=>reload};
}
const reply={robotId:'synthetic-robot',token:'synthetic-secret'};
// Historical real handler demonstrates bug, without network or real token.
// 历史真实处理器用于复现缺陷(不触网、不用真令牌)。该区段入库为夹具 test/fixtures/admin_token_issue_legacy_529d0aa.html:
// CI 的 actions/checkout 默认浅克隆(fetch-depth=1)没有历史对象,直接 git show 会让本套件
// (以及 admin-regressions job)在全新检出上必红。检出里若有该提交则顺带校验夹具与历史逐字节一致;
// 浅克隆无从校验,以入库夹具为准。
const baseline=fs.readFileSync(new URL('./fixtures/admin_token_issue_legacy_529d0aa.html',import.meta.url),'utf8');
function legacyRegion(source){const a0=source.indexOf('function renderApi()');const a=source.indexOf('  $("tk-issue").onclick = function () {',a0);const b=source.indexOf('  tkLoad();\n}',a)+'  tkLoad();\n}'.length;assert.ok(a0>=0&&a>a0&&b>a);return source.slice(a0,b);}
let hasHistory=true;try{execFileSync('git',['cat-file','-e','529d0aa^{commit}'],{stdio:'ignore'});}catch{hasHistory=false;}
if(hasHistory)assert.equal(baseline,legacyRegion(execFileSync('git',['show','529d0aa:admin/index.html'],{encoding:'utf8'})));
{const h=harness(baseline,storage(),true);h.nodes['tk-issue'].onclick();h.nodes['tk-issue'].onclick();assert.equal(h.requests.length,2);h.c.AUTH_REVISION++;h.nodes['tk-issued']={innerHTML:''};h.requests[0].resolve(reply);await tick();assert.match(h.nodes['tk-issued'].innerHTML,/synthetic-secret/);}
assert.match(html,/installTokenIssueAction\(tkLoad\)/);
{const h=harness(html);h.nodes['tk-issue'].onclick();h.nodes['tk-issue'].onclick();assert.equal(h.requests.length,1);h.requests[0].resolve(reply);await tick();assert.match(h.nodes['tk-issued'].innerHTML,/synthetic-secret/);assert.equal(h.reload(),1);h.nodes['tk-issue'].onclick();assert.equal(h.requests.length,1);}
for(const mutate of ['auth','authABA','route','view','inputABA']){
 const h=harness(html);h.nodes['tk-issue'].onclick();
 if(mutate==='auth')h.c.AUTH_REVISION++;
 if(mutate==='authABA')h.c.AUTH_REVISION+=2;
 if(mutate==='route')h.c.location.hash='#/home';
 if(mutate==='view')h.nodes['tk-issued']={innerHTML:''};
 if(mutate==='inputABA'){h.nodes['tk-robot'].value='other';h.nodes['tk-robot'].input();h.nodes['tk-robot'].value='synthetic-robot';h.nodes['tk-robot'].input();}
 h.requests[0].resolve(reply);await tick();assert.equal(h.nodes['tk-issued'].innerHTML,'',mutate);assert.equal(h.reload(),0);assert.equal(h.c.TOKEN_ISSUE_ATTEMPTS['synthetic-robot'],'unknown');
}
for(const fail of ['timeout','500','malformed','wrongRobot']){
 const ss=storage(),h=harness(html,ss);h.nodes['tk-issue'].onclick();
 if(fail==='malformed')h.requests[0].resolve({});else if(fail==='wrongRobot')h.requests[0].resolve({...reply,robotId:'other'});else h.requests[0].reject(fail==='500'?{status:500}:{timeout:true});
 await tick();h.nodes['tk-issue'].onclick();assert.equal(h.requests.length,1);
 const h2=harness(html,ss);h2.nodes['tk-issue'].onclick();assert.equal(h2.requests.length,0,fail+' persists across refresh');assert.equal(h.nodes['tk-issued'].innerHTML,'');
}
for(const status of [401,403]){const h=harness(html);h.nodes['tk-issue'].onclick();h.requests[0].reject({status});await tick();assert.equal(h.nodes['tk-issue'].disabled,false);h.nodes['tk-issue'].onclick();assert.equal(h.requests.length,2);}
{const h=harness(html,{getItem:()=>null,setItem:()=>{throw Error('blocked');}});h.nodes['tk-issue'].onclick();assert.equal(h.requests.length,0);}
{const h=harness(html,{getItem:()=>'{invalid',setItem(){}});h.nodes['tk-issue'].onclick();assert.equal(h.requests.length,0);}
console.log('PASS actual token handler: baseline reproductions + single-flight, identity/view/input fences, unknown persistence, rejected recovery, storage failure');
