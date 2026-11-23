// 66 条管理路由的端点函数(R8-C2 契约层)。
// 分组注释与 server/internal/admin/admin.go Register() 一一对应;字段以 types.ts 为准。
import { api } from './client'
import type {
  ApprovalRow,
  AuditLogRow,
  BatchRow,
  CallbackConfig,
  CallbackLogRow,
  CatalogEntry,
  CommandDetail,
  CommandItem,
  CronJob,
  Device,
  ExecutionLogRow,
  Loose,
  Overview,
  PairingCodeIssued,
  QueueRow,
  ServerVersion,
  SettingsSnapshot,
  TokenRow,
} from './types'

const B = '/api/v1/admin'

// —— 概览与元数据 ——
export const getOverview = () => api<Overview>(`${B}/overview`)
export const getServerVersion = () => api<ServerVersion>(`${B}/server-version`)
export const getCatalog = () => api<{ commands: CatalogEntry[]; statusLegend?: Record<string, string>; riskLegend?: Record<string, string> } & Loose>(`${B}/catalog`)

// —— 设备面 ——
export const getDevices = () => api<{ devices: Device[]; count: number }>(`${B}/devices`)
export const deviceAction = (deviceId: string, action: 'pause' | 'resume' | 'unbind') =>
  api<Loose>(`${B}/devices/${deviceId}/${action}`, { method: 'POST' })
export const issuePairingCode = (body?: Loose) =>
  api<PairingCodeIssued>(`${B}/pairing-codes`, { method: 'POST', body: body ?? {} })
export const putDeviceRuntimeWindow = (deviceId: string, body: Loose) =>
  api<Loose>(`${B}/settings/device/${deviceId}/runtime-window`, { method: 'PUT', body })

// —— 指令面 ——
export type CommandQuery = {
  state?: string
  type?: string
  target?: string
  limit?: number
  offset?: number
  dryRun?: string
}
export const getCommands = (q: CommandQuery = {}) =>
  api<{ commands: CommandItem[]; total?: number; count?: number } & Loose>(`${B}/commands`, { query: q })
export const getCommandDetail = (commandId: string) => api<CommandDetail>(`${B}/commands/${commandId}`)
export const getCommandQueryResult = (commandId: string) =>
  api<Loose>(`${B}/commands/${commandId}/query-result`)
export const getCommandQueryItems = (commandId: string, q: { limit?: number; offset?: number } = {}) =>
  api<Loose>(`${B}/commands/${commandId}/query-items`, { query: q })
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
export const getQueue = (q: { target?: string } = {}) => api<{ rows?: QueueRow[] } & Loose>(`${B}/queue`, { query: q })
export const queuePriority = (commandId: string) =>
  api<Loose>(`${B}/queue/${commandId}/priority`, { method: 'POST' })
export const queueRemove = (commandId: string) => api<Loose>(`${B}/queue/${commandId}`, { method: 'DELETE' })
export const queueClear = (target?: string) =>
  api<Loose>(`${B}/queue`, { method: 'DELETE', query: target ? { target } : undefined })
export const getQueueClears = () => api<Loose>(`${B}/queue/clears`)

// —— 审批面(approver 令牌决议,结构性消灭自批)——
export const getApprovals = (q: { status?: string } = {}) =>
  api<{ rows?: ApprovalRow[]; approvals?: ApprovalRow[] } & Loose>(`${B}/approvals`, { query: q })
export const decideApproval = (approvalId: string, decision: 'approve' | 'reject', reason?: string, approverToken?: string) =>
  api<Loose>(`${B}/approvals/${approvalId}/decision`, {
    method: 'POST',
    bearer: approverToken,
    body: { decision, reason },
  })

// —— 定时任务 ——
export const getCronJobs = () => api<{ jobs?: CronJob[]; rows?: CronJob[] } & Loose>(`${B}/cron-jobs`)
export const createCronJob = (body: Loose) => api<Loose>(`${B}/cron-jobs`, { method: 'POST', body })
export const previewCronJob = (q: { cronExpr?: string; timezone?: string }) =>
  api<Loose>(`${B}/cron-jobs/preview`, { query: q })
export const updateCronJob = (jobId: string, body: Loose) => api<Loose>(`${B}/cron-jobs/${jobId}`, { method: 'PUT', body })
export const setCronJobEnabled = (jobId: string, enabled: boolean) =>
  api<Loose>(`${B}/cron-jobs/${jobId}/enabled`, { method: 'POST', body: { enabled } })
export const deleteCronJob = (jobId: string) => api<Loose>(`${B}/cron-jobs/${jobId}`, { method: 'DELETE' })

// —— 批次 ——
export const getBatches = () => api<{ rows?: BatchRow[]; batches?: BatchRow[] } & Loose>(`${B}/batches`)
export const getBatch = (batchId: string) => api<BatchRow>(`${B}/batches/${batchId}`)
export const submitBatch = (batchId: string) => api<Loose>(`${B}/batches/${batchId}/submit`, { method: 'POST' })
export const cancelBatch = (batchId: string) => api<Loose>(`${B}/batches/${batchId}/cancel`, { method: 'POST' })

// —— 回调 ——
export const getCallbacks = () => api<CallbackConfig | { rows?: CallbackConfig[] } & Loose>(`${B}/callbacks`)
export const saveCallbacks = (body: Loose, method: 'POST' | 'PUT' = 'PUT') =>
  api<Loose>(`${B}/callbacks`, { method, body })
export const testCallback = () => api<Loose>(`${B}/callbacks/test`, { method: 'POST' })
export const getCallbackLogs = (q: { status?: string } = {}) =>
  api<{ rows?: CallbackLogRow[]; logs?: CallbackLogRow[] } & Loose>(`${B}/callbacks/logs`, { query: q })

// —— 日志 / 审计 ——
export const getExecutionLogs = (q: { commandId?: string; target?: string; limit?: number; offset?: number } = {}) =>
  api<{ rows?: ExecutionLogRow[]; events?: ExecutionLogRow[] } & Loose>(`${B}/logs/executions`, { query: q })
export const getAuditLogs = (q: { kind?: string; limit?: number; offset?: number } = {}) =>
  api<{ rows?: AuditLogRow[]; entries?: AuditLogRow[] } & Loose>(`${B}/logs/audit`, { query: q })
export const auditExportUrl = (format: 'jsonl' | 'csv') => `${B}/audit/export?format=${format}`

// —— 采集观测(message-observations)——
export const getObservations = (q: Loose = {}) => api<Loose>(`${B}/message-observations`, { query: q })
export const getObservationBody = (eventId: string) => api<Loose>(`${B}/message-observations/${eventId}/body`)
export const getCaptureGrants = () => api<Loose>(`${B}/message-observations/grants`)
export const createCaptureGrant = (body: Loose) =>
  api<Loose>(`${B}/message-observations/grants`, { method: 'POST', body })
export const revokeCaptureGrant = (grantId: string) =>
  api<Loose>(`${B}/message-observations/grants/${grantId}`, { method: 'DELETE' })

// —— 设置 / 治理 ——
export const getSettings = () => api<SettingsSnapshot>(`${B}/settings`)
export const putGuardSettings = (body: Loose) => api<Loose>(`${B}/settings/guard`, { method: 'PUT', body })
export const putEncryptionSettings = (body: Loose) =>
  api<Loose>(`${B}/settings/encryption`, { method: 'PUT', body })
export const putEventCallbackSettings = (body: Loose) =>
  api<Loose>(`${B}/settings/event-callbacks`, { method: 'PUT', body })
export const resetBreaker = () => api<Loose>(`${B}/breaker/reset`, { method: 'POST' })
export const putBreakerSettings = (body: Loose) => api<Loose>(`${B}/settings/breaker`, { method: 'PUT', body })
export const getRisk = (type: string) => api<Loose>(`${B}/risk/${type}`)
export const getWhitelist = () => api<Loose>(`${B}/whitelist`)
export const whitelistOp = (method: 'POST' | 'DELETE', body?: Loose) =>
  api<Loose>(`${B}/whitelist`, { method, body })
export const getTokens = () => api<{ rows?: TokenRow[]; tokens?: TokenRow[] } & Loose>(`${B}/tokens`)
export const rotateToken = (prefix: string) => api<Loose>(`${B}/tokens/${prefix}/rotate`, { method: 'POST' })

// —— 机器人注册表 ——
export const getRobots = () => api<Loose>(`${B}/robots`)
export const putRobotBinding = (robotId: string, body: Loose) =>
  api<Loose>(`${B}/robots/${robotId}/binding`, { method: 'POST', body })
export const deleteRobotBinding = (robotId: string) =>
  api<Loose>(`${B}/robots/${robotId}/binding`, { method: 'DELETE' })
