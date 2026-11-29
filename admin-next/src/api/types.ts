// 管理面 API 领域类型 —— 契约源:server/internal/admin(admin.go Register 路由
// + console.go 等各 handler 的 writeJSON 形状)。
// 2026-11-27 契约对齐:此前多个次要面用「宽松类型」承接(rows??queue 之类的双键兜底),
// 实际键名与字段读错时界面静默显示空表或「—」。现按服务端 json tag 逐面收紧;
// 键名以 handler 源码为准,标注出处。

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

/** 指令事件轨迹行(console.go handleCommandDetail 的 events 投影):edge=E01…E18 边沿名。 */
export interface CommandEvent {
  edge?: string
  fromState?: string
  toState?: string
  event?: string
  detail?: string
  atMs?: number
  [k: string]: unknown
}

export interface CommandResultRow {
  id?: number
  kind?: string
  status?: string
  attempts?: number
  lastError?: string
  payload?: unknown
  createdAtMs?: number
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
  results?: CommandResultRow[]
  terminalState?: string
  /** 详情接口不直接下发;由 results 中最近一条 exec_result 的 payload.errorCode 推导(与列表口径同源) */
  errorCode?: number | null
  lastError?: string
  createdAtMs?: number
  dispatchedAtMs?: number
  ackDeadlineMs?: number
  terminalAtMs?: number
  epoch?: number
  seq?: number
  [k: string]: unknown
}

export interface CatalogEntry {
  type: number
  name: string
  group?: string
  risk?: string
  required?: string[]
  /** 服务端目录以 JSON **文本**下发示例参数(53 条全部为字符串);消费方须自行解析。 */
  example?: Record<string, unknown> | string
  status?: string
  rawMsg?: string
  runtimeAvailable?: boolean
  runtimeReason?: string
  [k: string]: unknown
}

/** 审批项(admin.go approvalItem):**扁平** type/target,没有嵌套的 command 对象。 */
export interface ApprovalRow {
  approvalId: string
  tenant?: string
  actor?: string
  target?: string
  type?: number
  riskClass?: string
  status: string
  approver?: string
  reason?: string
  recurring?: boolean
  createdAtMs?: number
  decidedAtMs?: number
  [k: string]: unknown
}

/** 队列行(console.go handleQueueList):列表键是 `queue`;排队行没有 state 字段。 */
export interface QueueRow {
  commandId: string
  target?: string
  type?: number
  riskClass?: string
  position?: number
  createdAtMs?: number
  revision?: number
  sortKey?: number
  batchId?: string
  childKey?: string
  [k: string]: unknown
}

/** cron 任务行(cron_admin.go adminCronJobRow);列表键是 `jobs`。 */
export interface CronJob {
  jobId: string
  name?: string
  target?: string
  type?: number
  cronExpr?: string
  riskClass?: string
  approvalId?: string
  enabled: boolean
  lastFireMs?: number
  lastCommandId?: string
  timezone?: string
  nextFireLocal?: string
  lastResult?: string
  nextFireMs?: number
  createdAtMs?: number
  [k: string]: unknown
}

/** 批次列表行(batches_admin.go handleBatchesList):名称键是 `note`,行数是 `rowCount`;
 * status 是行级终态推导的投影:open | submitted | closed。 */
export interface BatchRow {
  batchId: string
  note?: string
  status?: 'open' | 'submitted' | 'closed' | string
  rowCount?: number
  createdAtMs?: number
  [k: string]: unknown
}

/** 回调绑定行(console.go adminCallbackRow);列表键是 `callbacks`。 */
export interface CallbackBinding {
  robotId: string
  target?: string
  type: number
  typeName?: string
  callbackUrl: string
  enabled?: boolean
  [k: string]: unknown
}

/** 回调 type 枚举(镜像 console.go adminCallbackTypeNames:0/1/5/6/11;名称以服务端为准)。 */
export const CALLBACK_TYPES: ReadonlyArray<readonly [number, string]> = [
  [0, '群二维码回调'],
  [1, '指令结果回调'],
  [5, '机器人上线回调'],
  [6, '机器人下线回调'],
  [11, '消息回调'],
]

/** 回调探测响应(console.go handleCallbackTest)。 */
export interface CallbackProbe {
  url?: string
  reachable?: boolean
  message?: string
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
  httpStatus?: number | null
  [k: string]: unknown
}

/** 执行轨迹行(console.go handleExecutionLogs);列表键是 `events`,没有 state 字段。 */
export interface ExecutionLogRow {
  id?: number
  commandId?: string
  target?: string
  type?: number
  riskClass?: string
  edge?: string
  fromState?: string
  toState?: string
  event?: string
  detail?: string
  atMs?: number
  [k: string]: unknown
}

/** 审计行(console.go handleAuditLogs);列表键是 `entries`,操作者键是 `subject`。 */
export interface AuditLogRow {
  id?: number
  kind?: string
  subject?: string
  detail?: string
  atMs?: number
  [k: string]: unknown
}

/** 令牌投影行(console.go handleTokensList);列表键是 `tokens`。 */
export interface TokenRow {
  hashPrefix8?: string
  robotId?: string
  scope?: string
  tenant?: string
  status?: string
  createdMs?: number
  tokenScope?: string
  valid?: boolean
  expiresMs?: number | null
  lastUsedMs?: number
  rotatedFrom?: string
  [k: string]: unknown
}

/** 轮换响应(token_rotate.go):新令牌原文**仅此一次**返回。 */
export interface RotatedToken {
  token: string
  robotId?: string
  tenant?: string
  scope?: string
  createdMs?: number
  rotatedFrom?: string
  expiresMs?: number
}

export interface ServerVersion {
  version?: string
  revision?: string
  buildTime?: string
  [k: string]: unknown
}

/** 配对码签发响应(admin.go pairingCodeResponse):没有 expiresInMs。 */
export interface PairingCodeIssued {
  pairingCode?: string
  expiresAt?: number
  ttlSeconds?: number
  [k: string]: unknown
}

/** guard 限流策略(console.go handleSettings 的 guard 节)。 */
export interface GuardSettings {
  l1WindowSeconds: number
  l1MaxPerTx: number
  whitelistDefaultDeny: boolean
  source?: string
  configState?: unknown
  [k: string]: unknown
}

/** PUT /settings/guard 只收这三个字段(服务端拒未知字段)。 */
export type GuardSettingsBody = Pick<GuardSettings, 'l1WindowSeconds' | 'l1MaxPerTx' | 'whitelistDefaultDeny'>

export interface SettingsSnapshot {
  guard?: GuardSettings
  breaker?: Record<string, unknown>
  encryption?: Record<string, unknown>
  eventCallbacks?: Record<string, unknown>
  deviceConfigs?: Array<Record<string, unknown>>
  counts?: Record<string, number>
  [k: string]: unknown
}

/** SR-11 外链资源域名白名单行(server/internal/admin/file_domains.go fileDomainItem);
 * GET /settings/file-domains 按域名排序,空列表为 []。 */
export interface FileDomainRow {
  domain: string
  addedBy?: string
  addedAtMs?: number
}

/** GET /message-observations/grants/context?target=(message_capture.go CaptureApprovalContext)。 */
export interface CaptureGrantContext {
  target?: string
  policy?: string
  enabled?: boolean
  expectedOwner?: { realm?: string; incarnation?: string; robotId?: string }
  expectedCallback?: { id?: number; version?: number }
  maxValidUntil?: number
  supportedCaptureModes?: string[]
  [k: string]: unknown
}

/** 宽松 JSON 对象(服务端扩展字段透传) */
export type Loose = Record<string, unknown>
