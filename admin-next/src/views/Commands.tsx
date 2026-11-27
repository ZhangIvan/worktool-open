// 指令台账:过滤 + 分页 + 详情抽屉(E01→E18 轨迹)+ 下发面板(目录驱动参数表单)。
// 2026-11-27 契约对齐:事件轨迹的标签用服务端的边沿名 edge(此前读 code/state → 显示成序号);
// 设备执行码由 results 里的 exec_result 推导(见 endpoints.getCommandDetail)。
import { useCallback, useEffect, useMemo, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { getCatalog, getCommandDetail, getCommands, resolveCommand, submitCommand } from '../api/endpoints'
import type { CatalogEntry, CommandDetail, CommandItem } from '../api/types'
import { useAuth } from '../state/auth'
import { usePolling } from '../state/live'
import { cmdLabel, cmdName, requiredText, riskText, stateText, useCatalog } from '../state/catalog'
import { DataTable, Drawer, Freshness, Glyph, Pager } from '../ui/kit'
import type { Column } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { errMessage, fmtMs, shortId, stateGlyph } from '../ui/util'

const LIMIT = 25

function SubmitPanel({ onDone }: { onDone: () => void }) {
  const toast = useToast()
  const cat = useCatalog()
  const [entries, setEntries] = useState<CatalogEntry[] | null>(null)
  const [target, setTarget] = useState('')
  const [type, setType] = useState<number | ''>('')
  const [dryRun, setDryRun] = useState(true)
  const [paramsText, setParamsText] = useState('{}')
  const [busy, setBusy] = useState(false)
  const [result, setResult] = useState<string | null>(null)

  useEffect(() => {
    getCatalog()
      .then((c) => {
        const list = c.commands ?? []
        setEntries(list)
        if (list.length > 0) setType(list[0].type)
      })
      .catch((e) => toast.say(`目录拉取失败:${errMessage(e)}`, 'fault'))
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  const selected = useMemo(() => (entries ?? []).find((c) => c.type === type) ?? null, [entries, type])

  const onPick = (t: number) => {
    setType(t)
    const e = (entries ?? []).find((c) => c.type === t)
    setParamsText(JSON.stringify(exampleObject(e?.example), null, 2))
  }

  const submit = async () => {
    let params: unknown
    try {
      params = JSON.parse(paramsText || '{}')
    } catch {
      toast.say('参数不是合法 JSON', 'fault')
      return
    }
    if (!isParamsObject(params)) {
      toast.say('参数必须是 JSON 对象(不能是字符串/数组/被二次编码的 JSON 文本)', 'fault')
      return
    }
    if (!target.trim()) {
      toast.say('目标(deviceId)必填', 'fault')
      return
    }
    setBusy(true)
    setResult(null)
    try {
      const r = await submitCommand({ target: target.trim(), type: Number(type), params, dryRun })
      setResult(JSON.stringify(r, null, 2))
      toast.say(dryRun ? '已提交(dry-run)' : '已提交')
      onDone()
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  // 目录按分组聚合成 optgroup,让"找指令"变成找事做而不是猜编号
  const grouped = useMemo(() => {
    const g = new Map<string, CatalogEntry[]>()
    for (const e of entries ?? []) {
      const key = e.group ?? '其他'
      if (!g.has(key)) g.set(key, [])
      g.get(key)!.push(e)
    }
    return [...g.entries()]
  }, [entries])

  return (
    <div className="panel">
      <div className="panel-title">下发指令</div>
      <div className="field-row">
        <div className="field">
          <label>目标设备 ID</label>
          <input value={target} onChange={(e) => setTarget(e.target.value)} placeholder="deviceId" className="mono" />
        </div>
        <div className="field">
          <label>指令(服务端目录 {entries?.length ?? '…'} 条)</label>
          <select value={type} onChange={(e) => onPick(Number(e.target.value))}>
            {grouped.map(([group, items]) => (
              <optgroup key={group} label={group}>
                {items.map((c) => (
                  <option key={c.type} value={c.type}>
                    {c.name}({c.type}
                    {c.risk ? ` · ${c.risk}` : ''})
                  </option>
                ))}
              </optgroup>
            ))}
          </select>
          {!entries && <div className="field-hint">目录加载中…</div>}
        </div>
      </div>
      {selected && (
        <div className="field-hint" style={{ marginTop: -6, marginBottom: 10 }}>
          {selected.name}
          {selected.risk ? `;${riskText(cat, selected.risk)}` : ''}
          {selected.required && selected.required.length > 0 ? `;必填参数:${selected.required.join(', ')}` : ''}
        </div>
      )}
      <div className="field">
        <label>参数 JSON</label>
        <textarea rows={5} value={paramsText} onChange={(e) => setParamsText(e.target.value)} className="mono" spellCheck={false} />
      </div>
      <div style={{ display: 'flex', gap: 10, alignItems: 'center' }}>
        <label style={{ display: 'flex', gap: 6, alignItems: 'center', fontSize: 12.5 }}>
          <input type="checkbox" checked={dryRun} onChange={(e) => setDryRun(e.target.checked)} />
          dry-run(只预览步骤,不执行动作)
        </label>
        <span className="spacer" style={{ flex: 1 }} />
        <button className="btn btn-primary" disabled={busy || type === ''} onClick={submit}>
          {busy ? '提交中…' : '提交'}
        </button>
      </div>
      {result && <pre className="codeblock">{result}</pre>}
    </div>
  )
}

function DetailDrawer({ commandId, onClose }: { commandId: string; onClose: () => void }) {
  const cat = useCatalog()
  const auth = useAuth()
  const toast = useToast()
  const [d, setD] = useState<CommandDetail | null>(null)
  const [err, setErr] = useState<string | null>(null)
  const [nonce, setNonce] = useState(0)
  // E15 人工裁决面板状态
  const [basis, setBasis] = useState('')
  const [resolving, setResolving] = useState(false)

  useEffect(() => {
    let stop = false
    const load = () =>
      getCommandDetail(commandId)
        .then((x) => !stop && (setD(x), setErr(null)))
        .catch((e) => !stop && setErr(errMessage(e)))
    void load()
    const t = setInterval(load, 5000)
    return () => {
      stop = true
      clearInterval(t)
    }
  }, [commandId, nonce])

  const events = Array.isArray(d?.events) ? d!.events : []
  const unknown = d?.state === 'execution_unknown'
  const evidence = Array.isArray(d?.results) ? d!.results!.length : 0

  // E15:execution_unknown→failed(approver 令牌;依据必填入审计;解除同类冻结)。
  const resolve = async () => {
    if (!auth.approverToken) {
      toast.say('未持审批令牌:到登录页填 approver 令牌(管理令牌不能裁决)', 'fault')
      return
    }
    setResolving(true)
    try {
      const r = await resolveCommand(commandId, basis.trim(), auth.approverToken)
      toast.say(`已裁决为 ${String(r.state ?? 'failed')}(E15,审计已留)`)
      setBasis('')
      setNonce((n) => n + 1)
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setResolving(false)
    }
  }

  return (
    <Drawer title={`指令 ${shortId(commandId, 10)}`} onClose={onClose}>
      {err && <div className="notice is-fault">{err}</div>}
      {!d && !err && <div className="skel" style={{ height: 120 }} />}
      {d && (
        <>
          <div style={{ display: 'flex', gap: 10, alignItems: 'center', marginBottom: 12, flexWrap: 'wrap' }}>
            <Glyph {...stateGlyph(d.terminalState || d.state)} />
            {d.dryRun && <span className="tag is-dry">dry-run</span>}
            {d.riskClass ? <span className="tag">{riskText(cat, String(d.riskClass))}</span> : null}
            <span className="tag">{cmdLabel(cat, d.type)}</span>
          </div>
          {(() => {
            const name = cmdName(cat, d.type as number)
            const req = requiredText(cat, d.type as number)
            if (!name && !req) return null
            return (
              <div className="kv" style={{ marginBottom: 12 }}>
                {name && (<><dt>指令</dt><dd style={{ fontFamily: 'var(--font-ui)' }}>{name}</dd></>)}
                {req && (<><dt>必填参数</dt><dd>{req}</dd></>)}
              </div>
            )
          })()}
          <dl className="kv">
            <dt>指令 ID</dt>
            <dd>{commandId}</dd>
            <dt>目标</dt>
            <dd>{String(d.target ?? '—')}</dd>
            <dt>创建</dt>
            <dd>{fmtMs(d.createdAtMs)}</dd>
            <dt>下发</dt>
            <dd>{d.dispatchedAtMs ? fmtMs(d.dispatchedAtMs) : '—(未下发)'}</dd>
            <dt>纪元 / 序号</dt>
            <dd className="mono">
              {String(d.epoch ?? '—')} / {String(d.seq ?? '—')}
            </dd>
            <dt>终态</dt>
            <dd>{fmtMs(d.terminalAtMs)} {stateText(cat, d.terminalState)}</dd>
            {d.errorCode !== undefined && d.errorCode !== null && (
              <>
                <dt>设备执行码</dt>
                <dd style={{ color: 'var(--fault)' }}>{String(d.errorCode)}</dd>
              </>
            )}
            {d.lastError ? (
              <>
                <dt>最后错误</dt>
                <dd style={{ color: 'var(--fault)' }}>{String(d.lastError)}</dd>
              </>
            ) : null}
          </dl>
          <div className="panel-title" style={{ marginTop: 18 }}>事件轨迹</div>
          {events.length === 0 ? (
            <div className="field-hint">暂无事件(轨迹随执行推进,5s 节拍刷新)</div>
          ) : (
            <ul className="trail">
              {events.map((ev, i) => {
                // 服务端事件行是 {edge, fromState, toState, event, detail, atMs}(console.go handleCommandDetail);
                // 此前读 code/state → 标签退化成序号 E1、E2…,迁移与失败态都看不出来。
                const code = String(ev.edge ?? ev.event ?? `E${i + 1}`)
                const at = typeof ev.atMs === 'number' ? fmtMs(ev.atMs) : ''
                const move = ev.fromState || ev.toState ? `${stateText(cat, ev.fromState)} → ${stateText(cat, ev.toState)}` : ''
                const fault = /fail|reject|error|dead|timeout/i.test(`${code} ${ev.event ?? ''} ${ev.toState ?? ''}`)
                return (
                  <li key={i} className={fault ? 'fault' : ''} data-edge={code}>
                    <span className="t">{at}</span>
                    <span className="node" aria-hidden />
                    <span className="what">
                      <b className="mono">{code}</b>
                      {move ? <span className="sub">{move}</span> : null}
                      {ev.detail ? <span className="sub">{String(ev.detail)}</span> : null}
                    </span>
                  </li>
                )
              })}
            </ul>
          )}
          {unknown && (
            <div className="panel" style={{ marginTop: 16 }}>
              <div className="panel-title">人工裁决(E15)</div>
              {evidence > 0 ? (
                <div className="notice is-warn">
                  该指令已有 {evidence} 条持久结果证据:不得人工定性,须等结果对账(E12/E14)落地。
                </div>
              ) : (
                <>
                  <div className="field-hint" style={{ marginBottom: 8 }}>
                    执行未知且无持久证据时,可裁决为<b>失败</b>:落终态、留审计(裁决人/依据),并解除同风险级冻结(FR-53)。
                    只能裁为失败——无证据不得定性成功;须审批令牌(管理令牌不能裁决)。
                  </div>
                  <div className="field">
                    <label>裁决依据(必填,入审计;≤512 字)</label>
                    <textarea
                      rows={2}
                      value={basis}
                      onChange={(e) => setBasis(e.target.value.slice(0, 512))}
                      className="mono"
                      spellCheck={false}
                      placeholder="例:派发进死 socket,端侧 journal 零证据;事故台账 incident-…md"
                    />
                  </div>
                  <div style={{ display: 'flex', gap: 10, alignItems: 'center' }}>
                    {!auth.approverToken && <span className="field-hint">未持审批令牌:本面板只读</span>}
                    <span className="spacer" style={{ flex: 1 }} />
                    <button
                      className="btn btn-danger"
                      disabled={resolving || !auth.approverToken || !basis.trim()}
                      onClick={resolve}
                    >
                      {resolving ? '裁决中…' : '裁决为失败(E15)'}
                    </button>
                  </div>
                </>
              )}
            </div>
          )}
          <div className="panel-title" style={{ marginTop: 18 }}>载荷</div>
          <pre className="codeblock">{JSON.stringify(d.payload ?? {}, null, 2)}</pre>
        </>
      )}
    </Drawer>
  )
}

export default function Commands() {
  const [params, setParams] = useSearchParams()
  const cat = useCatalog()
  const [state, setState] = useState('')
  const [targetF, setTargetF] = useState('')
  const [typeF, setTypeF] = useState('')
  const [offset, setOffset] = useState(0)
  const [focus, setFocus] = useState<string | null>(params.get('focus'))

  const load = useCallback(
    () => getCommands({ state: state || undefined, target: targetF || undefined, type: typeF || undefined, limit: LIMIT, offset }),
    [state, targetF, typeF, offset],
  )
  const poll = usePolling(load, 10000)
  const rows = poll.data?.commands ?? []

  useEffect(() => {
    const f = params.get('focus')
    if (f) setFocus(f)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [params])

  const cols = useMemo<Column<CommandItem>[]>(
    () => [
      { key: 'id', header: '指令', render: (r) => <span className="mono">{shortId(r.commandId, 10)}</span> },
      {
        key: 'type',
        header: '指令类型',
        render: (r) => (
          <div>
            <b>{cmdName(cat, r.type) ?? '未知指令'}</b>
            <div className="cell-sub mono">{r.type}</div>
          </div>
        ),
      },
      { key: 'target', header: '目标', render: (r) => <span className="mono muted">{shortId(r.target, 10)}</span> },
      { key: 'state', header: '状态', render: (r) => {
        const g = stateGlyph(r.terminalState || r.state)
        return (
          <span style={{ display: 'inline-flex', gap: 6, alignItems: 'center' }}>
            <Glyph cls={g.cls} label={stateText(cat, r.terminalState || r.state)} />
            {r.dryRun && <span className="tag is-dry">dry-run</span>}
          </span>
        )
      } },
      { key: 'risk', header: '风险', render: (r) => riskText(cat, r.riskClass) },
      { key: 'ec', header: '执行码', num: true, render: (r) => (r.errorCode === null || r.errorCode === undefined ? '—' : <span style={{ color: 'var(--fault)' }}>{r.errorCode}</span>) },
      { key: 'created', header: '创建', render: (r) => <span className="num muted" style={{ fontSize: 12 }}>{fmtMs(r.createdAtMs)}</span> },
      { key: 'term', header: '终态时间', render: (r) => <span className="num muted" style={{ fontSize: 12 }}>{r.terminalAtMs ? fmtMs(r.terminalAtMs) : '—'}</span> },
    ],
    [cat],
  )

  return (
    <div>
      <div className="page-head">
        <h2>指令台账</h2>
        <span className="page-sub">时间倒序</span>
        <span className="spacer" />
        <Freshness lastAt={poll.lastAt} onRefresh={poll.refresh} />
      </div>

      <div className="filterbar">
        <span className="fb-label">状态</span>
        <select value={state} onChange={(e) => { setState(e.target.value); setOffset(0) }}>
          <option value="">全部</option>
          <option value="queued">已入队</option>
          <option value="dispatching">下发中</option>
          <option value="execution_unknown">待核(执行未知)</option>
          <option value="succeeded">成功</option>
          <option value="failed">失败</option>
        </select>
        <span className="fb-label">指令</span>
        <select value={typeF} onChange={(e) => { setTypeF(e.target.value); setOffset(0) }} style={{ maxWidth: 260 }}>
          <option value="">全部类型</option>
          {(function groups() {
            const g = new Map<string, CatalogEntry[]>()
            for (const c of cat?.commands ?? []) {
              const key = c.group ?? '其他'
              if (!g.has(key)) g.set(key, [])
              g.get(key)!.push(c)
            }
            return [...g.entries()].map(([group, items]) => (
              <optgroup key={group} label={group}>
                {items.map((c) => (
                  <option key={c.type} value={String(c.type)}>{c.name}({c.type})</option>
                ))}
              </optgroup>
            ))
          })()}
        </select>
        <span className="fb-label">目标</span>
        <input value={targetF} onChange={(e) => { setTargetF(e.target.value); setOffset(0) }} placeholder="deviceId" style={{ width: 180 }} className="mono" />
      </div>

      <DataTable
        columns={cols}
        rows={rows}
        loading={poll.loading}
        rowKey={(r) => r.commandId}
        onRowClick={(r) => setFocus(r.commandId)}
        emptyHint="没有匹配的指令;清除过滤或提交新指令"
      />
      <Pager offset={offset} limit={LIMIT} total={poll.data?.total} onPage={setOffset} />

      <div className="section-gap" />
      <SubmitPanel onDone={poll.refresh} />

      {focus && <DetailDrawer commandId={focus} onClose={() => { setFocus(null); if (params.get('focus')) params.delete('focus'); setParams(params, { replace: true }) }} />}
    </div>
  )
}

// 目录示例参数的归一化：服务端以 JSON 文本下发（example 为字符串）。2026-11-26 无头浏览器 E2E 发现：
// 此前直接 JSON.stringify(e.example) 把字符串又编码一层 → 参数框里是 ""{\"type\":513}""
// → 提交体 params 成了字符串 → 服务端 400 INVALID_BODY（界面提交任何带示例的指令都失败）。
export function exampleObject(example: unknown): Record<string, unknown> {
  let v: unknown = example
  for (let i = 0; i < 2 && typeof v === 'string'; i++) {
    try {
      v = JSON.parse(v)
    } catch {
      return {}
    }
  }
  return isParamsObject(v) ? v : {}
}

function isParamsObject(v: unknown): v is Record<string, unknown> {
  return !!v && typeof v === 'object' && !Array.isArray(v)
}
