'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const mount = require('./app.js');
class Element {
  constructor(tag='div') { this.tag=tag; this.children=[]; this.handlers={}; this.value=''; this.disabled=false; this.hidden=false; this.text=''; }
  set textContent(v) { this.text=String(v); this.children=[]; }
  get textContent() { return this.text + this.children.map(c=>c.textContent).join(''); }
  set innerHTML(_) { throw Error('Unsafe HTML sink'); }
  append(...children) { this.children.push(...children); }
  replaceChildren(...children) { this.text=''; this.children=children; }
  addEventListener(event, fn) { this.handlers[event]=fn; }
  fire(event) { return this.handlers[event]?.({preventDefault(){}}); }
}
const tick = async () => { for(let i=0;i<12;i++) await Promise.resolve(); };
function harness() {
  const elements=Object.fromEntries(['login','token','logout','notice','workspace','refresh','register','robot','register-button','robots','devices'].map(id=>[id,new Element()]));
  const host=new Element(); const calls=[];
  mount({getElementById:id=>elements[id],createElement:tag=>new Element(tag)},host,(url,options)=>new Promise((resolve,reject)=>calls.push({url,options,resolve,reject})));
  const reply=(i,data,status=200)=>calls[i].resolve({ok:status<400,status,json:async()=>data});
  const login=async(token='synthetic-admin')=>{elements.token.value=token;elements.login.fire('submit');await tick();};
  const ready=async(robots=[{robotId:'r/1',deviceId:'d1',bindingRevision:'0',createdMs:1}],devices=[{deviceId:'d1',deviceName:'device',status:'active',robotId:'r/1',online:false}])=>{await login();reply(0,{robots,bindingContract:'audit-cas-v1'});reply(1,{devices});await tick();};
  return {e:elements,host,calls,reply,login,ready};
}
test('no token sends nothing; malformed token never leaves page',async()=>{const h=harness();h.e.refresh.fire('click');h.e.robot.value='a';h.e.register.fire('submit');await h.login('Bearer bad');assert.equal(h.calls.length,0);assert.equal(h.e.token.value,'');assert.equal(h.e.workspace.hidden,true);});
test('real paths, bearer header only, XSS is text, explicit device selection',async()=>{const h=harness();await h.ready([{robotId:'<img src=x onerror=alert(1)>',deviceId:'',bindingRevision:'0',createdMs:1}],[{deviceId:'D',deviceName:'<script>x</script>',status:'active',online:false}]);assert.equal(h.calls[0].url,'/api/v1/admin/robots');assert.equal(h.calls[1].url,'/api/v1/admin/devices');assert.equal(h.calls[0].options.headers.Authorization,'Bearer synthetic-admin');assert.equal(h.calls[0].options.credentials,'omit');assert.equal(h.calls[0].options.redirect,'error');assert.equal(h.e.token.value,'');assert.match(h.e.devices.textContent,/<script>/);const row=h.e.robots.children[0];const select=row.children[3].children[0];assert.equal(select.value,'');assert.equal(row.children[4].disabled,true);select.value='D';select.fire('change');row.children[4].fire('click');await tick();assert.match(h.calls[2].url,/%3Cimg/);assert.equal(h.calls[2].options.body,'{"deviceId":"D","expectedDeviceId":"","expectedRevision":"0"}');});
test('registration repeated submit has one write; failure locks until refresh',async()=>{const h=harness();await h.ready();h.e.robot.value='new';h.e.register.fire('submit');h.e.register.fire('submit');assert.equal(h.calls.length,3);assert.equal(h.calls[2].url,'/api/v1/admin/robots');assert.equal(h.calls[2].options.body,'{"robotId":"new"}');h.calls[2].reject(Error('network'));await tick();assert.match(h.e.notice.textContent,/结果未确认/);h.e.register.fire('submit');assert.equal(h.calls.length,3);assert.equal(h.e['register-button'].disabled,true);});
test('unbind is DELETE encoded robot route; blocked response is preserved',async()=>{const h=harness();await h.ready();h.e.robots.children[0].children[5].fire('click');assert.equal(h.calls[2].options.method,'DELETE');assert.equal(h.calls[2].url,'/api/v1/admin/robots/r%2F1/binding');h.reply(2,{error:'ROBOT_BINDING_BLOCKED'},409);await tick();assert.match(h.e.notice.textContent,/ROBOT_BINDING_BLOCKED/);assert.equal(h.e['register-button'].disabled,true);});
test('401 clears identity and pending data; late response cannot repaint',async()=>{const h=harness();await h.login();h.reply(0,{error:'INVALID_TOKEN'},401);await tick();h.reply(1,{devices:[{deviceId:'leak'}]});await tick();assert.equal(h.e.workspace.hidden,true);assert.equal(h.e.devices.textContent,'');h.e.refresh.fire('click');assert.equal(h.calls.length,2);});
test('new token generation ignores old 401 and late old lists',async()=>{const h=harness();await h.login('old');await h.login('new');h.reply(2,{robots:[{robotId:'new',deviceId:'',createdMs:1}]});h.reply(3,{devices:[]});await tick();h.reply(0,{error:'INVALID_TOKEN'},401);h.reply(1,{devices:[{deviceId:'old'}]});await tick();assert.equal(h.e.workspace.hidden,false);assert.match(h.e.robots.textContent,/new/);assert.doesNotMatch(h.e.devices.textContent,/old/);assert.equal(h.calls[2].options.headers.Authorization,'Bearer new');});
test('read generations reject out of order response',async()=>{const h=harness();await h.ready();h.e.refresh.fire('click');h.e.refresh.fire('click');h.reply(4,{robots:[{robotId:'latest',deviceId:'',createdMs:1}]});h.reply(5,{devices:[]});await tick();h.reply(2,{robots:[{robotId:'stale',deviceId:'',createdMs:1}]});h.reply(3,{devices:[]});await tick();assert.match(h.e.robots.textContent,/latest/);assert.doesNotMatch(h.e.robots.textContent,/stale/);});
test('logout and pagehide discard pending writes without claiming rollback',async()=>{for(const event of ['logout','pagehide']){const h=harness();await h.ready();h.e.robot.value='x';h.e.register.fire('submit');if(event==='logout')h.e.logout.fire('click');else h.host.fire('pagehide');h.reply(2,{robotId:'x',createdMs:1},201);await tick();assert.equal(h.calls.length,3);assert.equal(h.e.workspace.hidden,true);assert.equal(h.e.robots.textContent,'');h.host.fire('pageshow');h.e.refresh.fire('click');assert.equal(h.calls.length,3);}});
test('confirmed write with failed refresh remains confirmed; no automatic write retry',async()=>{const h=harness();await h.ready();h.e.robot.value='x';h.e.register.fire('submit');h.reply(2,{robotId:'x',createdMs:1},201);await tick();h.calls[3].reject(Error('offline'));h.reply(4,{devices:[]});await tick();assert.match(h.e.notice.textContent,/操作已被服务确认，但刷新失败/);assert.equal(h.e['register-button'].disabled,true);assert.equal(h.calls.filter(c=>c.options.method==='POST').length,1);});
test('empty device list disables binding and never invents device data',async()=>{const h=harness();await h.ready([{robotId:'r',deviceId:'',createdMs:1}],[]);assert.match(h.e.devices.textContent,/没有可选设备/);assert.equal(h.e.robots.children[0].children[3].children[0].disabled,true);assert.equal(h.e.robots.children[0].children[4].disabled,true);});
test('login network failure never claims confirmed write; server 5xx remains uncertain',async()=>{const h=harness();await h.login();h.calls[0].reject(Error('offline'));h.reply(1,{devices:[]});await tick();assert.doesNotMatch(h.e.notice.textContent,/操作已被服务确认/);const j=harness();await j.ready();j.e.robot.value='x';j.e.register.fire('submit');j.reply(2,{error:'ROBOT_REGISTRY_UNAVAILABLE'},500);await tick();assert.match(j.e.notice.textContent,/结果未确认/);assert.equal(j.calls.length,3);});
test('write 401 clears state; stale write after token change cannot refresh new identity',async()=>{const h=harness();await h.ready();h.e.robot.value='x';h.e.register.fire('submit');h.reply(2,{error:'INVALID_TOKEN'},401);await tick();assert.equal(h.e.workspace.hidden,true);assert.equal(h.e.robots.textContent,'');const j=harness();await j.ready();j.e.robot.value='x';j.e.register.fire('submit');await j.login('replacement');j.reply(3,{robots:[]});j.reply(4,{devices:[]});await tick();j.reply(2,{robotId:'x'},201);await tick();assert.equal(j.calls.length,5);assert.match(j.e.robots.textContent,/尚未登记/);});
test('production assets have no persistence or HTML interpolation sinks',()=>{const fs=require('node:fs');const source=fs.readFileSync(require.resolve('./app.js'),'utf8');assert.doesNotMatch(source,/localStorage|sessionStorage|document\.cookie|innerHTML|insertAdjacentHTML|console\./);const html=fs.readFileSync(require.resolve('./index.html'),'utf8');assert.doesNotMatch(html,/synthetic|https?:\/\/|on(?:click|error)=/);assert.match(html,/type="password"/);});

test('completed login, refresh and write refresh do not retain loading text',async()=>{const h=harness();await h.ready();assert.match(h.e.notice.textContent,/已读取/);assert.doesNotMatch(h.e.notice.textContent,/正在/);h.e.refresh.fire('click');h.reply(2,{robots:[]});h.reply(3,{devices:[]});await tick();assert.doesNotMatch(h.e.notice.textContent,/正在/);h.e.robot.value='x';h.e.register.fire('submit');h.reply(4,{robotId:'x',createdMs:123},201);await tick();assert.match(h.e.notice.textContent,/正在刷新/);h.reply(5,{robots:[{robotId:'x',deviceId:'',createdMs:123}]});h.reply(6,{devices:[]});await tick();assert.match(h.e.notice.textContent,/操作已被服务确认，且已刷新/);assert.doesNotMatch(h.e.notice.textContent,/正在/);assert.equal(h.e['register-button'].disabled,false);});
test('registration requires matching robot, safe integer createdMs and exact 201',async()=>{for(const [data,status] of [[{},200],[{robotId:'other',createdMs:1},201],[{robotId:'x'},201],[{robotId:'x',createdMs:'1'},201],[{robotId:'x',createdMs:Number.MAX_SAFE_INTEGER+1},201],[{robotId:'x',createdMs:1.5},201],[{robotId:'x',createdMs:1},200],[null,201],[true,201],[[],201]]){const h=harness();await h.ready();h.e.robot.value='x';h.e.register.fire('submit');h.reply(2,data,status);await tick();assert.match(h.e.notice.textContent,/结果未确认/);assert.equal(h.e['register-button'].disabled,true);assert.equal(h.e.refresh.disabled,false);h.e.register.fire('submit');assert.equal(h.calls.length,3);}});
test('binding/unbinding require matching fields and boolean changed, including false success',async()=>{for(const method of ['POST','DELETE']){for(const data of [{robotId:'r/1',deviceId:method==='POST'?'d1':'',changed:true,bindingRevision:'1'},{robotId:'r/1',deviceId:method==='POST'?'d1':'',changed:false,bindingRevision:'0'},{robotId:'wrong',deviceId:method==='POST'?'d1':'',changed:true,bindingRevision:'1'},{robotId:'r/1',deviceId:'wrong',changed:true,bindingRevision:'1'},{robotId:'r/1',deviceId:method==='POST'?'d1':'',changed:'true'},{robotId:'r/1',deviceId:method==='POST'?'d1':''},null]){const h=harness();await h.ready();const row=h.e.robots.children[0];if(method==='DELETE')row.children[5].fire('click');else{const select=row.children[3].children[0];select.value='d1';select.fire('change');row.children[4].fire('click');}h.reply(2,data);await tick();if(data?.robotId==='r/1' && data.deviceId===(method==='POST'?'d1':'') && typeof data.changed==='boolean' && data.changed===(method==='DELETE')){assert.equal(h.calls.length,5);h.reply(3,{robots:[]});h.reply(4,{devices:[]});await tick();assert.match(h.e.notice.textContent,/且已刷新/);}else{assert.equal(h.calls.length,3);assert.match(h.e.notice.textContent,/结果未确认/);assert.equal(h.e['register-button'].disabled,true);}}}});


test('GET falsy response reports failure and permits manual refresh without a false write confirmation',async()=>{for(const data of [null,false,0]){const h=harness();await h.login();h.reply(0,data);h.reply(1,{devices:[]});await tick();assert.doesNotMatch(h.e.notice.textContent,/正在/);assert.match(h.e.notice.textContent,/无法读取服务状态/);assert.doesNotMatch(h.e.notice.textContent,/操作已被服务确认/);assert.equal(h.e.refresh.disabled,false);assert.equal(h.e['register-button'].disabled,true);h.e.refresh.fire('click');assert.equal(h.calls.length,4);}});
test('GET falsy after confirmed write retains confirmation but reports failed refresh',async()=>{for(const data of [null,false,0]){const h=harness();await h.ready();h.e.robot.value='x';h.e.register.fire('submit');h.reply(2,{robotId:'x',createdMs:1},201);await tick();h.reply(3,{robots:[]});h.reply(4,data);await tick();assert.match(h.e.notice.textContent,/操作已被服务确认，但刷新失败/);assert.doesNotMatch(h.e.notice.textContent,/正在/);assert.equal(h.e.refresh.disabled,false);assert.equal(h.e['register-button'].disabled,true);}});
test('mutation null false zero all unlock manual refresh and report unconfirmed',async()=>{for(const data of [null,false,0]){const h=harness();await h.ready();h.e.robot.value='x';h.e.register.fire('submit');h.reply(2,data,201);await tick();assert.match(h.e.notice.textContent,/结果未确认/);assert.equal(h.e.refresh.disabled,false);assert.equal(h.e['register-button'].disabled,true);assert.equal(h.calls.length,3);}});

test('CAS binding sends displayed A snapshot and exact large revision when selecting B',async()=>{
  const h=harness();await h.ready([{robotId:'r/1',deviceId:'A',bindingRevision:'9007199254740993',createdMs:1}],[{deviceId:'B',deviceName:'B',status:'active'}]);
  const row=h.e.robots.children[0],select=row.children[3].children[0];select.value='B';select.fire('change');row.children[4].fire('click');
  assert.deepEqual(JSON.parse(h.calls[2].options.body),{deviceId:'B',expectedDeviceId:'A',expectedRevision:'9007199254740993'});
});

function bindingAction(h,method='POST',device='B') {
  const row=h.e.robots.children[0];
  if(method==='DELETE') row.children[5].fire('click');
  else {const select=row.children[3].children[0];select.value=device;select.fire('change');row.children[4].fire('click');}
}
const casRobot=(rev='9007199254740993',deviceId='A')=>({robotId:'r/1',deviceId,bindingRevision:rev,createdMs:1});
const casDevices=[{deviceId:'B',deviceName:'B',status:'active'}];
test('CAS disabled binding explains missing server contract or row revision in Chinese',async()=>{
  for(const contract of [undefined,'audit-cas-v1']){
    const h=harness();await h.login();const r=casRobot();delete r.bindingRevision;
    h.reply(0,{robots:[r],bindingContract:contract});h.reply(1,{devices:casDevices});await tick();
    const row=h.e.robots.children[0];assert.equal(row.children[4].disabled,true);assert.equal(row.children[5].disabled,true);
    assert.equal(row.children[6].textContent,contract ? '此行缺少有效绑定版本，已停用绑定和解绑。' : '服务未确认支持绑定版本检查，已停用绑定和解绑。');
  }
  const h=harness();await h.ready([casRobot()],casDevices);assert.equal(h.e.robots.children[0].children.length,6);
});
test('CAS unbind includes displayed device and revision as JSON',async()=>{
  const h=harness();await h.ready([casRobot()],casDevices);bindingAction(h,'DELETE');
  assert.equal(h.calls[2].options.headers['Content-Type'],'application/json');
  assert.deepEqual(JSON.parse(h.calls[2].options.body),{expectedDeviceId:'A',expectedRevision:'9007199254740993'});
});
test('CAS missing or invalid row revision disables both operations even if events are fired',async()=>{
  for(const rev of [undefined,null,0,1,9007199254740992,'','00','01','-1','+1','1.0','1e2',' 1','1 ','1\n','1\r','1\r\n','9223372036854775808','99999999999999999999',{},[]]) {
    const h=harness();await h.ready([casRobot(rev,'B')],casDevices);
    // Explicit undefined bypasses the fixture default and represents a missing field.
    if(rev===undefined) {h.e.refresh.fire('click');const r=casRobot();delete r.bindingRevision;h.reply(2,{robots:[r],bindingContract:'audit-cas-v1'});h.reply(3,{devices:casDevices});await tick();}
    const count=h.calls.length,row=h.e.robots.children[0];assert.equal(row.children[3].children[0].disabled,true);assert.equal(row.children[5].disabled,true);
    bindingAction(h);assert.equal(row.children[4].disabled,true);bindingAction(h,'DELETE');assert.equal(h.calls.length,count);
  }
});
test('CAS old or unknown server contract displays rows without allowing binding',async()=>{
  for(const contract of [undefined,null,'audit-cas-v0',1]){const h=harness();await h.login();h.reply(0,{robots:[casRobot()],bindingContract:contract});h.reply(1,{devices:casDevices});await tick();assert.ok(h.e.robots.textContent.includes('r/1'));assert.equal(h.e['register-button'].disabled,false);bindingAction(h);bindingAction(h,'DELETE');assert.equal(h.calls.length,2);}
});
test('CAS response revision validates changed and noop exactly beyond safe integer range',async()=>{
  for(const method of ['POST','DELETE']) for(const [changed,rev,valid] of [
    [true,'9007199254740994',true],[true,'9223372036854775807',true],[false,'9007199254740993',false],
    [true,'9007199254740993',false],[true,'9007199254740992',false],[false,'9007199254740994',false],[false,'9007199254740992',false],
    [true,undefined,false],[false,null,false],[true,9007199254740994,false],[true,'09007199254740994',false],[true,'9223372036854775808',false],
    ['true','9007199254740994',false],[undefined,'9007199254740994',false]
  ]) {const h=harness();await h.ready([casRobot()],casDevices);bindingAction(h,method);h.reply(2,{robotId:'r/1',deviceId:method==='POST'?'B':'',changed,bindingRevision:rev});await tick();assert.equal(h.calls.length,valid?5:3,JSON.stringify({method,changed,rev}));assert.equal(h.e['register-button'].disabled,true);if(!valid){bindingAction(h,method);assert.equal(h.calls.length,3);assert.equal(h.e.refresh.disabled,false);}}
});
test('CAS zero and int64 maximum are canonical row revisions',async()=>{
  for(const rev of ['0','9223372036854775807']){const h=harness();await h.ready([casRobot(rev,'B')],casDevices);bindingAction(h);assert.equal(JSON.parse(h.calls[2].options.body).expectedRevision,rev);h.reply(2,{robotId:'r/1',deviceId:'B',changed:false,bindingRevision:rev});await tick();assert.equal(h.calls.length,5);}
});
test('CAS stale and precondition errors preserve code, require manual GET, and never retry writes',async()=>{
  for(const [error,status] of [['ROBOT_BINDING_STALE',409],['ROBOT_BINDING_PRECONDITION_REQUIRED',428],['ROBOT_BINDING_PRECONDITION_INVALID',400]]){
    const h=harness();await h.ready([casRobot('3')],casDevices);bindingAction(h);h.reply(2,{error},status);await tick();assert.match(h.e.notice.textContent,new RegExp(error));assert.equal(h.calls.length,3);bindingAction(h);assert.equal(h.calls.length,3);
    h.e.refresh.fire('click');h.reply(3,{robots:[casRobot('5')],bindingContract:'audit-cas-v1'});h.reply(4,{devices:casDevices});await tick();assert.equal(h.calls.length,5);
    // ABA: same device A, different version. Only a new user click sends the newer snapshot.
    bindingAction(h);assert.deepEqual(JSON.parse(h.calls[5].options.body),{deviceId:'B',expectedDeviceId:'A',expectedRevision:'5'});
    assert.equal(h.calls.filter(c=>c.options.method==='POST').length,2);
  }
});
test('CAS uncertain write manual refresh is only a snapshot and cannot silently retry POST or DELETE',async()=>{
  for(const method of ['POST','DELETE']) for(const failure of ['network','malformed','500']){
    const h=harness();await h.ready([casRobot('7')],casDevices);bindingAction(h,method);
    if(failure==='network')h.calls[2].reject(Error('offline'));else h.reply(2,failure==='500'?{error:'ROBOT_REGISTRY_UNAVAILABLE'}:{robotId:'r/1'},failure==='500'?500:200);
    await tick();assert.equal(h.calls.length,3);bindingAction(h,method);assert.equal(h.calls.length,3);
    h.e.refresh.fire('click');h.reply(3,{robots:[casRobot('7')],bindingContract:'audit-cas-v1'});h.reply(4,{devices:casDevices});await tick();assert.equal(h.calls.length,5);assert.ok(h.e.notice.textContent.endsWith("本次读取仅为当前快照，不证明此前结果未确认的请求已取消或回滚；后续绑定仍须通过版本检查。"));assert.equal(h.calls.filter(c=>c.options.method===method).length,1);
    bindingAction(h,method);assert.equal(JSON.parse(h.calls[5].options.body).expectedRevision,'7');assert.equal(h.calls.filter(c=>c.options.method===method).length,2);
  }
});
test('CAS late binding success after relogin cannot refresh or modify new identity',async()=>{
  const h=harness();await h.ready([casRobot('1')],casDevices);bindingAction(h);h.e.logout.fire('click');await h.login('new');h.reply(3,{robots:[casRobot('9')],bindingContract:'audit-cas-v1'});h.reply(4,{devices:casDevices});await tick();h.reply(2,{robotId:'r/1',deviceId:'B',changed:true,bindingRevision:'2'});await tick();assert.equal(h.calls.length,5);bindingAction(h,'DELETE');assert.equal(JSON.parse(h.calls[5].options.body).expectedRevision,'9');assert.equal(h.calls[5].options.headers.Authorization,'Bearer new');
});

test('CAS malformed list rows fail closed before publishing arrays or enabling writes',async()=>{
  const badRobots=[null,false,1,'robot',[],{}, {robotId:'r',deviceId:'A'}, {robotId:'r',deviceId:null,createdMs:1}, {robotId:'r',deviceId:1,createdMs:1}, {robotId:'r',deviceId:'',createdMs:'1'}, {robotId:'r',deviceId:'',createdMs:-1}];
  const badDevices=[null,false,1,'device',[],{}, {deviceId:'B'}, {deviceId:'B',deviceName:1,status:'active'}, {deviceId:'B',deviceName:'B',status:null}, {deviceId:'B',deviceName:'B',status:'active',online:'true'}, {deviceId:'B',deviceName:'B',status:'active',robotId:1}];
  for(const source of ['robots','devices'])for(const bad of source==='robots'?badRobots:badDevices){
    const h=harness();await h.ready([casRobot('7')],casDevices);h.e.refresh.fire('click');h.reply(2,{robots:source==='robots'?[casRobot('8'),bad]:[casRobot('8')],bindingContract:'audit-cas-v1'});h.reply(3,{devices:source==='devices'?[...casDevices,bad]:casDevices});await tick();
    assert.equal(h.e['register-button'].disabled,true);assert.equal(h.e.refresh.disabled,false);assert.equal(h.e.robots.children.length,1);assert.equal(h.e.devices.children.length,1);
    bindingAction(h);bindingAction(h,'DELETE');h.e.robot.value='new';h.e.register.fire('submit');assert.equal(h.calls.length,4);assert.ok(!h.e.notice.textContent.includes("本次读取仅为当前快照，不证明此前结果未确认的请求已取消或回滚；后续绑定仍须通过版本检查。"));
    h.e.refresh.fire('click');h.reply(4,{robots:[casRobot('9')],bindingContract:'audit-cas-v1'});h.reply(5,{devices:casDevices});await tick();bindingAction(h);assert.equal(JSON.parse(h.calls[6].options.body).expectedRevision,'9');
  }
});

test('CAS same-device bind is confirmed only as noop with unchanged revision',async()=>{
  for(const [changed,rev,valid] of [[false,'7',true],[true,'8',false],[false,'8',false],[true,'7',false]]) {
    const h=harness();await h.ready([casRobot('7','B')],casDevices);bindingAction(h);h.reply(2,{robotId:'r/1',deviceId:'B',changed,bindingRevision:rev});await tick();assert.equal(h.calls.length,valid?5:3);if(!valid){assert.equal(h.e['register-button'].disabled,true);assert.equal(h.e.refresh.disabled,false);}
  }
});
test('CAS empty-binding DELETE noop validates only unchanged device and revision; UI keeps empty unbind disabled',async()=>{
  const validate=mount.validBindingResult;
  assert.equal(validate({robotId:'r/1',deviceId:'',changed:false,bindingRevision:'7'},'r/1','','','7'),true);
  assert.equal(validate({robotId:'r/1',deviceId:'',changed:true,bindingRevision:'8'},'r/1','','','7'),false);
  assert.equal(validate({robotId:'r/1',deviceId:'',changed:false,bindingRevision:'8'},'r/1','','','7'),false);
  assert.equal(validate({robotId:'r/1',deviceId:'',changed:false,bindingRevision:'7'},'r/1','','A','7'),false);
  assert.equal(validate({robotId:'r/1',deviceId:'',changed:true,bindingRevision:'8'},'r/1','','A','7'),true);
  const h=harness();await h.ready([casRobot('7','')],casDevices);assert.equal(h.e.robots.children[0].children[5].disabled,true);bindingAction(h,'DELETE');assert.equal(h.calls.length,2);
});
