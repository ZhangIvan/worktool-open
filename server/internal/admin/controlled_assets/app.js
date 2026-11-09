/* No persistence, telemetry, external resources, or automatic write retries. */
'use strict';
function validBindingRevision(value) {
  return typeof value === 'string' && /^(0|[1-9][0-9]{0,18})$/.test(value) && value.trim() === value && BigInt(value) <= 9223372036854775807n;
}
function validBindingResult(result, robotId, desiredDeviceId, expectedDeviceId, expectedRevision) {
  return result !== null && typeof result === 'object' && !Array.isArray(result)
    && result.robotId === robotId && result.deviceId === desiredDeviceId
    && typeof result.changed === 'boolean' && validBindingRevision(result.bindingRevision) && validBindingRevision(expectedRevision)
    && (result.changed
      ? result.deviceId !== expectedDeviceId && BigInt(result.bindingRevision) > BigInt(expectedRevision)
      : result.deviceId === expectedDeviceId && result.bindingRevision === expectedRevision);
}
function mountControlledRegistry(document, host, fetcher) {
  const $ = id => document.getElementById(id);
  const base = '/api/v1/admin/';
  let token = '', generation = 0, revision = 0, alive = true, writing = false, verified = false, bindingContract = false;
  let robots = [], devices = [];
  const requests = new Set();
  const errors = new Set(['ROBOT_REGISTRY_UNAVAILABLE','ROBOT_REGISTRY_DISABLED','INVALID_ROBOT_REGISTRY_INPUT','ROBOT_NOT_REGISTERED','DEVICE_NOT_FOUND','ROBOT_ALREADY_REGISTERED','ROBOT_BINDING_CONFLICT','ROBOT_BINDING_BLOCKED','ROBOT_BINDING_PRECONDITION_REQUIRED','ROBOT_BINDING_PRECONDITION_INVALID','ROBOT_BINDING_STALE','INVALID_TOKEN']);
  function record(value) { return value !== null && typeof value === 'object' && !Array.isArray(value); }
  function robotRow(r) {
    return record(r) && typeof r.robotId === 'string' && !!r.robotId && typeof r.deviceId === 'string' && Number.isSafeInteger(r.createdMs) && r.createdMs >= 0;
  }
  function deviceRow(d) {
    return record(d) && typeof d.deviceId === 'string' && !!d.deviceId && typeof d.deviceName === 'string' && typeof d.status === 'string' && (d.robotId === undefined || typeof d.robotId === 'string') && (d.online === undefined || typeof d.online === 'boolean');
  }
  function bindingSnapshot(r) {
    return robotRow(r) && validBindingRevision(r.bindingRevision);
  }
  function notice(message) { $('notice').textContent = message; }
  function node(tag, text) { const n = document.createElement(tag); if (text !== undefined) n.textContent = String(text); return n; }
  function clear(message) {
    generation++; revision++; token = ''; writing = false; verified = false; bindingContract = false; robots = []; devices = [];
    for (const c of requests) c.abort(); requests.clear();
    $('token').value = ''; $('robot').value = ''; render(); notice(message);
  }
  function render() {
    $('workspace').hidden = !token;
    $('robots').replaceChildren(); $('devices').replaceChildren();
    $('refresh').disabled = writing || !token;
    $('register-button').disabled = writing || !verified;
    if (!token) return;
    if (!robots.length) $('robots').append(node('p', verified ? '尚未登记机器人。' : '等待刷新核实。'));
    if (!devices.length) $('devices').append(node('p', verified ? '没有可选设备；不能绑定。' : '等待刷新核实。'));
    for (const d of devices) {
      const row = node('article');
      row.append(node('p', 'deviceId: ' + d.deviceId), node('p', '名称: ' + d.deviceName), node('p', 'status: ' + d.status + ' · robotId: ' + (d.robotId || '未绑定')), node('p', 'online: ' + d.online + '（此进程无设备网关，不判断物理离线）'));
      $('devices').append(row);
    }
    for (const r of robots) {
      const canBind = bindingContract && bindingSnapshot(r);
      const row = node('article');
      row.append(node('p', 'robotId: ' + r.robotId), node('p', 'deviceId: ' + (r.deviceId || '未绑定')), node('p', 'createdMs: ' + r.createdMs));
      const label = node('label', '选择设备（不会自动选择）');
      const select = node('select'); const blank = node('option', '请选择 deviceId'); blank.value = ''; select.append(blank);
      for (const d of devices) { const option = node('option', d.deviceId + ' · ' + d.deviceName + ' · ' + d.status + (d.robotId ? ' · 已绑定 ' + d.robotId : '')); option.value = d.deviceId; select.append(option); }
      select.disabled = writing || !verified || !canBind || !devices.length; label.append(select);
      const bind = node('button', '绑定所选设备'); bind.type = 'button'; bind.disabled = true;
      select.addEventListener('change', () => { bind.disabled = !select.value || writing || !verified || !canBind || !devices.length; });
      bind.addEventListener('click', () => { if (canBind && devices.length && select.value) mutate('POST', 'robots/' + encodeURIComponent(r.robotId) + '/binding', {deviceId: select.value, expectedDeviceId:r.deviceId, expectedRevision:r.bindingRevision}); });
      const unbind = node('button', '解绑'); unbind.type = 'button'; unbind.disabled = writing || !verified || !canBind || !r.deviceId;
      unbind.addEventListener('click', () => { if (canBind && r.deviceId) mutate('DELETE', 'robots/' + encodeURIComponent(r.robotId) + '/binding', {expectedDeviceId:r.deviceId, expectedRevision:r.bindingRevision}); });
      row.append(label, bind, unbind);
      if (!canBind) row.append(node('p', !bindingContract ? '服务未确认支持绑定版本检查，已停用绑定和解绑。' : '此行缺少有效绑定版本，已停用绑定和解绑。'));
      $('robots').append(row);
    }
  }
  function current(g, v) { return alive && g === generation && v === revision; }
  async function request(method, path, body, g, v) {
    const controller = new AbortController(); requests.add(controller);
    try {
      const response = await fetcher(base + path, {method, headers: {'Authorization': 'Bearer ' + token, ...(body === undefined ? {} : {'Content-Type':'application/json'})}, body: body === undefined ? undefined : JSON.stringify(body), cache:'no-store', credentials:'omit', redirect:'error', signal:controller.signal});
      if (!current(g, v)) return null;
      if (response.status === 401) { clear('身份无效或已撤销，请重新输入 Admin token。'); return null; }
      const data = await response.json();
      if (!current(g, v)) return null;
      if (!response.ok) { const code = errors.has(data.error) ? data.error : 'REQUEST_REJECTED'; throw {safe: '请求被拒绝：' + code + (code === 'ROBOT_BINDING_BLOCKED' ? '。存在未完成、执行结果未知或待回调关联，不能换绑。' : ''), status:response.status}; }
      if (method !== 'GET' && response.status !== (path === 'robots' ? 201 : 200)) throw new Error('Unexpected write status');
      return data;
    } finally { requests.delete(controller); }
  }
  async function refresh(message, confirmed = false) {
    if (!alive || !token || writing) return;
    const g = generation, v = ++revision; verified = false; render(); notice(message || '正在刷新核实…');
    try {
      const result = await Promise.all([request('GET','robots',undefined,g,v),request('GET','devices',undefined,g,v)]);
      if (!current(g,v)) return;
      if (!result[0] || !result[1] || !Array.isArray(result[0].robots) || !Array.isArray(result[1].devices) || !result[0].robots.every(robotRow) || !result[1].devices.every(deviceRow)) throw new Error('Invalid response');
      robots = result[0].robots; devices = result[1].devices; bindingContract = result[0].bindingContract === 'audit-cas-v1'; verified = true; render(); notice(confirmed ? '操作已被服务确认，且已刷新核实当前状态。' : '已读取当前服务登记与绑定状态。' + '本次读取仅为当前快照，不证明此前结果未确认的请求已取消或回滚；后续绑定仍须通过版本检查。');
    } catch (e) { if (current(g,v)) { render(); notice((confirmed ? '操作已被服务确认，但刷新失败。' : '') + (e.safe || '无法读取服务状态。服务可能未启动或未配置；请刷新核实。'));  } }
  }
  async function mutate(method, path, body) {
    if (!alive || !token || writing || !verified) return;
    writing = true; const g = generation, v = ++revision; render(); notice('正在提交一次操作…');
    try {
      const result = await request(method,path,body,g,v);
      if (!current(g,v)) return;
      const object = result !== null && typeof result === 'object' && !Array.isArray(result);
      const valid = path === 'robots'
        ? object && result.robotId === body.robotId && Number.isSafeInteger(result.createdMs)
        : validBindingResult(result, decodeURIComponent(path.slice('robots/'.length, -'/binding'.length)), method === 'DELETE' ? '' : body.deviceId, body.expectedDeviceId, body.expectedRevision);
      if (!valid) throw new Error('Unconfirmed write response');
      writing = false; verified = false;
      await refresh('操作已被服务确认；正在刷新核实当前状态。', true);
    } catch (e) {
      if (!current(g,v)) return;
      writing = false; verified = false; render();
      notice(e.safe && e.status < 500 ? e.safe + ' 请刷新后再操作。' : '操作结果未确认。不要重复提交，请先刷新核实；本页不会自动重试。');
    }
  }
  $('login').addEventListener('submit', e => {
    e.preventDefault(); const next = $('token').value; clear('');
    if (!next || /[\s,]/.test(next) || next.length > 4096) { notice('请输入有效的原始 Bearer token，不含 Bearer 前缀。'); return; }
    token = next; refresh('正在核实当前身份状态。此前已提交的操作不会因更换身份而撤回。');
  });
  $('logout').addEventListener('click', () => clear('已退出并清除本页身份与列表。进行中的写入不会被撤销，请重新连接后刷新核实。'));
  $('refresh').addEventListener('click', () => refresh());
  $('register').addEventListener('submit', e => { e.preventDefault(); const id = $('robot').value; if (id) mutate('POST','robots',{robotId:id}); });
  host.addEventListener('pagehide', () => { alive = false; clear('页面已离开，身份已清除。'); });
  host.addEventListener('pageshow', () => { alive = true; });
  render(); notice('请输入 Admin token 连接服务。');
}
if (typeof module !== 'undefined' && module.exports) { module.exports = mountControlledRegistry; module.exports.validBindingResult = validBindingResult; }
else mountControlledRegistry(document, window, window.fetch.bind(window));
