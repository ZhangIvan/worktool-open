// 回调:按机器人绑定的投递目标(列表 / 绑定 / 更新 / 删除)+ 探测 + 投递日志。
// 2026-11-27 契约对齐(console.go handleCallbacks*):绑定体恰为 {robotId, type, callBackUrl}
// (服务端拒未知字段;没有密钥字段——签名密钥是服务端启动参数 -callback-secret);
// POST 新增/覆盖同 type,PUT 仅更新已存在;探测须带 {callBackUrl};列表键是 callbacks。
// 此前页面发 {callBackUrl, callbackUrl, secret} 且无 robotId → 保存必 400;探测不带请求体 → 400。
import { useMemo, useState } from 'react'
import { bindCallback, deleteCallback, getCallbacks, getCallbackLogs, testCallback } from '../api/endpoints'
import { CALLBACK_TYPES } from '../api/types'
import type { CallbackBinding, CallbackLogRow } from '../api/types'
import { usePolling } from '../state/live'
import { DataTable, Freshness, Glyph } from '../ui/kit'
import type { Column } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { errMessage, fmtMs, stateGlyph } from '../ui/util'

export default function Callbacks() {
  const toast = useToast()
  const cfg = usePolling(getCallbacks, 30000)
  const logs = usePolling(() => getCallbackLogs({}), 8000)
  const [robotId, setRobotId] = useState('')
  const [type, setType] = useState<number>(1)
  const [url, setUrl] = useState('')
  const [probe, setProbe] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  const bindings = cfg.data?.callbacks ?? []
  const exists = bindings.some((b) => b.robotId === robotId.trim() && b.type === type)

  const run = async (fn: () => Promise<unknown>, ok: string) => {
    setBusy(true)
    try {
      await fn()
      toast.say(ok)
      await cfg.refresh()
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const save = async () => {
    const rid = robotId.trim()
    const u = url.trim()
    if (!rid || !u) {
      toast.say('robotId 与回调 URL 必填', 'fault')
      return
    }
    await run(() => bindCallback({ robotId: rid, type, callBackUrl: u }, exists ? 'PUT' : 'POST'), exists ? '回调绑定已更新' : '回调绑定已新增(同 type 覆盖)')
  }

  const test = async () => {
    const u = url.trim()
    if (!u) {
      toast.say('先填回调 URL 再探测', 'fault')
      return
    }
    setBusy(true)
    try {
      const r = await testCallback(u)
      setProbe(JSON.stringify(r, null, 2))
      toast.say(r.reachable ? '探测通过:目标可绑定' : '探测未通过(目标未以 200 + application/json 应答)', r.reachable ? 'ok' : 'fault')
    } catch (e) {
      setProbe(`探测失败:${errMessage(e)}`)
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const remove = async (b: CallbackBinding) => {
    if (!confirm(`删除 ${b.robotId} 的「${b.typeName ?? b.type}」回调绑定?此操作入审计。`)) return
    await run(() => deleteCallback(b.robotId, b.type), '已删除')
  }

  const load = (b: CallbackBinding) => {
    setRobotId(b.robotId)
    setType(b.type)
    setUrl(b.callbackUrl)
    setProbe(null)
  }

  const cols = useMemo<Column<CallbackBinding>[]>(
    () => [
      { key: 'robot', header: '机器人', render: (b) => <span className="mono">{b.robotId}</span> },
      { key: 'type', header: '类型', render: (b) => <span className="tag">{b.typeName ?? CALLBACK_TYPES.find(([t]) => t === b.type)?.[1] ?? b.type}</span> },
      { key: 'url', header: '回调 URL', render: (b) => <span className="mono" style={{ fontSize: 12 }}>{b.callbackUrl}</span> },
      {
        key: 'ops',
        header: '操作',
        render: (b) => (
          <span style={{ display: 'inline-flex', gap: 6 }}>
            <button className="btn btn-sm" disabled={busy} onClick={() => load(b)}>载入修改</button>
            <button className="btn btn-sm btn-danger" disabled={busy} onClick={() => remove(b)}>删除</button>
          </span>
        ),
      },
    ],
    [busy],
  )

  const logRows = logs.data?.logs ?? []
  const logCols = useMemo<Column<CallbackLogRow>[]>(
    () => [
      { key: 't', header: '时间', render: (r) => <span className="num muted" style={{ fontSize: 12 }}>{fmtMs(r.updatedAtMs ?? r.createdAtMs)}</span> },
      { key: 'kind', header: '类型', render: (r) => <span className="tag">{r.kind}</span> },
      { key: 'cmd', header: '指令', render: (r) => <span className="mono muted">{r.commandId || '—'}</span> },
      { key: 'status', header: '投递', render: (r) => <Glyph {...stateGlyph(r.status)} /> },
      { key: 'att', header: '重试', num: true, render: (r) => r.attempts ?? 0 },
      { key: 'err', header: '错误', render: (r) => <span className="muted mono" style={{ fontSize: 11.5 }}>{r.lastError || '—'}</span> },
    ],
    [],
  )

  return (
    <div>
      <div className="page-head">
        <h2>回调投递</h2>
        <span className="page-sub">重试 1/2/4s,第 4 次入死信</span>
        <span className="spacer" />
        <Freshness lastAt={logs.lastAt} onRefresh={logs.refresh} />
      </div>

      <div className="panel">
        <div className="panel-title">投递目标绑定(按机器人 × 回调类型)</div>
        <div className="field-row">
          <div className="field">
            <label>机器人 ID(robotId)</label>
            <input value={robotId} onChange={(e) => setRobotId(e.target.value)} placeholder="robotId" className="mono" />
          </div>
          <div className="field">
            <label>回调类型</label>
            <select value={type} onChange={(e) => setType(Number(e.target.value))}>
              {CALLBACK_TYPES.map(([t, name]) => (
                <option key={t} value={t}>
                  {name}({t})
                </option>
              ))}
            </select>
          </div>
        </div>
        <div className="field">
          <label>回调 URL</label>
          <input value={url} onChange={(e) => setUrl(e.target.value)} placeholder="http://127.0.0.1:9000/callback" className="mono" />
          <div className="field-hint">
            默认仅 loopback 接收器可投递(安全边界);外发需服务端 -allow-nonloopback-callback 显式放行。
            签名密钥由服务端启动参数 -callback-secret 设定,不在此页填写。
          </div>
        </div>
        <div style={{ display: 'flex', gap: 8 }}>
          <button className="btn btn-primary" disabled={busy} onClick={save}>
            {exists ? '更新绑定' : '新增绑定'}
          </button>
          <button className="btn" disabled={busy} onClick={test}>发探测</button>
        </div>
        <div className="field-hint" style={{ marginTop: 8 }}>
          保存时服务端会先探测目标(须以 200 + application/json 应答,3s 超时),探测不过不落库。
        </div>
        {probe && <pre className="codeblock">{probe}</pre>}
      </div>

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">已绑定({bindings.length})</div>
        <DataTable columns={cols} rows={bindings} loading={cfg.loading} rowKey={(b) => `${b.robotId}|${b.type}`} emptyHint="尚无绑定;在上方填 robotId、类型与 URL 后新增" />
        {cfg.error && <div className="notice is-fault">绑定列表读取失败:{cfg.error.message}</div>}
      </div>

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">投递日志</div>
        <DataTable columns={logCols} rows={logRows} loading={logs.loading} rowKey={(r, i) => `${r.id ?? i}`} emptyHint="尚无投递记录" />
      </div>
    </div>
  )
}
