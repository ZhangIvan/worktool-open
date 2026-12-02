// 指令台账:过滤 + 分页 + 详情抽屉(E01→E18 轨迹)+ 下发面板(目录驱动参数表单)。
// 2026-11-27 契约对齐:事件轨迹的标签用服务端的边沿名 edge(此前读 code/state → 显示成序号);
// 设备执行码由 results 里的 exec_result 推导(见 endpoints.getCommandDetail)。
import { Fragment, useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import {
  getCatalog,
  getCommandDetail,
  getCommandQueryItem,
  getCommandQueryItems,
  getCommandQueryResult,
  getCommandQueryResultBody,
  getCommands,
  getRisk,
  resolveCommand,
  submitCommand,
} from '../api/endpoints'
import { ApiError } from '../api/client'
import type { CatalogEntry, CommandDetail, CommandItem } from '../api/types'
import { useAuth } from '../state/auth'
import { usePolling } from '../state/live'
import { cmdLabel, cmdName, requiredText, riskText, stateText, useCatalog } from '../state/catalog'
import { DataTable, Drawer, Freshness, Glyph, Pager } from '../ui/kit'
import type { Column } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { errMessage, fmtMs, shortId, stateGlyph } from '../ui/util'

const LIMIT = 25

/** 服务端支持单值查询结果留存的类型集合(query_retention.go / extended_query_results.go)。 */
export const SINGLE_QUERY_RETENTION_TYPES = new Set([239, 503, 505, 506, 507, 514])

interface QueryResultRecord {
  commandId?: string
  target?: string
  type?: number
  mode?: string
  policyVersion?: number
  firstAdmit?: number
  bodyExpires?: number
  terminalAt?: number
  dedupExpires?: number
  dataState?: string
  deliveryState?: string
  httpStatus?: number
  nextAttempt?: number
  body?: unknown
}

interface MultiQueryItemRow {
  resultItemIndex: number
  dataState?: string
  deliveryState?: string
  itemOutcome?: string
  bodyAvailable?: boolean
  bodyBytes?: number
  firstAdmit?: number
  bodyExpires?: number
  body?: unknown
}

interface MultiQueryPageData {
  commandId?: string
  target?: string
  type?: number
  queryResultVersion?: number
  expectedItems?: number | null
  receivedItems?: number
  transportComplete?: boolean
  coverage?: string
  missingIndexes?: number[]
  items?: MultiQueryItemRow[]
  nextOffset?: number | null
}

function apiErrInfo(e: unknown): { status?: number; code?: string; message: string } {
  if (e instanceof ApiError) {
    return { status: e.status, code: e.code, message: e.message }
  }
  return { message: errMessage(e) }
}

function riskTagClass(riskClass: string): string {
  const r = riskClass.toUpperCase()
  if (r === 'L2' || r === 'L3') return 'tag tag-fault'
  if (r === 'L1') return 'tag tag-warn'
  return 'tag'
}

export function SubmitPanel({ onDone }: { onDone: () => void }) {
  const toast = useToast()
  const cat = useCatalog()
  const [entries, setEntries] = useState<CatalogEntry[] | null>(null)
  const [target, setTarget] = useState('')
  const [type, setType] = useState<number | ''>('')
  const [dryRun, setDryRun] = useState(true)
  const [paramsText, setParamsText] = useState('{}')
  const [busy, setBusy] = useState(false)
  const [result, setResult] = useState<string | null>(null)
  const [riskState, setRiskState] = useState<{
    loading: boolean
    riskClass: string | null
    error: string | null
  }>({ loading: false, riskClass: null, error: null })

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

  // 选中指令类型变化时实时向服务端查询风险分级(GET /api/v1/admin/risk/{type})。
  useEffect(() => {
    if (type === '' || !Number.isInteger(type)) {
      setRiskState({ loading: false, riskClass: null, error: null })
      return
    }
    let cancelled = false
    setRiskState({ loading: true, riskClass: null, error: null })
    getRisk(String(type))
      .then((r) => {
        if (cancelled) return
        const rc = typeof r?.riskClass === 'string' && r.riskClass ? r.riskClass : null
        if (rc) {
          setRiskState({ loading: false, riskClass: rc, error: null })
        } else {
          setRiskState({ loading: false, riskClass: null, error: '服务端未返回 riskClass' })
        }
      })
      .catch((e) => {
        if (cancelled) return
        setRiskState({ loading: false, riskClass: null, error: errMessage(e) })
      })
    return () => {
      cancelled = true
    }
  }, [type])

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
      {type !== '' && (
        <div data-testid="submit-risk-live" style={{ marginBottom: 12 }}>
          {riskState.loading && <div className="field-hint">实时风险分级：查询中…</div>}
          {riskState.error && (
            <div className="notice is-fault" role="status" data-testid="submit-risk-error" style={{ marginBottom: 0 }}>
              实时风险分级查询失败：{riskState.error}
            </div>
          )}
          {riskState.riskClass && (
            <>
              <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
                <span className="field-hint">实时风险分级</span>
                <span
                  className={riskTagClass(riskState.riskClass)}
                  data-testid="submit-risk-badge"
                  data-risk={riskState.riskClass}
                >
                  {riskState.riskClass} · {riskText(cat, riskState.riskClass)}
                </span>
              </div>
              {riskState.riskClass === 'L2' && (
                <div className="notice is-warn" role="status" data-testid="submit-risk-l2-notice" style={{ marginTop: 8, marginBottom: 0 }}>
                  高风险指令（L2）：提交后不会直接执行，需审批令牌决议后方可放行。
                </div>
              )}
            </>
          )}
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

export function QueryResultSection({ commandId, target }: { commandId: string; target: string }) {
  const [meta, setMeta] = useState<QueryResultRecord | null>(null)
  const [loading, setLoading] = useState(true)
  const [err, setErr] = useState<{ status?: number; code?: string; message: string } | null>(null)
  const [nonce, setNonce] = useState(0)

  const [bodyOpen, setBodyOpen] = useState(false)
  const [bodyLoading, setBodyLoading] = useState(false)
  const [hasBody, setHasBody] = useState(false)
  const [bodyData, setBodyData] = useState<unknown>(null)
  const [bodyErr, setBodyErr] = useState<string | null>(null)
  const bodyReqId = useRef(0)

  useEffect(() => {
    bodyReqId.current += 1
    setMeta(null)
    setErr(null)
    setBodyOpen(false)
    setBodyLoading(false)
    setHasBody(false)
    setBodyData(null)
    setBodyErr(null)
  }, [commandId, target])

  useEffect(() => {
    let stop = false
    setLoading(true)
    setErr(null)
    getCommandQueryResult(commandId, target)
      .then((r) => {
        if (stop) return
        setMeta((r ?? {}) as QueryResultRecord)
        setLoading(false)
      })
      .catch((e) => {
        if (stop) return
        setErr(apiErrInfo(e))
        setLoading(false)
      })
    return () => {
      stop = true
    }
  }, [commandId, target, nonce])

  const loadBody = async () => {
    const reqId = ++bodyReqId.current
    setBodyOpen(true)
    setBodyLoading(true)
    setBodyErr(null)
    try {
      const r = (await getCommandQueryResultBody(commandId, target)) as QueryResultRecord
      if (bodyReqId.current !== reqId) return
      setMeta((prev) => ({ ...(prev ?? {}), ...r }))
      const present = r !== null && typeof r === 'object' && 'body' in r && r.body !== undefined && r.body !== null
      setHasBody(present)
      setBodyData(present ? r.body : null)
    } catch (e) {
      if (bodyReqId.current !== reqId) return
      const info = apiErrInfo(e)
      setBodyErr(info.code ? `${info.code}：${info.message}` : info.message)
      setHasBody(false)
      setBodyData(null)
    } finally {
      if (bodyReqId.current === reqId) setBodyLoading(false)
    }
  }

  const disabledErr = err && (err.status === 503 || err.code === 'QUERY_RETENTION_DISABLED')
  const notRetained = meta?.dataState === 'not_retained'

  return (
    <div className="panel" data-testid="query-result-section" style={{ marginTop: 16 }}>
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 8 }}>
        <div className="panel-title" style={{ margin: 0 }}>查询结果留存</div>
        <button
          type="button"
          className="btn btn-sm btn-ghost"
          data-testid="query-result-refresh"
          disabled={loading}
          onClick={() => setNonce((n) => n + 1)}
        >
          {loading ? '读取中…' : '刷新'}
        </button>
      </div>

      {loading && !meta && !err && <div className="field-hint">读取留存元数据中…</div>}

      {disabledErr && (
        <div className="notice" role="status" data-testid="query-result-disabled" style={{ marginBottom: 0 }}>
          服务端未开启查询结果留存（503 {err.code ?? 'QUERY_RETENTION_DISABLED'}）：{err.message}
        </div>
      )}

      {err && !disabledErr && (
        <div className="notice is-fault" role="status" data-testid="query-result-error" style={{ marginBottom: 0 }}>
          留存元数据读取失败{err.code ? `（${err.code}）` : ''}：{err.message}
        </div>
      )}

      {meta && !err && (
        <>
          <dl className="kv">
            <dt>数据状态</dt>
            <dd className="mono" data-testid="query-result-data-state">{meta.dataState ?? '—'}</dd>
            <dt>投递状态</dt>
            <dd className="mono" data-testid="query-result-delivery-state">{meta.deliveryState ?? '—'}</dd>
            {meta.mode ? (
              <>
                <dt>留存模式</dt>
                <dd className="mono">
                  {meta.mode}
                  {meta.policyVersion ? ` (v${meta.policyVersion})` : ''}
                </dd>
              </>
            ) : null}
            {meta.firstAdmit ? (
              <>
                <dt>首次接纳</dt>
                <dd>{fmtMs(meta.firstAdmit)}</dd>
              </>
            ) : null}
            {meta.bodyExpires ? (
              <>
                <dt>正文过期</dt>
                <dd>{fmtMs(meta.bodyExpires)}</dd>
              </>
            ) : null}
            {meta.terminalAt ? (
              <>
                <dt>留存终态</dt>
                <dd>{fmtMs(meta.terminalAt)}</dd>
              </>
            ) : null}
            {meta.httpStatus ? (
              <>
                <dt>回调 HTTP</dt>
                <dd className="mono">{String(meta.httpStatus)}</dd>
              </>
            ) : null}
          </dl>

          {notRetained && (
            <div className="field-hint" data-testid="query-result-not-retained" style={{ marginTop: 8 }}>
              当前无留存记录（未写入留存或非留存指令）。
            </div>
          )}

          <div style={{ display: 'flex', gap: 8, alignItems: 'center', marginTop: 10 }}>
            <button
              type="button"
              className="btn btn-sm"
              data-testid="query-result-load-body"
              disabled={bodyLoading || notRetained}
              title={notRetained ? '当前无留存记录，无法加载正文' : undefined}
              onClick={() => void loadBody()}
            >
              {bodyLoading ? '加载正文中…' : bodyOpen ? '重新加载正文' : '加载正文'}
            </button>
            {bodyOpen && (
              <button
                type="button"
                className="btn btn-sm btn-ghost"
                data-testid="query-result-hide-body"
                onClick={() => setBodyOpen(false)}
              >
                收起正文
              </button>
            )}
          </div>

          {bodyOpen && (
            <div style={{ marginTop: 10 }}>
              {bodyLoading && <div className="field-hint">正在向服务端按需加载正文…</div>}
              {bodyErr && (
                <div className="notice is-fault" role="status" data-testid="query-result-body-error" style={{ marginBottom: 0 }}>
                  正文加载失败：{bodyErr}
                </div>
              )}
              {!bodyLoading && !bodyErr && hasBody && (
                <pre className="codeblock" data-testid="query-result-body" style={{ maxHeight: 280, overflowY: 'auto' }}>
                  {JSON.stringify(bodyData, null, 2)}
                </pre>
              )}
              {!bodyLoading && !bodyErr && !hasBody && (
                <div className="field-hint" data-testid="query-result-body-empty">
                  服务端未返回正文（可能已过期或清理，dataState={meta.dataState ?? '—'}）。
                </div>
              )}
            </div>
          )}
        </>
      )}
    </div>
  )
}

interface MultiItemBodyState {
  open: boolean
  loading: boolean
  loaded: boolean
  hasBody: boolean
  body?: unknown
  dataState?: string
  bodyAvailable?: boolean
  error?: string
}

export function MultiQueryItemsSection({
  commandId,
  target,
  pageSize = 20,
}: {
  commandId: string
  target: string
  pageSize?: number
}) {
  const [offset, setOffset] = useState(0)
  const [page, setPage] = useState<MultiQueryPageData | null>(null)
  const [loading, setLoading] = useState(true)
  const [err, setErr] = useState<{ status?: number; code?: string; message: string } | null>(null)
  const [nonce, setNonce] = useState(0)
  const [expanded, setExpanded] = useState<Record<number, MultiItemBodyState>>({})
  const scopeVersion = useRef(0)

  useEffect(() => {
    scopeVersion.current += 1
    setOffset(0)
    setPage(null)
    setErr(null)
    setExpanded({})
  }, [commandId, target])

  useEffect(() => {
    let stop = false
    setLoading(true)
    setErr(null)
    getCommandQueryItems(commandId, target, { limit: pageSize, offset })
      .then((r) => {
        if (stop) return
        setPage((r ?? {}) as MultiQueryPageData)
        setLoading(false)
      })
      .catch((e) => {
        if (stop) return
        setErr(apiErrInfo(e))
        setLoading(false)
      })
    return () => {
      stop = true
    }
  }, [commandId, target, offset, pageSize, nonce])

  const fetchItemBody = async (itemIndex: number) => {
    const ver = scopeVersion.current
    setExpanded((prev) => ({
      ...prev,
      [itemIndex]: {
        open: true,
        loading: true,
        loaded: prev[itemIndex]?.loaded ?? false,
        hasBody: prev[itemIndex]?.hasBody ?? false,
        body: prev[itemIndex]?.body,
      },
    }))
    try {
      const r = (await getCommandQueryItem(commandId, itemIndex, target)) as unknown as MultiQueryItemRow
      if (scopeVersion.current !== ver) return
      const present = r !== null && typeof r === 'object' && 'body' in r && r.body !== undefined && r.body !== null
      setExpanded((prev) => ({
        ...prev,
        [itemIndex]: {
          open: true,
          loading: false,
          loaded: true,
          hasBody: present,
          body: present ? r.body : undefined,
          dataState: r?.dataState,
          bodyAvailable: r?.bodyAvailable,
        },
      }))
    } catch (e) {
      if (scopeVersion.current !== ver) return
      const info = apiErrInfo(e)
      setExpanded((prev) => ({
        ...prev,
        [itemIndex]: {
          open: true,
          loading: false,
          loaded: false,
          hasBody: false,
          error: info.code ? `${info.code}：${info.message}` : info.message,
        },
      }))
    }
  }

  const toggleItemBody = (itemIndex: number) => {
    const cur = expanded[itemIndex]
    if (cur?.open) {
      setExpanded((prev) => ({ ...prev, [itemIndex]: { ...cur, open: false } }))
      return
    }
    if (cur?.loaded && !cur.error) {
      setExpanded((prev) => ({ ...prev, [itemIndex]: { ...cur, open: true } }))
      return
    }
    void fetchItemBody(itemIndex)
  }

  const disabledErr = err && (err.status === 503 || err.code === 'QUERY_RETENTION_DISABLED')
  const notFoundErr = err && (err.status === 404 || err.code === 'NOT_FOUND')
  const items = Array.isArray(page?.items) ? page!.items! : []
  const missing = Array.isArray(page?.missingIndexes) ? page!.missingIndexes! : []
  const hasPrev = offset > 0
  const hasNext = typeof page?.nextOffset === 'number'

  return (
    <div className="panel" data-testid="multi-query-section" style={{ marginTop: 16 }}>
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 8 }}>
        <div className="panel-title" style={{ margin: 0 }}>多项查询留存 (508)</div>
        <button
          type="button"
          className="btn btn-sm btn-ghost"
          data-testid="multi-query-refresh"
          disabled={loading}
          onClick={() => setNonce((n) => n + 1)}
        >
          {loading ? '读取中…' : '刷新'}
        </button>
      </div>

      {loading && !page && !err && <div className="field-hint">读取多项留存列表中…</div>}

      {disabledErr && (
        <div className="notice" role="status" data-testid="multi-query-disabled" style={{ marginBottom: 0 }}>
          服务端未开启查询结果留存（503 {err.code ?? 'QUERY_RETENTION_DISABLED'}）：{err.message}
        </div>
      )}

      {notFoundErr && (
        <div className="notice" role="status" data-testid="multi-query-not-found" style={{ marginBottom: 0 }}>
          暂无多项留存元数据（404 {err.code ?? 'NOT_FOUND'}）：{err.message}
        </div>
      )}

      {err && !disabledErr && !notFoundErr && (
        <div className="notice is-fault" role="status" data-testid="multi-query-error" style={{ marginBottom: 0 }}>
          读取失败{err.code ? `（${err.code}）` : ''}：{err.message}
        </div>
      )}

      {page && !err && (
        <>
          <dl className="kv" style={{ marginBottom: 10 }}>
            <dt>已收 / 预期</dt>
            <dd className="mono" data-testid="multi-query-counts">
              {String(page.receivedItems ?? 0)} / {page.expectedItems === null || page.expectedItems === undefined ? '未知' : String(page.expectedItems)}
            </dd>
            <dt>传输完整</dt>
            <dd>{page.transportComplete ? '是' : '否'}</dd>
            <dt>覆盖声明</dt>
            <dd className="mono">{page.coverage ?? '—'}</dd>
            {missing.length > 0 && (
              <>
                <dt>缺口序号</dt>
                <dd className="mono" data-testid="multi-query-missing" style={{ color: 'var(--warn)' }}>
                  {missing.join(', ')}
                </dd>
              </>
            )}
          </dl>

          {items.length === 0 ? (
            <div className="field-hint" data-testid="multi-query-empty">暂无分项留存记录。</div>
          ) : (
            <div style={{ overflowX: 'auto' }}>
              <table className="ledger" data-testid="multi-query-table">
                <thead>
                  <tr>
                    <th className="num">序号</th>
                    <th>结果</th>
                    <th>数据态</th>
                    <th>投递态</th>
                    <th className="num">字节</th>
                    <th>正文</th>
                  </tr>
                </thead>
                <tbody>
                  {items.map((it) => {
                    const st = expanded[it.resultItemIndex]
                    return (
                      <Fragment key={it.resultItemIndex}>
                        <tr data-testid={`multi-item-row-${it.resultItemIndex}`}>
                          <td className="num">#{it.resultItemIndex}</td>
                          <td className="mono">{it.itemOutcome ?? '—'}</td>
                          <td className="mono">{it.dataState ?? '—'}</td>
                          <td className="mono">{it.deliveryState ?? '—'}</td>
                          <td className="num">{it.bodyBytes ?? 0}</td>
                          <td>
                            <button
                              type="button"
                              className="btn btn-sm"
                              data-testid={`multi-item-body-btn-${it.resultItemIndex}`}
                              disabled={st?.loading}
                              onClick={() => toggleItemBody(it.resultItemIndex)}
                            >
                              {st?.loading ? '加载中…' : st?.open ? '收起正文' : '查看正文'}
                            </button>
                          </td>
                        </tr>
                        {st?.open && (
                          <tr data-testid={`multi-item-body-row-${it.resultItemIndex}`}>
                            <td colSpan={6}>
                              {st.loading && <div className="field-hint">正在加载分项 #{it.resultItemIndex} 正文…</div>}
                              {st.error && (
                                <div className="notice is-fault" style={{ marginBottom: 0 }}>
                                  <span>加载失败：{st.error}</span>
                                  <button
                                    type="button"
                                    className="btn btn-sm btn-ghost"
                                    style={{ marginLeft: 8 }}
                                    onClick={() => void fetchItemBody(it.resultItemIndex)}
                                  >
                                    重试
                                  </button>
                                </div>
                              )}
                              {!st.loading && !st.error && st.hasBody && (
                                <pre className="codeblock" style={{ margin: 0, maxHeight: 240, overflowY: 'auto' }}>
                                  {JSON.stringify(st.body, null, 2)}
                                </pre>
                              )}
                              {!st.loading && !st.error && !st.hasBody && (
                                <div className="field-hint">
                                  服务端未返回正文（bodyAvailable={String(st.bodyAvailable ?? it.bodyAvailable ?? false)}，dataState={st.dataState ?? it.dataState ?? '—'}）。
                                </div>
                              )}
                            </td>
                          </tr>
                        )}
                      </Fragment>
                    )
                  })}
                </tbody>
              </table>
            </div>
          )}

          <div className="pager" data-testid="multi-query-pager" style={{ marginTop: 10 }}>
            <span className="num">
              {items.length === 0 ? '0' : `${offset + 1}–${offset + items.length}`} / 已收 {page.receivedItems ?? items.length}
            </span>
            <button
              type="button"
              className="btn btn-sm"
              data-testid="multi-query-prev"
              disabled={loading || !hasPrev}
              onClick={() => setOffset((o) => Math.max(0, o - pageSize))}
            >
              上一页
            </button>
            <button
              type="button"
              className="btn btn-sm"
              data-testid="multi-query-next"
              disabled={loading || !hasNext}
              onClick={() => {
                if (typeof page.nextOffset === 'number') setOffset(page.nextOffset)
              }}
            >
              下一页
            </button>
          </div>
        </>
      )}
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
          {d.target && typeof d.type === 'number' && SINGLE_QUERY_RETENTION_TYPES.has(d.type) && (
            <QueryResultSection commandId={commandId} target={String(d.target)} />
          )}
          {d.target && d.type === 508 && (
            <MultiQueryItemsSection commandId={commandId} target={String(d.target)} />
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
