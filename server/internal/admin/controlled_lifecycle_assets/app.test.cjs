'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const mount = require('./app.js');
// Public deterministic fixture, never generated entropy or a real credential.
const NEXT = 'wt_admin_' + 'a'.repeat(64);
class Element {
  constructor() { this.value=''; this.checked=false; this.disabled=false; this.hidden=false; this.textContent=''; this.handlers={}; }
  addEventListener(name, handler) { this.handlers[name]=handler; }
  fire(name) { return this.handlers[name]?.({preventDefault(){}}); }
}
const tick = async()=>{for(let i=0;i<16;i++)await Promise.resolve();};
function harness() {
  const e=Object.fromEntries(['login','token','check','rotate','successor','retained','rotate-button','resolution','check-successor','check-old','clear','notice'].map(id=>[id,new Element()]));
  const host=new Element(), calls=[];
  mount({getElementById:id=>e[id]},host,(url,options)=>new Promise((resolve,reject)=>calls.push({url,options,resolve,reject})));
  const reply=(i,status=200,data={rotation:true,profile:6003})=>calls[i].resolve({status,json:async()=>data});
  const login=async(raw='public-old-fixture')=>{e.token.value=raw;e.login.fire('submit');await tick();};
  const ready=async()=>{await login();reply(0);await tick();};
  const rotate=()=>{e.successor.value=NEXT;e.retained.checked=true;e.rotate.fire('submit');};
  return {e,host,calls,reply,login,ready,rotate};
}
test('default is inert; explicit authentication checks6003 and clears DOM',async()=>{
  const h=harness();assert.equal(h.calls.length,0);h.rotate();assert.equal(h.calls.length,0);
  await h.login();assert.equal(h.e.token.value,'');assert.equal(h.calls[0].url,'/api/v1/admin/credentials/capabilities');
  assert.equal(h.calls[0].options.method,'GET');assert.equal(h.calls[0].options.credentials,'omit');assert.equal(h.calls[0].options.redirect,'error');
  h.reply(0,200,{rotation:true,profile:6002});await tick();assert.equal(h.e['rotate-button'].disabled,true);
});
test('canonical preheld successor and retention required; controls rejected without request',async()=>{
  for(const value of ['x'.repeat(32),NEXT+'\u0000',NEXT.toUpperCase(),NEXT+'\n','wt_admin_'+'中'.repeat(64)]){
    const h=harness();await h.ready();h.e.successor.value=value;h.e.retained.checked=true;h.e.rotate.fire('submit');assert.equal(h.calls.length,1);assert.equal(h.e.successor.value,'');
  }
  const h=harness();await h.ready();h.e.successor.value=NEXT;h.e.rotate.fire('submit');assert.equal(h.calls.length,1);
});
test('single POST;204 switches page identity, no read or mutation retry',async()=>{
  const h=harness();await h.ready();h.rotate();h.rotate();assert.equal(h.calls.length,2);
  assert.equal(h.calls[1].options.body,JSON.stringify({successor:NEXT}));assert.equal(h.calls[1].options.headers.Authorization,'Bearer public-old-fixture');assert.equal(h.e.successor.value,'');
  h.reply(1,204);await tick();assert.match(h.e.notice.textContent,/原凭据已撤销/);assert.equal(h.calls.length,2);
  h.e.successor.value='wt_admin_'+'b'.repeat(64);h.e.retained.checked=true;h.e.rotate.fire('submit');assert.equal(h.calls[2].options.headers.Authorization,'Bearer '+NEXT);
});
test('all non204 and transport failures lock writes and require explicit read-only resolution',async()=>{
  for(const status of [200,400,401,409,503,'network']){
    const h=harness();await h.ready();h.rotate();if(status==='network')h.calls[1].reject(Error('secret-looking payload'));else h.reply(1,status);
    await tick();assert.equal(h.calls.length,2);assert.equal(h.e.resolution.hidden,false);assert.equal(h.e['rotate-button'].disabled,true);
    assert.doesNotMatch(h.e.notice.textContent,/secret-looking/);h.rotate();assert.equal(h.calls.length,2);
    h.e['check-successor'].fire('click');assert.equal(h.calls[2].options.method,'GET');assert.equal(h.calls[2].options.headers.Authorization,'Bearer '+NEXT);
    h.reply(2,401);await tick();assert.equal(h.e.resolution.hidden,false);
    h.e['check-old'].fire('click');assert.equal(h.calls[3].options.method,'GET');assert.equal(h.calls[3].options.headers.Authorization,'Bearer public-old-fixture');
    h.reply(3);await tick();assert.equal(h.e.resolution.hidden,false);assert.equal(h.e['rotate-button'].disabled,true);assert.equal(h.calls.filter(c=>c.options.method==='POST').length,1);
    h.e['check-successor'].fire('click');h.reply(4);await tick();assert.equal(h.e.resolution.hidden,true);assert.equal(h.e['rotate-button'].disabled,false);
  }
});
test('new verification generation ignores old response and malformed success fails closed',async()=>{
  const h=harness();await h.login('old');await h.login('new');h.reply(1);await tick();h.reply(0,401);await tick();assert.equal(h.e['rotate-button'].disabled,false);
  for(const data of [null,false,{}, {rotation:true,profile:'6003'}]){const j=harness();await j.login();j.reply(0,200,data);await tick();assert.equal(j.e['rotate-button'].disabled,true);}
});
test('clear or pagehide during mutation discards late response and does not claim rollback',async()=>{
  for(const action of ['clear','pagehide']){const h=harness();await h.ready();h.rotate();if(action==='clear')h.e.clear.fire('click');else h.host.fire('pagehide');h.reply(1,204);await tick();assert.equal(h.e['rotate-button'].disabled,true);assert.match(h.e.notice.textContent,/不代表服务端回滚/);assert.doesNotMatch(h.e.notice.textContent,/已确认轮换/);h.host.fire('pageshow');h.rotate();assert.equal(h.calls.length,2);}
});
test('verification while a mutation is pending cannot replace its authority',async()=>{
  const h=harness();await h.ready();h.rotate();await h.login('replacement');assert.equal(h.calls.length,2);h.reply(1,503);await tick();h.e['check-old'].fire('click');assert.equal(h.calls[2].options.headers.Authorization,'Bearer public-old-fixture');
});
test('production source has no persistence, entropy, secret output or HTML sinks',()=>{
  const fs=require('node:fs'),source=fs.readFileSync(require.resolve('./app.js'),'utf8');
  assert.doesNotMatch(source,/localStorage|sessionStorage|document\.cookie|innerHTML|insertAdjacentHTML|console\.|getRandomValues|Math\.random/);
  const html=fs.readFileSync(require.resolve('./index.html'),'utf8');assert.doesNotMatch(html,/https?:\/\/|on(?:click|error)=/);assert.match(html,/type="password"/);
});
test('unresolved write latch survives clear and page lifecycle after raw secrets are discarded',async()=>{
  for(const action of ['clear','pagehide']) {
    const h=harness();await h.ready();h.rotate();
    if(action==='clear')h.e.clear.fire('click');else{h.host.fire('pagehide');h.host.fire('pageshow');}
    await h.login();h.reply(2);await tick();
    assert.equal(h.e['rotate-button'].disabled,true,'old read cannot unlock aborted in-flight POST');
    assert.equal(h.e['check-successor'].disabled,true,'clear must discard raw successor');
    assert.equal(h.e['check-old'].disabled,true,'clear must discard raw predecessor');
    h.reply(1,204);await tick();assert.equal(h.e['rotate-button'].disabled,true,'late204 cannot unlock cleared generation');
    await h.login(NEXT);h.reply(3);await tick();assert.equal(h.e['rotate-button'].disabled,true,'lost association remains failclosed');
    h.rotate();assert.equal(h.calls.filter(c=>c.options.method==='POST').length,1);
  }
});
test('uncertainty resolves only with exact retained successor, not arbitrary authenticated input',async()=>{
  const h=harness();await h.ready();h.rotate();h.reply(1,503);await tick();
  await h.login('public-unrelated-fixture');h.reply(2);await tick();assert.equal(h.e['rotate-button'].disabled,true);
  h.e['check-successor'].fire('click');h.reply(3);await tick();assert.equal(h.e['rotate-button'].disabled,false);
});
test('invalid newer login invalidates older pending authentication and previous verified authority',async()=>{
  const h=harness();await h.login('old');await h.login('Bearer bad');h.reply(0);await tick();assert.equal(h.e['rotate-button'].disabled,true);
  const j=harness();await j.ready();await j.login('');assert.equal(j.e['rotate-button'].disabled,true);j.rotate();assert.equal(j.calls.length,1);
});
