// Synthetic negatives use the actual API/auth functions, not an authorization model.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import vm from 'node:vm';
const source=readFileSync(new URL('../admin/index.html',import.meta.url),'utf8').replace(/\r\n/g,'\n');
function fn(name){const start=source.indexOf('function '+name+'(');if(start<0)return '';const end=source.indexOf('\n}\n',start);assert.ok(end>start);return source.slice(start,end+3);}
function harness(){
 const nodes=new Map(['auth-state','sv-auth'].map(id=>[id,{textContent:'',className:''}]));const requests=[];
 const c={console,JSON,Date,Promise,AUTH_REVISION:1,ADMIN_AUTH:{revision:-1,status:'unverified',request:0},ADMIN_AUTH_REQUEST:0,token:'synthetic-admin',API_TIMEOUT_MS:20000,window:{},$:id=>nodes.get(id)||null,banner:()=>{},setTimeout:()=>0,clearTimeout:()=>{},fetch:(path,opt)=>new Promise((resolve,reject)=>requests.push({path,opt,resolve,reject}))};
 vm.createContext(c);vm.runInContext(fn('recordAdminAuth')+fn('setAuthPill')+fn('api'),c);
 const call=(tok,current)=>c.api('GET','/api/v1/admin/settings/query-retention',undefined,tok,current).then(v=>({value:v}),e=>({error:e.status}));
 const respond=(i,status)=>requests[i].resolve({status,ok:status>=200&&status<300,statusText:'synthetic',json:async()=>({})});
 return {c,nodes,requests,call,respond,pill:()=>nodes.get('auth-state').textContent};
}
{
 const h=harness();h.c.setAuthPill();assert.doesNotMatch(h.pill(),/已认证/,'nonempty token is not authentication');
 const p=h.call();h.respond(0,200);await p;assert.match(h.pill(),/已认证/);
 for(const status of [401,403]){const p=h.call();h.respond(h.requests.length-1,status);await p;assert.doesNotMatch(h.pill(),/已认证/);assert.match(h.pill(),/未获授权/);assert.equal(h.nodes.get('sv-auth').textContent,h.pill());assert.doesNotMatch(h.pill(),/凭据无效/);}
 h.c.AUTH_REVISION++;h.c.setAuthPill();assert.doesNotMatch(h.pill(),/已认证/);
 const fresh=h.call();h.respond(h.requests.length-1,200);await fresh;assert.match(h.pill(),/已认证/);
}
{
 const h=harness();const old=h.call();h.c.AUTH_REVISION++;h.c.token='synthetic-approver-in-admin-slot';h.c.setAuthPill();const denied=h.call();h.respond(1,401);await denied;h.respond(0,200);await old;assert.doesNotMatch(h.pill(),/已认证/,'old credential success cannot authenticate replacement');
}
{
 const h=harness();const old=h.call(),latest=h.call();h.respond(1,401);await latest;h.respond(0,200);await old;assert.doesNotMatch(h.pill(),/已认证/,'older parallel success cannot overwrite a newer unauthorized result');
}
{
 const h=harness();h.c.setAuthPill();const p=h.call('synthetic-approver');h.respond(0,200);await p;assert.doesNotMatch(h.pill(),/已认证/,'separate approver credential does not authenticate Admin');
 const hidden=h.call(undefined,()=>false);h.respond(1,200);await hidden;assert.doesNotMatch(h.pill(),/已认证/,'stale page response cannot publish authentication');
 const failed=h.call();h.requests[2].reject(new Error('synthetic offline'));await failed;assert.doesNotMatch(h.pill(),/已认证/,'network failure is not authentication');
 h.c.token='';h.c.AUTH_REVISION++;h.c.setAuthPill();assert.match(h.pill(),/未设置令牌/);
}
console.log('PASS Admin authentication presentation: pending, exact unauthorized scope, response ordering, credential revision, separate approver, stale page and offline controls');
