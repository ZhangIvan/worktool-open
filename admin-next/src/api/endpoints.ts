// 管理路由的端点函数(R8-C2 契约层)。
// 分组注释与 server/internal/admin/admin.go Register() 一一对应。
// 2026-11-27 契约对齐:此前次要面靠「双键兜底 + 宽松类型」承接,列表键与写入体字段
// 读错时界面只是静默显示空表/「—」或必然 400。现按各 handler 的解码结构与 writeJSON
// 形状逐面收紧:列表键 queue / jobs / batches / callbacks / logs / events / entries /
// tokens / approvals;写入体字段名与必填项见各函数注释(出处=handler 源码)。
import { api, apiText } from './client'
import type {
  ApprovalRow,
  AuditLogRow,
  BatchRow,
  CallbackBinding,
  CallbackLogRow,
  CallbackProbe,
  CaptureGrantContext,
  CatalogEntry,
  CommandDetail,
  CommandItem,
  CommandResultRow,
  CronJob,
  Device,
  ExecutionLogRow,
  FileDomainRow,
  GuardSettingsBody,
  Loose,
  Overview,
  PairingCodeIssued,
  QueueRow,
  RotatedToken,
  ServerVersion,
  SettingsSnapshot,
  TokenRow,
} from './types'

const B = '/api/v1/admin'

// —— 概览与元数据 ——
export const getOverview = () => api<Overview>(`${B}/overview`)
/** 以指定令牌核验(登录门先核验后落盘;不读取也不改写已存令牌)。 */
export const getOverviewWith = (token: string) => api<Overview>(`${B}/overview`, { bearer: token })
export const getServerVersion = () => api<ServerVersion>(`${B}/server-version`)
export const getCatalog = () => api<{ commands: CatalogEntry[]; statusLegend?: Record<string, string>; riskLegend?: Record<string, string> } & Loose>(`${B}/catalog`)

// —— 设备面 ——
export const getDevices = () => api<{ devices: Device[]; count: number }>(`${B}/devices`)
export const deviceAction = (deviceId: string, action: 'pause' | 'resume' | 'unbind') =>
  api<Loose>(`${B}/devices/${deviceId}/${action}`, { method: 'POST' })
/** POST /pairing-codes:请求体无参数(空体或无字段对象);响应 {pairingCode, expiresAt, ttlSeconds}。 */
export const issuePairingCode = () => api<PairingCodeIssued>(`${B}/pairing-codes`, { method: 'POST' })
export const putDeviceRuntimeWindow = (deviceId: string, body: Loose) =>
  api<Loose>(`${B}/settings/device/${deviceId}/runtime-window`, { method: 'PUT', body })

// —— 指令面 ——
export type CommandQuery = {
  state?: string
  type?: string
  target?: string
  limit?: number
  offset?: number
}
export const getCommands = (q: CommandQuery = {}) =>
  api<{ commands: CommandItem[]; total?: number; count?: number } & Loose>(`${B}/commands`, { query: q })
// 服务端详情为嵌套形态 {command:{…}, events:[…], results:[…]}(console.go handleCommandDetail)。
// 2026-11-26 无头浏览器 E2E 发现:此前把嵌套响应原样当成 CommandDetail 返回,详情抽屉读的
// d.state / d.target / d.createdAtMs / d.type 全是 undefined → 字段一律显示「—」,且
// `unknown = d.state === 'execution_unknown'` 恒假 → E15 人工裁决面板永不出现。
// 这里拍平为抽屉使用的形态;对已是扁平的响应同样成立。
// 2026-11-27:不再靠「值里哪个像指令」的启发式挑内层对象,直接取 `command` 键;
// 设备执行码由 results 中最近一条 exec_result 的 payload.errorCode 推导(详情接口不直接下发)。
export const getCommandDetail = async (commandId: string): Promise<CommandDetail> => {
  const raw = await api<Loose>(`${B}/commands/${commandId}`)
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return raw as unknown as CommandDetail
  const nested = raw.command
  const inner = (
    nested && typeof nested === 'object' && !Array.isArray(nested) ? nested : raw
  ) as Record<string, unknown>
  const events = (Array.isArray(raw.events) ? raw.events : inner.events) as CommandDetail['events'] | undefined
  const results = (Array.isArray(raw.results) ? raw.results : inner.results) as CommandResultRow[] | undefined
  let errorCode: number | null | undefined
  let lastError: string | undefined
  for (const r of results ?? []) {
    const p = r?.payload
    // 与列表 handleCommands 的口径同源:携带数字码的行参与「最新」竞争,0 显式表示成功 → null,
    // 不携带码的行不改变已得值。
    if (r?.kind === 'exec_result' && p && typeof p === 'object' && 'errorCode' in p) {
      const code = Number(p.errorCode)
      errorCode = Number.isFinite(code) && code !== 0 ? code : null
    }
    if (typeof r?.lastError === 'string' && r.lastError !== '') lastError = r.lastError
  }
  const own = inner.commandId
  return {
    ...inner,
    commandId: typeof own === 'string' && own !== '' ? own : commandId,
    events,
    results,
    errorCode,
    lastError,
  } as CommandDetail
}
export const getCommandQueryResult = (commandId: string, target: string) =>
  api<Loose>(`${B}/commands/${commandId}/query-result`, { query: { target } })
export const getCommandQueryItems = (commandId: string, target: string, q: { limit?: number; offset?: number } = {}) =>
  api<Loose>(`${B}/commands/${commandId}/query-items`, { query: { target, ...q } })
export interface SubmitCommandBody {
  target: string
  type: number
  params?: Record<string, unknown>
  dryRun?: boolean
  idempotencyKey?: string
  [k: string]: unknown
}
export const submitCommand = (body: SubmitCommandBody) =>
  api<Loose & { commandId?: string; approvalId?: string }>(`${B}/commands`, { method: 'POST', body })

// —— 人工裁决(E15):execution_unknown→failed。approver 令牌(裁决人≠申请主体);
// 服务端只接受零持久证据行,且只允许裁为失败(无证据不得定性成功)。——
export const resolveCommand = (commandId: string, basis: string, approverToken?: string) =>
  api<Loose & { commandId?: string; edge?: string; state?: string; adjudicator?: string }>(`${B}/commands/${commandId}/resolve`, {
    method: 'POST',
    bearer: approverToken,
    body: { resolution: 'failed', basis },
  })

// —— 队列面 ——
/** GET /queue:列表键是 `queue`(console.go handleQueueList),返回全部目标的排队指令。 */
export const getQueue = () => api<{ queue?: QueueRow[]; count?: number } & Loose>(`${B}/queue`)
export const queuePriority = (commandId: string) =>
  api<Loose>(`${B}/queue/${commandId}/priority`, { method: 'POST' })
export const queueRemove = (commandId: string) =>
  api<Loose>(`${B}/queue/${commandId}`, { method: 'DELETE' })
/** DELETE /queue 是**按目标**清空:?target= 必填,缺省 400 INVALID_TARGET(console.go handleQueueClear)。 */
export const queueClear = (target: string) =>
  api<Loose>(`${B}/queue`, { method: 'DELETE', query: { target } })
/** 清队记录对账同样必填 ?target=;空记录 = 没有服务端清队证据。 */
export const getQueueClears = (target: string) => api<Loose>(`${B}/queue/clears`, { query: { target } })

// —— 审批面(approver 令牌决议,结构性消灭自批)——
/** GET /approvals?status=:列表键是 `approvals`;项是**扁平**的 type/target(admin.go approvalItem)。 */
export const getApprovals = (q: { status?: string } = {}) =>
  api<{ approvals?: ApprovalRow[]; status?: string; count?: number } & Loose>(`${B}/approvals`, { query: q })
export const decideApproval = (approvalId: string, decision: 'approve' | 'reject', reason?: string, approverToken?: string) =>
  api<Loose>(`${B}/approvals/${approvalId}/decision`, {
    method: 'POST',
    bearer: approverToken,
    body: { decision, reason },
  })

// —— 定时任务 ——
export const getCronJobs = () => api<{ jobs?: CronJob[]; count?: number } & Loose>(`${B}/cron-jobs`)
/**
 * 创建(cron_admin.go handleCronJobCreate):{name, target, type, params|payload, cronExpr,
 * timezone?, approvalId?, actor?, idempotencyKey?};无 riskClass(恒按类型分级)。
 * 载荷合成与单发指令同式:{type:N, ...params}。
 */
export const createCronJob = (body: {
  name: string
  target: string
  type: number
  params?: Record<string, unknown>
  cronExpr: string
  timezone?: string
  approvalId?: string
}) => api<Loose>(`${B}/cron-jobs`, { method: 'POST', body })
/** 预览只收 ?expr=&limit=(服务端不认 cronExpr/timezone 参数)。 */
export const previewCronJob = (q: { expr: string; limit?: number }) =>
  api<Loose>(`${B}/cron-jobs/preview`, { query: q })
export const updateCronJob = (jobId: string, body: Loose) =>
  api<Loose>(`${B}/cron-jobs/${jobId}`, { method: 'PUT', body })
export const setCronJobEnabled = (jobId: string, enabled: boolean) =>
  api<Loose>(`${B}/cron-jobs/${jobId}/enabled`, { method: 'POST', body: { enabled } })
export const deleteCronJob = (jobId: string) =>
  api<Loose>(`${B}/cron-jobs/${jobId}`, { method: 'DELETE' })

// —— 批次 ——
export const getBatches = () => api<{ batches?: BatchRow[]; count?: number; total?: number } & Loose>(`${B}/batches`)
export const getBatch = (batchId: string) => api<Loose>(`${B}/batches/${batchId}`)
export const submitBatch = (batchId: string) =>
  api<Loose>(`${B}/batches/${batchId}/submit`, { method: 'POST' })
export const cancelBatch = (batchId: string) =>
  api<Loose>(`${B}/batches/${batchId}/cancel`, { method: 'POST' })

// —— 回调(按机器人绑定;console.go handleCallbacks*)——
/** GET /callbacks:列表键是 `callbacks`,每行 {robotId, target, type, typeName, callbackUrl, enabled}。 */
export const getCallbacks = () => api<{ callbacks?: CallbackBinding[]; count?: number } & Loose>(`${B}/callbacks`)
/**
 * POST = 新增/覆盖同 (robotId, type);PUT = 仅更新已存在。
 * 请求体恰为 {robotId, type, callBackUrl}(DisallowUnknownFields;没有密钥字段——
 * 签名密钥是服务端启动参数 -callback-secret)。目标须以 200 + application/json 应答探测;
 * 默认仅 loopback,外网须服务端 -allow-nonloopback-callback 放行。
 */
export const bindCallback = (body: { robotId: string; type: number; callBackUrl: string }, method: 'POST' | 'PUT') =>
  api<Loose>(`${B}/callbacks`, { method, body })
/** DELETE /callbacks?robotId=&type= */
export const deleteCallback = (robotId: string, type: number) =>
  api<Loose>(`${B}/callbacks`, { method: 'DELETE', query: { robotId, type } })
/** 探测不落库;请求体 {callBackUrl}(与绑定同口径:200 + application/json,3s 超时)。 */
export const testCallback = (callBackUrl: string) =>
  api<CallbackProbe>(`${B}/callbacks/test`, { method: 'POST', body: { callBackUrl } })
export const getCallbackLogs = (q: { status?: string } = {}) =>
  api<{ logs?: CallbackLogRow[]; count?: number } & Loose>(`${B}/callbacks/logs`, { query: q })

// —— 日志 / 审计 ——
/** 执行轨迹:列表键是 `events`;行里是 edge/fromState/toState/event,没有 state。 */
export const getExecutionLogs = (q: { commandId?: string; target?: string; limit?: number; offset?: number } = {}) =>
  api<{ events?: ExecutionLogRow[]; count?: number } & Loose>(`${B}/logs/executions`, { query: q })
/** 审计台账:列表键是 `entries`;操作者键是 `subject`。 */
export const getAuditLogs = (q: { kind?: string; limit?: number; offset?: number } = {}) =>
  api<{ entries?: AuditLogRow[]; count?: number } & Loose>(`${B}/logs/audit`, { query: q })
/**
 * 审计导出(jsonl/csv):服务端只认 Authorization 头(admin.go authenticateBearer),
 * 浏览器原生 <a href> 带不上令牌(此前恒 401)→ 经 fetch 取正文,界面侧再落成下载。
 */
export const auditExport = (format: 'jsonl' | 'csv') => apiText(`${B}/audit/export?format=${format}`, { timeoutMs: 60000 })

// —— 采集观测(message-observations;均须 ?target=,未启用时 503)——
export const getObservations = (q: Loose = {}) => api<Loose>(`${B}/message-observations`, { query: q })
export const getObservationBody = (eventId: string, target: string) =>
  api<Loose>(`${B}/message-observations/${eventId}/body`, { query: { target } })
export const getCaptureGrants = (target: string) => api<Loose>(`${B}/message-observations/grants`, { query: { target } })
/** 授权上下文:当前可信归属 + 已登记的 type11 接收器 + validUntil 上限(建授权的模板来源)。 */
export const getCaptureGrantContext = (target: string) =>
  api<CaptureGrantContext>(`${B}/message-observations/grants/context`, { query: { target } })
/** 建授权:字段集由 sqlite.CaptureGrantRequest 严格约束(拒未知字段),模板见 Capture.tsx。 */
export const createCaptureGrant = (body: Loose) =>
  api<Loose>(`${B}/message-observations/grants`, { method: 'POST', body })
export const revokeCaptureGrant = (grantId: string) =>
  api<Loose>(`${B}/message-observations/grants/${grantId}`, { method: 'DELETE' })

// —— 设置 / 治理 ——
export const getSettings = () => api<SettingsSnapshot>(`${B}/settings`)
/** PUT /settings/guard 只收 {l1WindowSeconds, l1MaxPerTx, whitelistDefaultDeny}(拒未知字段:
 *  GET 快照里的 source / configState 是服务端维护的投影,不得回传)。 */
export const putGuardSettings = (body: GuardSettingsBody) =>
  api<Loose>(`${B}/settings/guard`, { method: 'PUT', body })
export const putEncryptionSettings = (body: { enabled: boolean }) =>
  api<Loose>(`${B}/settings/encryption`, { method: 'PUT', body })
export const putEventCallbackSettings = (body: Loose) =>
  api<Loose>(`${B}/settings/event-callbacks`, { method: 'PUT', body })
/**
 * SR-11 外链资源域名白名单(file_domains.go handleFileDomainsList):按域名排序;空列表 = []。
 * 调度器对含 fileUrl 的指令(224/210/211/218/208/209…)校验域名 ∈ 此表,默认零域全拒
 * (FILE_DOMAIN_NOT_ALLOWED),精确或子域匹配。
 */
export const getFileDomains = () => api<{ domains: FileDomainRow[]; count?: number }>(`${B}/settings/file-domains`)
/**
 * PUT /settings/file-domains {domains}:**整体替换**(幂等)——缺席的域名被移除,新增的以 admin
 * 身份登记;相同则不写。非法域名(含 https://、端口、路径、大写)服务端 400 INVALID_FILE_DOMAIN,
 * 且一个字节都不写。响应回传完整列表 + changed/added/removed。
 */
export const putFileDomains = (domains: string[]) =>
  api<{ domains: FileDomainRow[]; count?: number; changed?: boolean; added?: string[]; removed?: string[] }>(
    `${B}/settings/file-domains`,
    { method: 'PUT', body: { domains } },
  )
export const resetBreaker = () => api<Loose>(`${B}/breaker/reset`, { method: 'POST' })
export const putBreakerSettings = (body: Loose) =>
  api<Loose>(`${B}/settings/breaker`, { method: 'PUT', body })
export const getRisk = (type: string) => api<Loose>(`${B}/risk/${type}`)
/** GET /whitelist?target=:target 必填(console.go handleWhitelist,缺省 400 INVALID_TARGET)。 */
export const getWhitelist = (target: string) =>
  api<{ target?: string; recipients?: string[] | null; count?: number } & Loose>(`${B}/whitelist`, { query: { target } })
/** POST /whitelist 体为 {target, recipient, addedBy?};DELETE /whitelist 读 query ?target=&recipient=。 */
export const whitelistOp = (
  method: 'POST' | 'DELETE',
  params: { target: string; recipient: string; addedBy?: string },
) =>
  method === 'DELETE'
    ? api<{ target?: string; recipient?: string; removed?: boolean } & Loose>(`${B}/whitelist`, {
        method: 'DELETE',
        query: { target: params.target, recipient: params.recipient },
      })
    : api<{ target?: string; recipient?: string } & Loose>(`${B}/whitelist`, {
        method: 'POST',
        body: params,
      })
export const getTokens = () => api<{ tokens?: TokenRow[]; count?: number } & Loose>(`${B}/tokens`)
/**
 * POST /tokens/{tokenHashPrefix}/rotate:前缀须为 8..64 位小写 hex(与列表的 hashPrefix8 同口径);
 * 新令牌原文**仅此一次**在响应的 token 字段返回——调用方必须当场展示给操作者。
 * admin/approver 令牌不得经此轮换(403 SCOPE_FORBIDDEN)。
 */
export const rotateToken = (tokenHashPrefix: string) =>
  api<RotatedToken>(`${B}/tokens/${tokenHashPrefix}/rotate`, { method: 'POST' })

// —— 机器人注册表(契约层已备,界面未做)——
export const getRobots = () => api<Loose>(`${B}/robots`)
export const putRobotBinding = (robotId: string, body: Loose) =>
  api<Loose>(`${B}/robots/${robotId}/binding`, { method: 'POST', body })
export const deleteRobotBinding = (robotId: string) =>
  api<Loose>(`${B}/robots/${robotId}/binding`, { method: 'DELETE' })

// —— 查询留存策略(D2;query_retention.go handleQueryRetentionSettings)——
export interface QueryRetentionConfig {
  mode: 'A' | 'B'
  version: number
  enabled: boolean
  query514Enabled?: boolean
  query508Enabled?: boolean
  query239Enabled?: boolean
  [k: string]: unknown
}
export interface PutQueryRetentionBody {
  mode: 'A' | 'B'
  expectedVersion: number
}
/** GET /settings/query-retention:未启用 D2 查询留存时服务端返回 503 QUERY_RETENTION_DISABLED。 */
export const getQueryRetentionSettings = () =>
  api<QueryRetentionConfig>(`${B}/settings/query-retention`)
/** PUT /settings/query-retention:体恰为 {mode:'A'|'B', expectedVersion:>=1}(DisallowUnknownFields);
 *  版本冲突时服务端返回 409 CONFIG_CHANGED / CONFIG_NOT_APPLIED。 */
export const putQueryRetentionSettings = (body: PutQueryRetentionBody) =>
  api<QueryRetentionConfig>(`${B}/settings/query-retention`, { method: 'PUT', body })

// —— 配置三态收敛(T3.10;config_state_admin.go handleConfigReconcile)——
export type LocalConfigDomain = 'guard' | 'encryption' | 'event_callbacks'
export interface ConfigReconcileResult {
  domain: string
  reconciled?: boolean
  replay?: boolean
  versions?: { desired?: number; persisted?: number; runtime?: number }
  runtimeStatus?: string
  [k: string]: unknown
}
/** POST /settings/{domain}/reconcile:本地域为 guard|encryption|event_callbacks;失败 409 CONFIG_RECONCILE_FAILED。 */
export const reconcileConfigDomain = (domain: LocalConfigDomain) =>
  api<ConfigReconcileResult>(`${B}/settings/${encodeURIComponent(domain)}/reconcile`, { method: 'POST' })
/** POST /robots:登记机器人(robot_registry_candidate.go handleRobotRegistry;需服务端 -enable-robot-registry)。 */
export const registerRobot = (robotId: string) =>
  api<{ robotId: string; deviceId?: string; createdMs?: number } & Loose>(`${B}/robots`, {
    method: 'POST',
    body: { robotId },
  })

// —— 机器人 OpenAPI 令牌(admin.go handleOpenAPITokens)——
export interface RobotOpenAPITokenRow {
  hashPrefix: string
  tenant: string
  status: string
  createdMs: number
  lastUsedMs?: number
}

export interface IssuedRobotOpenAPIToken {
  token: string
  robotId: string
  tenant?: string
  scope?: string
  createdMs?: number
  expiresMs?: number
  note?: string
}

export const getRobotOpenAPITokens = (robotId: string) =>
  api<{ robotId: string; tokens: RobotOpenAPITokenRow[]; count: number } & Loose>(
    `${B}/robots/${encodeURIComponent(robotId)}/openapi-tokens`,
  )

export const issueRobotOpenAPIToken = (
  robotId: string,
  body?: { tenant?: string; scope?: 'robot' | 'readonly'; expiresInMs?: number },
) =>
  api<IssuedRobotOpenAPIToken & Loose>(`${B}/robots/${encodeURIComponent(robotId)}/openapi-tokens`, {
    method: 'POST',
    body: body && Object.keys(body).length > 0 ? body : undefined,
  })

export const revokeRobotOpenAPITokens = (robotId: string) =>
  api<{ robotId: string; revoked: number } & Loose>(
    `${B}/robots/${encodeURIComponent(robotId)}/openapi-tokens`,
    { method: 'DELETE' },
  )

// —— 设备域运行时段收敛(config_state_admin.go handleConfigReconcile → 601 下发)——
export const reconcileDeviceRuntimeWindow = (deviceId: string) =>
  api<Loose>(`${B}/settings/device.${encodeURIComponent(deviceId)}.runtime_window/reconcile`, {
    method: 'POST',
  })
// —— 查询结果正文 / 508 多项单条正文(按需加载;均须 ?target=)——
export const getCommandQueryResultBody = (commandId: string, target: string) =>
  api<Loose>(`${B}/commands/${commandId}/query-result/body`, { query: { target } })
export const getCommandQueryItem = (commandId: string, itemIndex: number, target: string) =>
  api<Loose>(`${B}/commands/${commandId}/query-items/${itemIndex}`, { query: { target } })
// —— 批次建批 / 草稿行编辑删行(batches_admin.go) + 定时任务创建对账(cron_creation.go)——
export interface BatchRowDraftInput {
  childKey: string
  target: string
  type: number
  params?: Record<string, unknown>
  payload?: Record<string, unknown>
  approvalId?: string
  dryRun?: boolean
}

export interface CreateBatchBody {
  note?: string
  rows: BatchRowDraftInput[]
}

export interface UpdateBatchRowBody {
  target: string
  type: number
  params?: Record<string, unknown>
  payload?: Record<string, unknown>
  approvalId?: string
  dryRun?: boolean
}

/** 仅用于携 If-Match 乐观锁头的批次行写入(不改 client.ts,与 sendText 同错误契约)。 */
async function sendWithIfMatch<T>(
  path: string,
  opts: { method: 'PUT' | 'DELETE'; body?: unknown; ifMatch?: string; bearer?: string },
): Promise<T> {
  if (!opts.ifMatch) {
    return api<T>(path, { method: opts.method, body: opts.body, bearer: opts.bearer })
  }
  const token =
    opts.bearer ?? (typeof localStorage !== 'undefined' ? localStorage.getItem('wt-next.adminToken') : null)
  const headers: Record<string, string> = { Accept: 'application/json', 'If-Match': opts.ifMatch }
  if (token) headers['Authorization'] = `Bearer ${token}`
  if (opts.body !== undefined) headers['Content-Type'] = 'application/json'

  const ctrl = new AbortController()
  const timer = setTimeout(() => ctrl.abort(), 15000)
  let res: Response
  try {
    res = await fetch(path, {
      method: opts.method,
      headers,
      body: opts.body === undefined ? undefined : JSON.stringify(opts.body),
      signal: ctrl.signal,
    })
  } catch (err) {
    const e = Object.assign(
      new Error(
        err instanceof DOMException && err.name === 'AbortError' ? '请求超时(15s)' : `网络错误:${String(err)}`,
      ),
      {
        name: 'ApiError',
        status: 0,
        code: err instanceof DOMException && err.name === 'AbortError' ? 'TIMEOUT' : 'NETWORK',
      },
    )
    throw e
  } finally {
    clearTimeout(timer)
  }

  if (res.status === 401) {
    throw Object.assign(new Error('令牌无效或已过期'), { name: 'ApiError', status: 401, code: 'UNAUTHORIZED' })
  }
  const text = await res.text()
  if (!res.ok) {
    let parsed: unknown = undefined
    if (text) {
      try {
        parsed = JSON.parse(text)
      } catch {
        parsed = text
      }
    }
    const obj = (parsed ?? {}) as Record<string, unknown>
    const code = typeof obj.error === 'string' ? obj.error : `HTTP_${res.status}`
    const msg =
      typeof obj.message === 'string' && obj.message
        ? obj.message
        : typeof obj.detail === 'string' && obj.detail
          ? obj.detail
          : typeof parsed === 'string' && parsed
            ? parsed
            : `HTTP ${res.status}`
    throw Object.assign(new Error(msg), { name: 'ApiError', status: res.status, code, body: parsed })
  }
  if (!text) return undefined as T
  try {
    return JSON.parse(text) as T
  } catch {
    return text as unknown as T
  }
}

/** POST /batches:建批(rows 1..100 行草稿,note ≤128 字符;重复 childKey 409)。 */
export const createBatch = (body: CreateBatchBody) =>
  api<Loose & { batchId: string; status?: string; rowCount?: number }>(`${B}/batches`, { method: 'POST', body })

/** PUT /batches/{batchId}/rows/{childKey}:编辑未受理草稿行;携 draftRevision 时附 If-Match 乐观锁。 */
export const updateBatchRow = (
  batchId: string,
  childKey: string,
  body: UpdateBatchRowBody,
  draftRevision?: string,
  bearer?: string,
) =>
  sendWithIfMatch<Loose>(
    `${B}/batches/${encodeURIComponent(batchId)}/rows/${encodeURIComponent(childKey)}`,
    { method: 'PUT', body, ifMatch: draftRevision, bearer },
  )

/** DELETE /batches/{batchId}/rows/{childKey}:删除未提交草稿行;携 draftRevision 时附 If-Match 乐观锁。 */
export const deleteBatchRow = (batchId: string, childKey: string, draftRevision?: string, bearer?: string) =>
  sendWithIfMatch<Loose>(
    `${B}/batches/${encodeURIComponent(batchId)}/rows/${encodeURIComponent(childKey)}`,
    { method: 'DELETE', ifMatch: draftRevision, bearer },
  )

/** GET /cron-jobs/creation:?capabilities=1 查对账时间窗;?idempotencyKey= 查创建回执与当前任务态。 */
export const getCronCreation = (q: { capabilities?: 1; idempotencyKey?: string }) =>
  api<Loose>(`${B}/cron-jobs/creation`, { query: q })
