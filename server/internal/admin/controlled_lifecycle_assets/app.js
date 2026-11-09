'use strict';
// Secrets are page-memory only. No generation, persistence or mutation retry.
function mountControlledLifecycle(document, host, fetcher) {
  const $ = id => document.getElementById(id);
  let token = '', predecessor = '', successor = '', verified = false;
  let pending = false, writing = false, uncertain = false, alive = true, generation = 0;
  const requests = new Set();
  const valid = value => typeof value === 'string' && value.length > 0 && new TextEncoder().encode(value).length <= 4096 && !/[\s,]/u.test(value);
  function notice(text) { $('notice').textContent = text; }
  function render() {
    $('rotate-button').disabled = pending || !verified || uncertain;
    $('check').disabled = writing;
    $('resolution').hidden = !uncertain;
    $('check-successor').disabled = pending || !successor;
    $('check-old').disabled = pending || !predecessor;
  }
  function invalidate() { generation++; for (const request of requests) request.abort(); requests.clear(); }
  function clear(message) {
    // An abort/clear is not proof of rollback. Keep the page-lifetime latch,
    // while genuinely discarding both raw secrets and their association.
    invalidate(); token = predecessor = successor = ''; verified = pending = writing = false;
    $('token').value = $('successor').value = ''; $('retained').checked = false;
    render(); notice(message + (uncertain ? ' 存在未决轮换且匹配凭据已清除，此页面仅可只读验证，不能恢复写入。重新加载也不能证明旧请求不会提交。' : ''));
  }
  const current = g => alive && g === generation;
  async function request(method, raw, body, g) {
    const controller = new AbortController(); requests.add(controller);
    try {
      const response = await fetcher('/api/v1/admin/credentials/' + (method === 'GET' ? 'capabilities' : 'rotate'), {
        method, headers: {'Authorization':'Bearer ' + raw, ...(body ? {'Content-Type':'application/json'} : {})},
        body: body ? JSON.stringify(body) : undefined, cache:'no-store', credentials:'omit', redirect:'error', signal:controller.signal
      });
      if (!current(g)) return null;
      if (method === 'POST') return {confirmed:response.status === 204};
      if (response.status !== 200) return {authenticated:false};
      const data = await response.json();
      if (!current(g)) return null;
      return {authenticated:!!data && data.rotation === true && data.profile === 6003};
    } finally { requests.delete(controller); }
  }
  async function verify(raw, label) {
    if (!alive || writing) return;
    invalidate(); token = ''; verified = pending = false;
    if (!valid(raw)) { render(); notice('凭据格式无效；未发送请求。'); return; }
    const g = generation; pending = true; render(); notice('只读验证中…');
    try {
      const result = await request('GET', raw, undefined, g);
      if (!current(g)) return;
      if (result && result.authenticated) {
        if (uncertain && raw !== successor) {
          token = ''; verified = false;
          notice('该凭据目前有效，但不能核实为本次保留的后继凭据；先前轮换仍可能稍后提交。保持写入锁，不要重试。若已清除匹配凭据，此页面仅可只读验证。');
        } else {
          token = raw; verified = true; uncertain = false; predecessor = successor = '';
          notice(label + '目前有效，6003 能力已验证。未发送任何轮换请求。');
        }
      } else {
        token = ''; notice('未验证该凭据有效或此服务不支持6003。未执行写入；结果未确认时请保留两份凭据继续只读核实。');
      }
    } catch (_) {
      if (current(g)) { token = ''; notice('只读验证失败，无法确定凭据状态。未执行写入；不要据此重试轮换。'); }
    } finally { if (current(g)) { pending = false; render(); } }
  }
  $('login').addEventListener('submit', event => {
    event.preventDefault(); const raw = $('token').value; $('token').value = '';
    if (writing) return;
    void verify(raw, '输入的凭据');
  });
  $('rotate').addEventListener('submit', async event => {
    event.preventDefault();
    const next = $('successor').value, retained = $('retained').checked;
    $('successor').value = ''; $('retained').checked = false;
    if (!alive || pending || !verified || uncertain) return;
    if (!retained || !/^wt_admin_[0-9a-f]{64}$/.test(next) || next === token) {
      notice('先安全保存不同的高强度后继凭据（wt_admin_ 后接64个小写十六进制字符；格式不证明随机性），并勾选撤销确认。未发送请求。'); return;
    }
    invalidate(); const g = generation;
    predecessor = token; successor = next; pending = writing = uncertain = true; verified = false; render();
    notice('正在提交一次轮换请求。保留原凭据和后继凭据；不会自动重试。');
    try {
      const result = await request('POST', predecessor, {successor:next}, g);
      if (!current(g)) return;
      if (result && result.confirmed) {
        token = successor; predecessor = successor = ''; verified = true; uncertain = false;
        notice('服务端已确认轮换：原凭据已撤销，后继凭据已成为此页当前凭据。其他页面需重新输入后继凭据。');
      } else { uncertain = true; token = ''; notice('轮换结果未确认。保留两份凭据，只读验证后继或原凭据；不要重试写入。'); }
    } catch (_) {
      if (current(g)) { uncertain = true; token = ''; notice('轮换结果未确认。请求中断不代表回滚。只读验证保留的凭据；不要重试写入。'); }
    } finally { if (current(g)) { pending = writing = false; render(); } }
  });
  $('check-successor').addEventListener('click', () => { if (uncertain && !pending && successor) void verify(successor, '保留的后继凭据'); });
  $('check-old').addEventListener('click', () => { if (uncertain && !pending && predecessor) void verify(predecessor, '保留的原凭据'); });
  $('clear').addEventListener('click', () => clear('页面凭据已清除；不代表服务端回滚。'));
  host.addEventListener('pagehide', () => { clear('离开页面，内存凭据已清除；不代表服务端回滚。'); alive = false; });
  host.addEventListener('pageshow', () => { alive = true; clear('请重新输入凭据进行只读验证。'); });
  clear('请先只读验证当前 Admin 凭据。');
}
if (typeof module !== 'undefined') module.exports = mountControlledLifecycle;
if (typeof window !== 'undefined') mountControlledLifecycle(document, window, window.fetch.bind(window));
