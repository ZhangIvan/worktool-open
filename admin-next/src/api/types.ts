// 管理面 API 领域类型 —— 契约源:server/internal/admin(admin.go Register 66 路由
// + console.go 响应形状)。字段名以服务端 writeJSON/json tag 实测为准(R8-C2);
// 次要面先以宽松类型承接,C2 对账轮收紧。

export interface Overview {
  generatedAtMs: number
  devicesTotal: number
  devicesOnline: number
  todayCommands: number
  todaySucceeded: number
  todayFailed: number
  todayErrorRate: number
  queuedCommands: number
  pendingApprovals: number
  pendingCallbacks: number
  recentCallbacks: RecentCallback[]
}

export interface RecentCallback {
  id: string
  commandId: string
  kind: string
  status: string
  attempts: number
  lastError: string
  createdAtMs: number
  updatedAtMs: number
}

export interface Device {
  deviceId: string
  robotId: string
  deviceName: string
  status: string // active | paused | ...
  online: boolean
  tokenVersion: number
  epoch: number
  pairedAtMs: number
  updatedAtMs: number
  lastSessionMs: number
  clientVersion: string
  clientVersionReportedAtMs: number
  wecomVersion: string
  wecomVersionReportedAtMs: number
}

export interface CommandItem {
  commandId: string
  target: string
  type: number
  state: string
  riskClass: string
  dryRun: boolean
  createdAtMs: number
  terminalAtMs: number
  terminalState: string
  errorCode: number | null
  lastError: string
}

export interface CommandEvent {
  // E01→E18 状态流转轨迹(服务端 events 投影;字段宽松,C2 收紧)
  code?: string
  state?: string
  atMs?: number
  detail?: string
  [k: string]: unknown
}

export interface CommandDetail {
  commandId: string
  target?: string
  type?: number
  state?: string
  riskClass?: string
  dryRun?: boolean
  payload?: unknown
  events?: CommandEvent[]
  /** outbox 结果行(exec_result/query_result…):非空=已有持久证据,E15 不可裁决 */
  results?: Array<Record<string, unknown>>
  terminalState?: string
  errorCode?: number | null
  lastError?: string
  createdAtMs?: number
  terminalAtMs?: number
  [k: string]: unknown
}

export interface CatalogEntry {
  type: number
  name: string
  group?: string
  risk?: string
  required?: string[]
  /** 服务端目录以 JSON **文本**下发示例参数（53 条全部为字符串）；消费方须自行解析。 */
  example?: Record<string, unknown> | string
  status?: string
  rawMsg?: string
  runtimeAvailable?: boolean
  runtimeReason?: string
  [k: string]: unknown
}

export interface ApprovalRow {
  approvalId: string
  command?: Record<string, unknown> | null
  riskClass?: string
  status: string
  createdAtMs?: number
  decidedAtMs?: number
  decision?: string
  reason?: string
  [k: string]: unknown
}

export interface QueueRow {
  commandId: string
  target?: string
  type?: number
  state?: string
  riskClass?: string
  createdAtMs?: number
  priority?: number
  [k: string]: unknown
}

export interface CronJob {
  jobId: string
  name?: string
  cronExpr?: string
  timezone?: string
  enabled: boolean
  command?: Record<string, unknown>
  lastFireMs?: number
  lastResult?: string
  nextFireMs?: number
  nextFireLocal?: string
  expectedNextFireMs?: number
  [k: string]: unknown
}

export interface BatchRow {
  batchId: string
  name?: string
  status?: string
  createdAtMs?: number
  total?: number
  submitted?: number
  failed?: number
  cancelled?: number
  rows?: unknown[]
  [k: string]: unknown
}

export interface CallbackConfig {
  callBackUrl?: string
  callbackUrl?: string
  idempotencyKey?: string
  pushEventCallback?: boolean
  pushImage?: boolean
  scope?: string
  [k: string]: unknown
}

export interface CallbackLogRow {
  id?: string
  commandId?: string
  kind?: string
  status?: string
  attempts?: number
  lastError?: string
  createdAtMs?: number
  updatedAtMs?: number
  [k: string]: unknown
}

export interface ExecutionLogRow {
  commandId?: string
  target?: string
  type?: number
  state?: string
  atMs?: number
  detail?: string
  [k: string]: unknown
}

export interface AuditLogRow {
  id?: string
  kind?: string
  actor?: string
  detail?: string
  atMs?: number
  [k: string]: unknown
}

export interface TokenRow {
  prefix?: string
  scope?: string
  robotId?: string
  status?: string
  createdAtMs?: number
  expiresMs?: number | null
  [k: string]: unknown
}

export interface ServerVersion {
  version?: string
  revision?: string
  buildTime?: string
  [k: string]: unknown
}

export interface PairingCodeIssued {
  pairingCode?: string
  expiresInMs?: number
  ttlSeconds?: number
  expiresAt?: string
  [k: string]: unknown
}

export interface SettingsSnapshot {
  guard?: Record<string, unknown>
  breaker?: Record<string, unknown>
  encryption?: Record<string, unknown>
  deviceConfigs?: Record<string, unknown>
  whitelistDefaultDeny?: boolean
  [k: string]: unknown
}

/** 宽松 JSON 对象(服务端扩展字段透传) */
export type Loose = Record<string, unknown>
