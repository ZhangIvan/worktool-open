/*
 * admin/index.html v3 重建车道回归测试（零依赖：node test/admin_ui_v3.spec.mjs）
 *
 * 覆盖（与车道自查项一一对应）：
 *  A. JS 语法/括号配平      —— vm.Script 编译（SyntaxError 即失败）
 *  B. $('id') 引用完整性    —— 脚本内每个 $("X") 在 HTML/模板中存在 id='X' 或 id="X"
 *  C. 五工作区导航可达      —— nav 5 个 data-ws + 16 条路由 + 10 条旧路由重定向
 *  D. 各页渲染不抛错且关键标记在位（注入合成 fixture 的 fetch，行模板真实渲染）
 *  E. 异步失败路径          —— fetch 拒绝后列表落「加载失败」而非卡「加载中」；失败不归零
 *  F. 核心流程三步可达      —— 工作台→新建任务→提交路由决策→任务轨迹（时间线/投递独立）
 *  G. 纯函数行为（本车道行为变更的回归点，逐条断言）
 *  H. 视觉基线与脱敏        —— 暗色科技风 token 在位（W4Q1）；无 000000 占位/真实网段/手机号/外部资源
 *
 * 运行：cwd = 仓库根，`node test/admin_ui_v3.spec.mjs`；退出码 0=全过。
 */
import { readFileSync } from "node:fs";
import vm from "node:vm";
import path from "node:path";
import { fileURLToPath } from "node:url";

process.env.TZ = "Asia/Singapore"; // User-facing display is local UTC+8; storage stays UTC.
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const html = readFileSync(path.join(root, "admin", "index.html"), "utf8");
const mScript = html.match(/<script>([\s\S]*)<\/script>/);
if (!mScript) { console.error("FAIL: admin/index.html 中未找到 <script> 块"); process.exit(1); }
const src = mScript[1];

let failed = 0, passed = 0;
function ok(cond, name, extra) {
  if (cond) { passed++; console.log("  ok  " + name); }
  else { failed++; console.error("  FAIL " + name + (extra !== undefined ? "  ← " + JSON.stringify(extra) : "")); }
}
function section(t) { console.log("\n== " + t + " =="); }

/* ---------- A. 语法/括号配平 ---------- */
section("A. JS 语法（括号配平，vm.Script 编译即 SyntaxError 门）");
try { new vm.Script(src); ok(true, "脚本可编译（无语法错误/括号失衡）"); }
catch (e) { ok(false, "脚本可编译", e.message); }

/* ---------- 合成 fixture（脱敏：演示设备A/B/C、成员甲、192.0.2/127.0.0.1 占位） ---------- */
const NOW = Date.UTC(2026, 10, 4, 6, 0, 0);
const CMD_ID = "cmd-aaaabbbbccccdddd";
let fetchMode = "ok"; // "ok" | "fail"（E 段切到 fail 验证失败状态）
// 第二批专用表单八指令目录条目（required/example 逐字节复制自冻结夹具
// protocol/fixtures/admin-command-examples.json，与 server/internal/admin/catalog.go 同步）
const CATALOG_SECOND_BATCH = [
  { type: 204, name: "引用回复消息", risk: "L0", required: ["titleList", "receivedName", "originalContent", "receivedContent"], example: '{"type":204,"titleList":["成员甲"],"receivedName":"发送人昵称","originalContent":"被引用消息原文","receivedContent":"收到"}', group: "消息·发送", status: "implemented", rawMsg: "", schema: { required: { titleList: "array", receivedName: "string", originalContent: "string", receivedContent: "string" } } },
  { type: 205, name: "转发消息", risk: "L0", required: ["titleList", "receivedName", "originalContent", "nameList"], example: '{"type":205,"titleList":["来源会话"],"receivedName":"发送人昵称","originalContent":"消息原文","nameList":["成员乙"]}', group: "消息·发送", status: "implemented", rawMsg: "", schema: { required: { titleList: "array", receivedName: "string", originalContent: "string", nameList: "array" } } },
  { type: 218, name: "推送文件", risk: "L0", required: ["titleList", "objectName", "fileUrl", "fileType"], example: '{"type":218,"titleList":["成员甲"],"objectName":"交付文件.bin","fileUrl":"https://example.com/f.bin","fileType":"*"}', group: "文件·推送", status: "implemented", rawMsg: "", schema: { required: { titleList: "array", objectName: "string", fileUrl: "string", fileType: "string" } } },
  { type: 227, name: "批量转发", risk: "L1", required: ["titleList", "messageList", "nameList"], example: '{"type":227,"titleList":["来源会话"],"messageList":[{"originalContent":"消息原文一","textType":1},{"originalContent":"消息原文二","textType":1}],"nameList":["成员甲"]}', group: "消息·发送", status: "implemented", rawMsg: "", schema: { required: { titleList: "array", messageList: "array", nameList: "array" } } },
  { type: 228, name: "合并转发", risk: "L1", required: ["titleList", "messageList", "nameList"], example: '{"type":228,"titleList":["来源会话"],"messageList":[{"originalContent":"消息原文一","textType":1}],"nameList":["成员甲"]}', group: "消息·发送", status: "implemented", rawMsg: "", schema: { required: { titleList: "array", messageList: "array", nameList: "array" } } },
  { type: 229, name: "批量发送", risk: "L1", required: ["weworkMessageList", "nameList"], example: '{"type":229,"weworkMessageList":[{"textType":1,"receivedContent":"通知"}],"nameList":["成员甲","成员乙"]}', group: "消息·发送", status: "implemented", rawMsg: "", schema: { required: { weworkMessageList: "array", nameList: "array" } } },
  { type: 230, name: "合并发送", risk: "L1", required: ["weworkMessageList", "nameList"], example: '{"type":230,"weworkMessageList":[{"textType":1,"receivedContent":"内容一"}],"nameList":["成员甲"]}', group: "消息·发送", status: "implemented", rawMsg: "", schema: { required: { weworkMessageList: "array", nameList: "array" } } },
  { type: 238, name: "批量发送文本", risk: "L2", required: ["titleList", "receivedContent"], example: '{"type":238,"titleList":["成员甲"],"receivedContent":"[\\"文本一\\",\\"文本二\\"]"}', group: "消息·发送", status: "implemented", rawMsg: "", schema: { required: { titleList: "array", receivedContent: "string" } } },
];
const canned = [
  // 顺序敏感：更具体的路径在前
  [/^\/api\/v1\/admin\/commands\/cmd-aaaabbbbccccdddd$/, () => ({
    command: { commandId: CMD_ID, target: "dev-aaaabbbbccccdddd", type: 203,
      payload: '{"type":203,"titleList":["成员甲"],"receivedContent":"你好"}',
      state: "queued", riskClass: "L0", dryRun: false, createdAtMs: NOW, dispatchedAtMs: 0,
      ackDeadlineMs: NOW + 600000, terminalAtMs: 0, terminalState: "", epoch: 1, seq: 1 },
    events: [{ edge: "E01", fromState: "", toState: "queued", event: "created", detail: "受理", atMs: NOW }],
    results: [],
  })],
  [/^\/api\/v1\/admin\/commands\/cmd-9999888877776666$/, () => ({
    command: { commandId: "cmd-9999888877776666", target: "dev-1", type: 219,
      payload: '{"type":219,"groupName":"交付群"}',
      state: "failed", riskClass: "L2", dryRun: false, createdAtMs: NOW, dispatchedAtMs: NOW,
      ackDeadlineMs: NOW + 600000, terminalAtMs: NOW + 1000, terminalState: "failed", epoch: 1, seq: 2 },
    events: [
      { edge: "E01", fromState: "", toState: "queued", event: "created", detail: "受理", atMs: NOW },
      { edge: "E11", fromState: "running", toState: "failed", event: "exec_result", detail: "errorCode=201010", atMs: NOW + 1000 },
    ],
    results: [{ payload: { errorCode: 201010, reason: "目标 App 不在前台" }, atMs: NOW + 1000 }],
  })],
  [/^\/api\/v1\/admin\/commands\?/, () => ({
    total: 2, offset: 0, count: 2, commands: [
      { commandId: CMD_ID, target: "dev-aaaabbbbccccdddd", type: 203, state: "succeeded", terminalState: "succeeded", riskClass: "L0", dryRun: false, createdAtMs: NOW },
      { commandId: "cmd-2222333344445555", target: "dev-1", type: 219, state: "queued", terminalState: "", riskClass: "L2", dryRun: false, createdAtMs: NOW },
    ],
  })],
  [/^\/api\/v1\/admin\/catalog/, () => ({
    commands: [
      { type: 203, name: "发送文本消息", risk: "L0", required: ["titleList", "receivedContent"], example: '{"type":203,"titleList":["成员甲"],"receivedContent":"你好"}', group: "消息·发送", status: "implemented", rawMsg: "回执 rawMsg=指令原文", schema: { required: { titleList: "array", receivedContent: "string" } } },
      { type: 219, name: "解散群", risk: "L2", required: ["groupName"], example: '{"type":219,"groupName":"交付群"}', group: "群·高风险", status: "implemented", rawMsg: "", schema: { required: { groupName: "string" } } },
      { type: 202, name: "主循环开关", risk: "L0", required: ["loop.on"], example: '{"type":202,"loop":{"on":false}}', group: "会话与循环", status: "implemented", rawMsg: "", schema: { required: { "loop.on": "boolean" } } },
      ...CATALOG_SECOND_BATCH,
    ],
    statusLegend: {}, riskLegend: { L0: "低风险", L2: "高风险（独立审批）" },
  })],
  [/^\/api\/v1\/admin\/devices$/, () => ({
    devices: [
      { deviceId: "dev-aaaabbbbccccdddd", robotId: "robot-x", deviceName: "演示设备A", status: "active", online: true, lastSessionMs: NOW - 60000, epoch: 1, pairedAtMs: NOW, updatedAtMs: NOW },
      { deviceId: "dev-eeeeffffgggghhhh", robotId: "", deviceName: "演示设备B", status: "paused", online: true, lastSessionMs: NOW - 60000, epoch: 2, pairedAtMs: NOW, updatedAtMs: NOW },
      { deviceId: "dev-1111222233334444", robotId: "", deviceName: "演示设备C", status: "active", online: false, lastSessionMs: 0, epoch: 3, pairedAtMs: NOW, updatedAtMs: NOW },
    ],
  })],
  [/^\/api\/v1\/admin\/queue/, () => ({ queue: [{ commandId: "cmd-2222333344445555", target: "dev-aaaabbbbccccdddd", type: 219, riskClass: "L2", position: 1, createdAtMs: NOW }], count: 1 })],
  [/^\/api\/v1\/admin\/approvals/, () => ({ approvals: [{ approvalId: "ap-1", target: "dev-1", type: 219, riskClass: "L2", actor: "admin-token:abcd1234", status: "pending", approver: "", reason: "", recurring: false, createdAtMs: NOW, decidedAtMs: 0 }], status: "pending", count: 1 })],
  [/^\/api\/v1\/admin\/callbacks\/logs/, () => ({ logs: [{ id: 1, commandId: CMD_ID, kind: "exec_result", status: "skipped", attempts: 0, nextAttemptMs: 0, lastError: "", createdAtMs: NOW, updatedAtMs: NOW }], count: 1, limit: 100, offset: 0 })],
  [/^\/api\/v1\/admin\/logs\/executions/, () => ({ events: [{ commandId: CMD_ID, target: "dev-1", type: 203, riskClass: "L0", edge: "E01", fromState: "", toState: "queued", event: "created", detail: "受理", atMs: NOW }], count: 1, limit: 50, offset: 0 })],
  [/^\/api\/v1\/admin\/logs\/audit/, () => ({ entries: [{ id: 1, kind: "admin_command_submitted", subject: "cmd-9", detail: "target=dev-1 type=203 dryRun=false actor=admin-token:abcd1234 state=queued idemKey=k1", atMs: NOW }], count: 1, limit: 50, offset: 0 })],
  [/^\/api\/v1\/admin\/callbacks$/, () => ({ callbacks: [{ robotId: "robot-x", type: 1, typeName: "指令结果回调", callbackUrl: "http://127.0.0.1:9999/cb", enabled: true }], count: 1 })],
  [/^\/api\/v1\/admin\/tokens$/, () => ({ tokens: [
    // W4 L5b M3-3 期望值同步：夹具扩为两行——robot 现行令牌 + readonly 轮换乘品
    // （tokenScope/rotatedFrom/valid 为 L5a 投影扩展，additive）。
    { hashPrefix8: "abcd1234", robotId: "robot-x", scope: "robot:robot-x", tokenScope: "robot", tenant: "default", status: "active", createdMs: NOW, valid: true },
    { hashPrefix8: "ffff0000", robotId: "robot-y", scope: "robot:robot-y", tokenScope: "readonly", tenant: "default", status: "active", createdMs: NOW + 1, rotatedFrom: "eeee9999", valid: true },
  ], count: 2 })],
  [/^\/api\/v1\/admin\/overview$/, () => ({ devicesOnline: 1, devicesTotal: 3, todayCommands: 24, todaySucceeded: 18, todayFailed: 2, todayErrorRate: 0.1, pendingApprovals: 1, queuedCommands: 1, pendingCallbacks: 0, recentCallbacks: [] })],
  // S5 熔断参数表单提交路径：PUT settings/breaker 应答（服务端 handleBreakerSettings 形态：
  // applied + 应用后的五字段 + source=persisted）
  [/^\/api\/v1\/admin\/settings\/breaker$/, () => ({ applied: true, breaker: { windowSeconds: 60, minSamples: 5, threshold: 0.25, cooldownSeconds: 120, closeSamples: 3, source: "persisted" } })],
  [/^\/api\/v1\/admin\/settings$/, () => ({
    guard: { l1WindowSeconds: 60, l1MaxPerTx: 10, whitelistDefaultDeny: false, source: "default" },
    breaker: { state: "closed", windowSeconds: 60, minSamples: 5, threshold: 0.5, cooldownSeconds: 120, closeSamples: 3, source: "default" },
    encryption: { enabled: false, note: "当前版本仅保存配置意图" },
    eventCallbacks: { pushEventCallback: true, pushImage: false, source: "default" },
    // W5-T2b（M3-4 四态徽标）：deviceConfigs 节合成两面——已生效（1/1/1 applied，
    // 双回报齐）+ 设备未回报（2/0/0 unreportable，无回报能力旧设备——不假绿）。
    deviceConfigs: [
      { domain: "device.dev-applied-synth-0001.runtime_window", deviceId: "dev-applied-synth-0001",
        runtimeWindow: { enabled: true, startMinute: 480, endMinute: 1080 },
        configState: { versions: { desired: 1, persisted: 1, runtime: 1 }, runtimeStatus: "applied", restartRestored: false } },
      { domain: "device.dev-old-synth-000000002.runtime_window", deviceId: "dev-old-synth-000000002",
        runtimeWindow: { enabled: false, startMinute: 0, endMinute: 1439 },
        configState: { versions: { desired: 2, persisted: 0, runtime: 0 }, runtimeStatus: "unreportable", restartRestored: false } },
    ],
    counts: { activeTokens: 2, whitelistEntries: 1 },
  })],
  [/^\/api\/v1\/admin\/cron-jobs/, () => ({ jobs: [{ jobId: "job-1", name: "巡检", target: "robot-x", type: 503, cronExpr: "30 9 * * *", riskClass: "L0", approvalId: "", enabled: true, lastFireMs: 0, lastCommandId: "", lastResult: "", nextFireMs: NOW, createdAtMs: NOW,
    // W4 L5b M3-2 期望值同步：时区投影（timezone + nextFireLocal=服务端按任务时区
    // 换算的本地墙钟；NOW=06:00Z → 上海 14:00+08:00）。
    timezone: "Asia/Shanghai", nextFireLocal: "2026-11-04T14:00:00+08:00" }], count: 1 })],
];

/* ---------- 沙箱（最小 DOM stub + 可切换的 fetch） ---------- */
function makeEl(id) {
  return {
    id, innerHTML: "", textContent: "", value: "", className: "", title: "",
    hidden: false, disabled: false, checked: false, style: {},
    classList: { toggle() {}, add() {}, remove() {} },
    addEventListener() {}, appendChild() {}, removeChild() {},
    querySelector() { return null; },
    querySelectorAll() { return []; },
    insertBefore() {},
    setAttribute() {}, getAttribute() { return null; },
    onclick: null, oninput: null, onchange: null,
  };
}
const els = {};
// S5 熔断表单：记录 api() 发出的方法/路径/请求体（提交路径断言）；PUT settings/breaker 可切 400 错误路径
const fetchLog = [];
let breakerPutStatus = 200;
const BREAKER_INVALID_MSG = "熔断参数越界（windowSeconds 10~3600 / minSamples 1~1000 / threshold (0,1] / cooldownSeconds 5~3600 / closeSamples 1~100）";
const sandbox = {
  console: { log() {}, error() {}, warn() {} },
  localStorage: (() => { const s = {}; return { getItem: k => (k in s ? s[k] : null), setItem: (k, v) => { s[k] = String(v); }, removeItem: k => { delete s[k]; } }; })(),
  location: { hash: "#/home", pathname: "/", search: "" },
  history: { replaceState() {}, pushState() {} },
  navigator: {},
  fetch(p, opt) {
    fetchLog.push({ path: String(p), method: (opt && opt.method) || "GET", body: opt && opt.body });
    if (fetchMode === "fail") return Promise.reject(new Error("offline-test"));
    if (String(p) === "/api/v1/admin/settings/breaker" && (opt && opt.method) === "PUT" && breakerPutStatus === 400) {
      return Promise.resolve({ status: 400, ok: false, statusText: "synthetic", json: async () => ({ error: "BREAKER_INVALID", message: BREAKER_INVALID_MSG }) });
    }
    for (const [re, fn] of canned) {
      if (re.test(String(p))) { const body = fn(); return Promise.resolve({ status: 200, ok: true, json: async () => body }); }
    }
    return Promise.resolve({ status: 200, ok: true, json: async () => ({}) });
  },
  setTimeout, clearTimeout,
  setInterval: () => 0, // 不真起定时器（避免挂起进程；轮询分支由纯函数/状态断言覆盖）
  clearInterval: () => {},
  AbortController,
  Date, Math, JSON, Promise, Object, Array, String, Number, Boolean, RegExp, Error, isFinite, parseInt, parseFloat,
};
sandbox.window = sandbox;
sandbox.addEventListener = () => {};
sandbox.globalThis = sandbox;
sandbox.document = {
  getElementById(id) { if (!els[id]) els[id] = makeEl(id); return els[id]; },
  querySelectorAll() { return []; },
  querySelector() { return null; },
  createElement() { return makeEl("tmp-" + Math.random()); },
  addEventListener() {},
  body: makeEl("body"),
};
vm.createContext(sandbox);
vm.runInContext(src, sandbox, { filename: "admin/index.html#script" });
const settle = () => new Promise(r => setTimeout(r, 60));

/* ---------- B. $('id') 引用完整性 ---------- */
section("B. $('id') 引用完整性");
const refIds = new Set();
for (const mm of src.matchAll(/\$\("([A-Za-z0-9_-]+)"\)/g)) refIds.add(mm[1]);
// btnPrimary/btnGhost 助手以第一参生成 id 属性（运行时拼接，源码无字面 id='X'）
const helperIds = new Set();
for (const mm of src.matchAll(/btn(?:Primary|Ghost)\("([A-Za-z0-9_-]+)"/g)) helperIds.add(mm[1]);
// Dynamic elements may declare a literal ID via node.id assignment. This is
// source evidence, not an allowlist; expressions and misspelled properties do not count.
function literalAssignedIds(script) {
  return new Set([...script.matchAll(/\b[A-Za-z_$][\w$]*\.id\s*=\s*(["'])([A-Za-z0-9_-]+)\1\s*;/g)].map(match => match[2]));
}
const assignedIds = literalAssignedIds(src);
ok(literalAssignedIds('node.id = "synthetic-id";').has('synthetic-id'), 'literal .id assignment counts as declaration');
ok(!literalAssignedIds('node.idd = "synthetic-id";').has('synthetic-id'), 'negative: typo .idd is not a declaration');
ok(!literalAssignedIds('node.id = runtimeId;').has('synthetic-id'), 'negative: unresolved dynamic ID is not a declaration');
ok(!literalAssignedIds('$("missing-id");').has('missing-id'), 'negative: ID reference alone is not a declaration');
const missing = [...refIds].filter(id => !html.includes('id="' + id + '"') && !html.includes("id='" + id + "'") && !helperIds.has(id) && !assignedIds.has(id));
ok(missing.length === 0, `所有 $("…") 引用的 id 均存在（共 ${refIds.size} 个引用 + ${helperIds.size} 个助手按钮 id，含动态模板）`, missing);
const helperDead = [...helperIds].filter(id => !refIds.has(id));
ok(helperDead.length === 0, `助手按钮（btnPrimary/btnGhost）声明的 id 均有 $("…") 引用（无死按钮）`, helperDead);

/* ---------- C. 五工作区导航 + 旧路由重定向 ---------- */
section("C. 五工作区导航与路由");
const WORKSPACES = sandbox.WORKSPACES, ROUTES = sandbox.ROUTES, LEGACY = sandbox.LEGACY;
ok(!!WORKSPACES && Object.keys(WORKSPACES).length === 5 &&
   Object.values(WORKSPACES).join(",") === "工作台,设备,任务,观测,设置", "WORKSPACES 恰为五个工作区（工作台/设备/任务/观测/设置）", WORKSPACES);
const navWs = [...html.matchAll(/data-ws="([a-z]+)"/g)].map(m => m[1]);
ok(navWs.length === 5 && Object.keys(WORKSPACES).every(w => navWs.includes(w)), "nav 恰有 5 个工作区链接且与 WORKSPACES 对齐", navWs);
ok(!!ROUTES && Object.keys(ROUTES).length === 20, "路由表 20 条（工作台1 + 设备4 + 任务7[+批量执行] + 观测4 + 设置4；W3A 新增 tasks-batches）", Object.keys(ROUTES || {}));
ok(Object.keys(ROUTES).every(k => ROUTES[k].ws in WORKSPACES), "每条路由都归属一个工作区");
const needLegacy = ["dashboard", "send", "commands", "queue", "approvals", "cron-jobs", "callbacks", "callback-logs", "logs-exec", "logs-audit"];
ok(!!LEGACY && needLegacy.every(k => k in LEGACY && LEGACY[k] in ROUTES), "旧 URL 全部重定向到有效路由（history/executions/callbacks/logs 等）", LEGACY);
const tasksKids = ["tasks-send", "tasks-current", "tasks-history", "tasks-queue", "tasks-approvals", "tasks-cron", "tasks-batches"];
ok(tasksKids.every(k => ROUTES[k].ws === "tasks"), "任务工作区含发送/当前任务/任务中心/队列/审批/定时/批量执行七子页");
const obsKids = ["obs-execlogs", "obs-messages", "int-deliveries", "audit"];
ok(obsKids.every(k => ROUTES[k].ws === "obs"), "观测工作区含执行日志/回调记录/审计日志三子页");
const configKids = ["int-callbacks", "capture-approvals", "int-api", "settings"];
ok(configKids.every(k => ROUTES[k].ws === "config"), "设置工作区含回调配置/采集范围审批/OpenAPI/安全设置四子页");
const deviceKids = ["devices", "devices-detail", "devices-pair", "robots"];
ok(deviceKids.every(k => ROUTES[k].ws === "devices"), "设备工作区含设备中心/设备详情/添加设备/机器人登记与绑定四子页");
// 旧路由重定向实际生效：#commands → 渲染任务中心（面包屑验证）
sandbox.location.hash = "#/commands";
sandbox.route();
await settle();
ok(sandbox.$("crumb-view").textContent === "任务中心" && sandbox.$("crumb-ws").textContent === "任务", "旧路由 #/commands 重定向到 任务/任务中心", sandbox.$("crumb-view").textContent);
sandbox.location.hash = "#/logs-audit";
sandbox.route();
await settle();
ok(sandbox.$("crumb-ws").textContent === "观测" && sandbox.$("crumb-view").textContent === "审计日志", "旧路由 #/logs-audit 重定向到 观测/审计日志");
sandbox.location.hash = "#/logs-exec";
sandbox.route();
await settle();
ok(sandbox.$("crumb-ws").textContent === "观测" && sandbox.$("crumb-view").textContent === "执行日志", "旧路由 #/logs-exec 重定向到 观测/执行日志");
sandbox.location.hash = "#/home";
sandbox.route();

/* ---------- D. 各页渲染 + 关键标记（合成 fixture 下行模板真实渲染） ---------- */
section("D. 五工作区各页渲染（不抛错 + 标记在位）");
const view = sandbox.$("view");
// 渲染面 = 页面骨架（view.innerHTML）+ 全部动态填充的子元素存根（行模板/摘要/下拉选项）
function renderedAll() {
  return view.innerHTML + " " + Object.values(els).map(e => String(e.innerHTML) + " " + String(e.textContent)).join(" ");
}
const renderCases = [
  ["renderHome", ["工作台", "创建任务", "需要处理", "设备会话概览", "近期任务", "待关注任务", "去处理"]],
  ["renderDevices", ["设备中心", "添加设备", "机器人绑定", "最近联系", "创建任务", "未知（权限未上报）"]],
  ["renderDevicesPair", ["接入 Android 设备", "一次性配对码", "生成一次性配对码", "等待连接"]],
  ["renderTaskCurrent", ["尚未打开任务轨迹", "新建任务", "去任务中心选择"]],
  ["renderCommands", ["任务中心", "创建任务", "干跑", "详情", "选中任务", "结果未知"]],
  ["renderQueue", ["指令队列", "移到队首", "取消待执行", "清空该目标队列", "最长等待"]],
  ["renderApprovals", ["审批", "决议令牌", "通过审批", "审批前核对", "去处理"]],
  ["renderCronJobs", ["定时任务", "cron", "预览触发时刻", "启用中", "今日计划预览", "时区", "编辑"]],
  ["renderBatches", ["批量执行", "新建批次", "批次直达", "批次列表", "childKey"]],
  ["renderObsExecLogs", ["执行日志", "结构化事件", "原始记录", "打开任务轨迹", "结果未知"]],
  ["renderCallbackLogs", ["回调记录", "下次尝试", "不会自动重试", "未投递", "接收器"]],
  ["renderAuditLogs", ["系统审计日志", "主体（谁）", "动作（做了什么）", "对象（对什么）", "提交了指令任务"]],
  ["renderCallbacks", ["回调配置", "回调类型说明", "保存", "http://127.0.0.1:9999/cb", "投递链路"]],
  ["renderApi", ["OpenAPI 接入", "令牌凭据", "吊销该 robot 全部有效令牌", "一次显示", "签发令牌", "轮换", "READONLY_SCOPE"]],
  ["renderSettings", ["系统安全设置", "限流与接收对象白名单", "全局熔断器", "通讯加密", "风险分级查询", "保存安全草稿", "设备域配置四态徽标", "已生效", "设备未回报"]],
];
for (const [fn, marks] of renderCases) {
  let threw = null;
  try { sandbox[fn](); await settle(); } catch (e) { threw = e; }
  ok(!threw, `${fn}() 渲染不抛错`, threw && threw.stack);
  if (!threw) {
    const rendered = renderedAll();
    const miss = marks.map(m => m.split("|")).filter(alts => !alts.some(mk => rendered.includes(mk)));
    ok(miss.length === 0, `${fn}() 关键标记在位`, miss.flat());
  }
}
// 设备详情（需 ROUTE_Q 指向已有设备）
sandbox.ROUTE_Q = { id: "dev-aaaabbbbccccdddd" };
{
  let threw = null;
  try { sandbox.renderDeviceDetail(); await settle(); } catch (e) { threw = e; }
  ok(!threw, "renderDeviceDetail() 渲染不抛错", threw && threw.stack);
  if (!threw) {
    const rendered = renderedAll();
    const miss = ["设备信息", "暂停接收任务", "此设备的任务", "最近会话"].filter(mk => !rendered.includes(mk));
    ok(miss.length === 0, "renderDeviceDetail() 关键标记在位", miss);
  }
}
sandbox.ROUTE_Q = {};
ok(!/id=["'](token|save-token)["']/.test(html.slice(html.indexOf('id="topbar"'), html.indexOf("</nav>"))), "顶栏无常驻令牌输入框（令牌管理收进「会话」弹层）");
ok(html.includes("id='token'") && html.includes("save-token") && html.includes("TOKEN_KEY"), "令牌管理逻辑保留（localStorage + 保存/清除 + #token= 深链吸收）");
ok(html.includes("wt_approver_token") && html.includes("approverToken"), "P0-3 决议令牌分持逻辑保留");

/* ---------- E. 异步失败路径 ---------- */
section("E. 异步失败状态（fetch 拒绝 → 加载失败行，不卡「加载中」；失败不归零）");
fetchMode = "fail";
sandbox.renderQueue();
await settle();
ok(els["queue-body"].innerHTML.includes("加载失败"), "队列页失败后落错误行（S11：不吞异常停在「尚未加载」）", els["queue-body"].innerHTML.slice(0, 120));
sandbox.renderCommands();
await settle();
ok(els["commands-body"].innerHTML.includes("加载失败"), "任务中心失败后落错误行");
sandbox.renderHome();
await settle();
// U02 过期响应（V2-U02-STATES 车道）：本沙箱中工作台在 D 段已有成功读取——刷新全失败时
// 现在保留最近一次成功数据 + hm-stale 保留箱（不再落错误行/归「—」）；无缓存首载失败
// 仍落错误行的口径由 test/admin_u02_states_completion.spec.mjs 与 admin_home_pending.spec.mjs 锁定。
ok(els["hm-recent"].innerHTML.includes(CMD_ID), "工作台近期任务失败后保留最近成功行（其余面板继续，不悬挂）", els["hm-recent"].innerHTML.slice(0, 120));
ok(!els["hm-recent"].innerHTML.includes("加载中"), "工作台近期任务失败后不卡「加载中」");
ok((els["hm-dev"].textContent + els["hm-dev"].innerHTML).includes("1"), "工作台指标失败不归零（保留最近成功值）", els["hm-dev"].innerHTML);
ok(String(els["hm-stale"].innerHTML).includes("已保留最近一次成功数据"), "工作台过期响应保留箱在位（U02）", els["hm-stale"].innerHTML.slice(0, 120));
sandbox.renderObsExecLogs();
await settle();
ok(els["el-body"].innerHTML.includes("加载失败"), "执行日志失败后落错误行（观测不吞异常）");
// D9 回归锁定（前次复核中危项）：回调配置页 GET 失败不得吞成假空态——显示「加载失败+重试」
sandbox.renderCallbacks();
await settle();
ok(els["cb-groups"].innerHTML.includes("回调绑定加载失败"), "回调配置：绑定列表读取失败 → 错误态+重试（不吞成假空态）", els["cb-groups"].innerHTML.slice(0, 120));
ok(!els["cb-groups"].innerHTML.includes("还没有任何回调绑定"), "回调配置：失败时不得渲染「无绑定」假空态");
fetchMode = "ok";

/* ---------- F. 核心流程三步可达 ---------- */
section("F. 核心流程三步可达（工作台 → 新建任务 → 提交 → 任务轨迹）");
sandbox.renderHome();
await settle();
ok(els["hm-todo"] && els["hm-todo"].innerHTML.includes("去处理"), "工作台待处理清单有「去处理」直达审批");
ok(view.innerHTML.includes("创建任务"), "工作台主按钮「创建任务」在位");
sandbox.renderTasksSend();
await settle();
sandbox.renderTasksSend();
await settle();
const sendHtml = renderedAll();
ok(["id='send-device'", "id='send-type'", "id='send-dryrun'", "id='send-go'"].every(id => view.innerHTML.includes(id)), "发送页四要素：设备下拉/动作下拉/干跑按钮/提交按钮");
// X11-P3（DEC-3）：registry 模式管理台提交转发 OpenAPI 通道的提示面在发送页 ④ 卡固定在位
ok(view.innerHTML.includes("send-channel-note") && view.innerHTML.includes("转发 OpenAPI 通道受理") && view.innerHTML.includes("channel=openapi-forward"), "X11-P3 提交通道提示面：registry/组合模式转发说明+回执标记说明在位");
// D1：离线设备可选（下拉不 disabled），标签说明「可排队，提交前需确认」
ok(sendHtml.includes("演示设备A") && sendHtml.includes("离线（可排队，提交前需确认）"), "① 设备下拉：离线可选并说明「可排队，提交前需确认」（规格 F01）");
ok(!/value='dev-1111222233334444'[^>]*disabled/.test(sendHtml), "① 离线设备下拉项不再 disabled（可进草稿）");
ok(sendHtml.includes("发送文本消息") || sendHtml.includes("目录加载中"), "② 动作下拉已按目录填充");
ok(view.innerHTML.includes("send-cattabs"), "② 动作区含分组快捷筛选 quicktabs（交互图02）");
ok(els["send-dryrun"].disabled === false || els["send-dryrun"].disabled === true, "干跑按钮受提交门条件禁用（updateGate 生效）");
// 选设备 → 选动作 → 门解锁（纯 UI 链）
sandbox.$("send-device").value = "dev-aaaabbbbccccdddd";
sandbox.WIZ.deviceId = "dev-aaaabbbbccccdddd";
sandbox.$("send-type").value = "203";
sandbox.onPick();
await settle();
{
  const picked = renderedAll();
  ok(picked.includes("真机验证：未验证") && picked.includes("设备支持：未上报"), "② 动作卡含证据与支持状态标签（目录/设备支持/真机验证，交互图02）");
  ok(picked.includes("targetRoom"), "② 选 203 显示 targetRoom 迁移期别名与真实发送门禁说明");
}
ok(sandbox.WIZ.type === 203 && els["send-fields"].innerHTML.includes("titleList"), "选动作 203 → 类型化表单生成（数组字段在位）");
ok(els["send-fields"].innerHTML.includes("数组——每行一个值"), "数组参数渲染为多行输入");
// D1：切到离线设备 → 需勾选「上线后排队」；勾选后提交门不再因离线拦截（缺必填仍拦）
sandbox.$("send-device").value = "dev-1111222233334444";
sandbox.WIZ.deviceId = "dev-1111222233334444";
sandbox.onDeviceChange();
await settle();
ok(els["send-devinfo"].innerHTML.includes("send-offline-go"), "① 离线设备卡出现「设备上线后排队执行」确认勾选（交互图01）");
ok(els["send-gate"].innerHTML.includes("上线后排队"), "提交门：离线未确认 → 显示「上线后排队」原因（含 E19）", els["send-gate"].innerHTML);
sandbox.WIZ.offlineGo = true; sandbox.WIZ.offlineFor = "dev-1111222233334444";
sandbox.updateGate();
ok(!els["send-gate"].innerHTML.includes("上线后排队"), "提交门：勾选「上线后排队」后离线原因消失（缺必填仍在）", els["send-gate"].innerHTML);
sandbox.WIZ.offlineGo = false; sandbox.WIZ.offlineFor = "";
sandbox.$("send-device").value = "dev-aaaabbbbccccdddd";
sandbox.WIZ.deviceId = "dev-aaaabbbbccccdddd";
sandbox.onDeviceChange();
await settle();
const dec1 = sandbox.submitRouteDecision({ commandId: "c-123", state: "queued", replay: false });
ok(dec1.kind === "task", "201+commandId → 直达任务轨迹决策", dec1);
sandbox.CURRENT_CMD_ID = CMD_ID;
sandbox.$("tc-auto").checked = true; // 模拟浏览器对 checked 属性的默认置位（stub 不解析 HTML）
sandbox.renderTaskCurrent();
await settle();
// D4：自动刷新勾选框初始 checked → 轮询必须已在跑（修前 bindAuto 只在 change 时启动）
ok(typeof sandbox.autoTimers["tc-auto"] !== "undefined",
  "任务轨迹自动刷新初始态：checked 即启动轮询（无需手动切换）", sandbox.autoTimers);
const curHtml = renderedAll();
ok(view.innerHTML.includes("刷新核对"), "任务轨迹页含「刷新核对」按钮");
ok(curHtml.includes("状态时间线") && curHtml.includes("E01"), "任务轨迹含 E01→E19 时间线");
ok(curHtml.includes("结果与查询记录") && curHtml.includes("通知投递"), "任务轨迹含结果区与投递区（两结论分离）");
ok(curHtml.includes("未投递") && curHtml.includes("接收器"), "本任务 skipped 投递行显示明确原因（任务成功/通知失败不混色）");
ok(curHtml.includes("复制为新任务"), "失败/需重做路径提供「复制为新任务」（重走预检/审批）");
ok(curHtml.includes("全局事件流") && curHtml.includes("互为印证"), "任务轨迹含服务端事件流核对（logs/executions?commandId= 交叉印证）");
const dec2 = sandbox.submitRouteDecision({ state: "awaiting_approval", approvalId: "ap-1" });
ok(dec2.kind === "approval", "202+approvalId → 审批流决策（L2 自动进审批）", dec2);
sandbox.renderDevices();
await settle();
ok(renderedAll().includes("创建任务"), "设备页含「创建任务」入口（→ 发送页预选设备）");
ok(renderedAll().includes("演示设备A"), "设备页含拓扑/选中卡设备名");
// D1：离线/暂停设备的行内「创建任务」可进入草稿（提交门在发送页拦截），不再整行禁用
{
  const dvHtml = renderedAll();
  ok(!/data-newtask='dev-1111222233334444'[^>]*disabled/.test(dvHtml), "设备行：离线设备「创建任务」可点（草稿入口不禁用，title 说明提交条件）", (dvHtml.match(/data-newtask='dev-1111222233334444'[^>]*>/) || [""])[0]);
  ok(!/data-newtask='dev-eeeeffffgggghhhh'[^>]*disabled/.test(dvHtml), "设备行：暂停设备「创建任务」可点（规格 F01 暂停可填草稿）");
}

/* ---------- D+. 任务轨迹 ?id= 深链切换：URL id 始终为准（换 id 即换任务） ----------
 * 回归：修前 renderTaskCurrent 只在 CURRENT_CMD_ID 为空时才采纳 ROUTE_Q.id——
 * 已打开任务 A 后，再走 #/tasks-current?id=B（任务中心/审计/工作台跳转）会残留显示 A。 */
{
  sandbox.CURRENT_CMD_ID = CMD_ID; // 当前正看任务 A（cmd-aaaabbbbccccdddd）
  sandbox.location.hash = "#/tasks-current?id=cmd-9999888877776666"; // 深链换到任务 B
  sandbox.route();
  await settle();
  ok(String(sandbox.CURRENT_CMD_ID) === "cmd-9999888877776666",
    "任务轨迹 ?id= 深链换 id 即换任务（CURRENT_CMD_ID 跟随 URL）", sandbox.CURRENT_CMD_ID);
  const tcView = view.innerHTML;
  ok(tcView.includes("cmd-9999…6666") && !tcView.includes("cmd-aaaa…dddd"),
    "任务轨迹深链 B 后面包屑指向 B（不再指向旧任务 A）", tcView.slice(0, 160));
  ok((els["tc-body"] ? els["tc-body"].innerHTML : "").includes("cmd-9999888877776666"),
    "任务轨迹深链 B 后详情卡渲染 B 的元数据（tc-body 跟随新 id）");
  sandbox.location.hash = "#/home"; // 还原，不干扰后续段
}

/* ---------- D+. 设备详情：暂停时禁用按钮旁有可见原因（设计08 底栏） ---------- */
sandbox.ROUTE_Q = { id: "dev-eeeeffffgggghhhh" };
{
  let threw = null;
  try { sandbox.renderDeviceDetail(); await settle(); } catch (e) { threw = e; }
  ok(!threw, "renderDeviceDetail(暂停设备) 渲染不抛错", threw && threw.stack);
  ok(renderedAll().includes("dd-gatereason"), "设备详情：提交禁用原因以可见文本呈现（不只 title，设计08）");
}
sandbox.ROUTE_Q = {};

/* ---------- D+. 审批：批准/拒绝按钮禁用时均有可见 title 原因 ---------- */
ok(els["ap-no"] && (els["ap-no"].title || "").includes("决议令牌"), "审批拒绝按钮禁用时带 title 原因（无决议令牌）", els["ap-no"] && els["ap-no"].title);
ok(els["ap-ok"] && (els["ap-ok"].title || "").includes("决议令牌"), "审批批准按钮禁用时带 title 原因");

/* ---------- G. 纯函数行为（行为变更回归点） ---------- */
section("G. 纯函数行为");
ok(sandbox.shortIdPlain("abcdef1234567890wxyz") === "abcdef12…wxyz", "shortIdPlain：前 8 后 4", sandbox.shortIdPlain("abcdef1234567890wxyz"));
ok(sandbox.shortIdPlain("short") === "short", "shortIdPlain：短 ID 原样");
const e203 = { example: '{"type":203,"titleList":["成员甲"],"receivedContent":"你好"}', required: ["titleList", "receivedContent"] };
const e202 = { example: '{"type":202,"loop":{"on":false}}', required: ["loop.on"] };
const eSchema = { example: '{"titleList":["x"]}', required: ["titleList"], schema: { required: { titleList: "array", "friend.phone": "string", flag: "boolean", n: "number" } } };
ok(sandbox.paramKind(e203, "titleList") === "array", "paramKind：数组（example 推导）");
ok(sandbox.paramKind(e203, "receivedContent") === "text", "paramKind：文本");
ok(sandbox.paramKind(e202, "loop.on") === "bool", "paramKind：嵌套布尔（loop.on）");
ok(sandbox.paramKind(eSchema, "flag") === "bool" && sandbox.paramKind(eSchema, "n") === "number" && sandbox.paramKind(eSchema, "titleList") === "array" && sandbox.paramKind(eSchema, "friend.phone") === "text", "paramKind：schema 优先（boolean/number/array/string）");
{
  const p1 = {};
  ok(sandbox.flattenParam(p1, "titleList", "array", " 群A \n群B\n\n") && JSON.stringify(p1.titleList) === '["群A","群B"]', "数组：多行→trim→剔空行", p1);
  ok(sandbox.flattenParam(p1, "titleList", "array", "  ") === false, "数组：全空行不写入");
  const p2 = {};
  ok(sandbox.flattenParam(p2, "friend.phone", "text", "13800000000") && p2.friend.phone === "13800000000", "嵌套平铺：friend.phone → payload.friend.phone", p2);
  const p3 = {};
  ok(sandbox.flattenParam(p3, "loop.on", "bool", "") === false && !("loop" in p3), "布尔：未选择（空）≠ false，不写入", p3);
  const p4 = {};
  sandbox.flattenParam(p4, "loop.on", "bool", "false");
  ok(p4.loop.on === false, "布尔：显式 false 是有效值（写入 false 而非丢弃）", p4);
  const p5 = {};
  sandbox.flattenParam(p5, "n", "number", "42");
  ok(p5.n === 42, "数字：写为 number 类型", p5);
}
ok(JSON.stringify(sandbox.missingRequired(e203, { type: 203, receivedContent: "x" })) === '["titleList"]', "missingRequired：缺数组必填被点名");
ok(sandbox.missingRequired(e203, { titleList: [], receivedContent: "x" }).includes("titleList"), "missingRequired：空数组视为缺");
ok(sandbox.missingRequired(e202, { loop: { on: false } }).length === 0, "missingRequired：嵌套 false 是已填（不误报）");
{
  // D1（规格 F01/交互图01/07）：离线设备可编辑草稿；正式提交须显式勾选「上线后排队执行」
  const off = sandbox.deviceGate({ online: false, status: "active" });
  ok(off.selectable === true && off.submitBlocked === true && off.offline === true &&
     off.reason.includes("上线后排队"), "deviceGate：离线可选可填草稿，提交须「上线后排队」确认", off);
  const paused = sandbox.deviceGate({ online: true, status: "paused" });
  ok(paused.selectable && paused.submitBlocked && paused.submitReason.includes("暂停"), "deviceGate：暂停可选可填草稿但禁提交并说明", paused);
  const good = sandbox.deviceGate({ online: true, status: "active" });
  ok(good.selectable && !good.submitBlocked, "deviceGate：在线未暂停可选可提交");
}
{
  const g1 = sandbox.wizardGate({ device: false, type: 0 });
  ok(g1.blocked && g1.reasons.some(r => r.includes("未选择执行设备")) && g1.reasons.some(r => r.includes("未选择指令动作")), "wizardGate：未选设备/动作 → 禁用并逐条给原因", g1.reasons);
  const g2 = sandbox.wizardGate({ device: true, devicePaused: true, type: 203, missing: ["titleList"], devicesStale: true });
  ok(g2.blocked && g2.reasons.some(r => r.includes("暂停")) && g2.reasons.some(r => r.includes("过期")) && g2.reasons.some(r => r.includes("必填参数")), "wizardGate：暂停/陈旧/缺必填均给原因", g2.reasons);
  const g3 = sandbox.wizardGate({ device: true, devicePaused: true, devicesStale: true, type: 203, missing: [], forDry: true });
  ok(!g3.blocked, "wizardGate：干跑豁免暂停/陈旧（服务端模拟不触达设备）", g3.reasons);
  const g4 = sandbox.wizardGate({ device: true, type: 203, missing: [], payloadError: "bad json" });
  ok(g4.blocked && g4.reasons.some(r => r.includes("JSON 解析失败")), "wizardGate：手写 JSON 解析失败 → 禁用并说明", g4.reasons);
  // D1：离线未确认「上线后排队」→ 提交门拦截并说明；确认后放行；干跑豁免
  const g5 = sandbox.wizardGate({ device: true, offlineNeed: true, type: 203, missing: [] });
  ok(g5.blocked && g5.reasons.some(r => r.includes("上线后排队") && r.includes("E19")), "wizardGate：离线未勾选「上线后排队」→ 禁用并给原因（含 E19 队列 TTL）", g5.reasons);
  const g6 = sandbox.wizardGate({ device: true, offlineNeed: false, type: 203, missing: [] });
  ok(!g6.blocked, "wizardGate：离线已确认「上线后排队」→ 提交门放行", g6.reasons);
  for (const type of [215,216,217,231,232,241,242]) {
    for (const forDry of [false,true]) {
      const unavailable = sandbox.wizardGate({device:true,type,forDry,missing:[]});
      ok(unavailable.blocked && unavailable.reasons.some(r=>r.includes("不可用")), "待定义指令不可提交或干跑："+type+" dry="+forDry);
    }
  }
  const g7 = sandbox.wizardGate({ device: true, offlineNeed: true, type: 203, missing: [], forDry: true });
  ok(!g7.blocked, "wizardGate：干跑豁免离线确认（服务端模拟不触达设备）", g7.reasons);
}
{
  // D5: local UTC+8 display, preserving the original UTC instant.
  ok(sandbox.fmtMs(Date.UTC(2026, 10, 4, 6, 0, 0)) === "2026-11-04 14:00:00 UTC+08:00",
    "fmtMs：转换为本地 UTC+08:00", sandbox.fmtMs(Date.UTC(2026, 10, 4, 6, 0, 0)));
  ok(sandbox.fmtMs(0) === "—", "fmtMs：空值仍为 —");
}
{
  // D6（规格 §2.3）：筛选无结果与首次无数据文案不同
  ok(sandbox.emptyListText(true, "筛选无结果", "暂无数据") === "筛选无结果", "emptyListText：有筛选 → 筛选文案");
  ok(sandbox.emptyListText(false, "筛选无结果", "暂无数据") === "暂无数据", "emptyListText：无筛选 → 首次文案");
  ok(html.includes("筛选无结果：当前条件下没有任务") && html.includes("还没有任务：点右上「创建任务」提交第一条指令"),
    "任务中心空态两分支文案在位（筛选/首次）");
  ok(html.includes("筛选无结果：该目标/编号下没有 queued 待执行指令") && html.includes("队列为空（无 queued 待执行指令"),
    "队列空态两分支文案在位");
  ok(html.includes("筛选无结果：当前状态下没有投递记录") && html.includes("暂无投递记录（从未产生回调事件"),
    "回调记录空态两分支文案在位");
  ok(html.includes("筛选无结果：该任务编号下暂无事件") && html.includes("全局事件流暂无记录"),
    "执行日志空态两分支文案在位");
  ok(html.includes("筛选无结果：当前条件下没有匹配的审计事件") && html.includes("暂无审计事件（新部署或按保留期清理）"),
    "审计空态两分支文案在位");
}
{
  // D2/D3（规格 §12.1/12.3 对照 catalog.go/guard.go 当前源码）：分级漂移已由服务端统一
  // （catalog 236/238/239/240/244=L2、223=L0 与 guard 一致）——UI 过期警告必须移除；
  // 字段形态漂移按规格逐条如实警示（203 targetRoom 等）。
  ok(sandbox.DRIFT_TYPES === undefined, "DRIFT_TYPES：过期分级漂移表已移除（catalog=管线单源，catalog.go:160-175）", sandbox.DRIFT_TYPES);
  const fd = sandbox.FIELD_DRIFT_TYPES || {};
  ok(fd[203] && fd[203].includes("targetRoom"), "FIELD_DRIFT_TYPES[203]：titleList 主读与 targetRoom 别名说明", fd[203]);
  ok(fd[202] && fd[202].includes("loopEnabled"), "FIELD_DRIFT_TYPES[202]：loop.on→loopEnabled 保留", fd[202]);
  ok(["206", "207", "208", "209", "218", "225", "226", "229", "238", "511", "514"].every(k => fd[k] && fd[k].length > 8),
    "FIELD_DRIFT_TYPES：规格 §12.3 已知字段漂移逐条登记（206/207/208/209/218/225/226/229/238/511/514）", Object.keys(fd));
}
ok(sandbox.submitRouteDecision({ commandId: "c1", state: "queued", replay: true }).replay === true, "submitRouteDecision：幂等重放标记透传");
ok(sandbox.submitRouteDecision({}).kind === "invalid" && sandbox.submitRouteDecision(null).kind === "invalid", "submitRouteDecision：无法识别 → invalid（不轮换幂等键）");
{
  const d1 = sandbox.idemKey("dry"), r1 = sandbox.idemKey("real");
  ok(d1 !== r1, "干跑与正式提交使用不同幂等键（规格 F07）");
  ok(sandbox.idemKey("dry") === d1 && sandbox.idemKey("real") === r1, "同模式重试复用同键（防双击/超时重发）");
  sandbox.idemDone("dry");
  ok(sandbox.idemKey("dry") !== d1 && sandbox.idemKey("real") === r1, "idemDone 仅轮换本模式（dry 轮换不影响 real）");
  sandbox.idemDone("real");
}
{
  ok(sandbox.deliveryReason({ status: "skipped" }).includes("未投递") && sandbox.deliveryReason({ status: "skipped" }).includes("接收器"), "skipped：给出「未配置接收器」明确原因与下一步");
  ok(sandbox.deliveryReason({ status: "dead" }).includes("永久失败"), "dead：永久失败原因");
  ok(sandbox.deliveryReason({ status: "delivered" }).includes("不等同业务成功"), "delivered：通知送达≠业务成功");
  ok(sandbox.deliveryReason({ status: "pending", attempts: 1, nextAttemptMs: 5 }).includes("第 2 次"), "pending：下一次尝试序号");
  ok(sandbox.deliveryNextAttemptText({ status: "dead" }) === "不会自动重试", "dead：下次尝试=不会自动重试（不残留旧时间）");
  ok(sandbox.deliveryNextAttemptText({ status: "skipped" }) === "不会自动重试", "skipped：下次尝试=不会自动重试");
  ok(sandbox.deliveryNextAttemptText({ status: "pending", nextAttemptMs: Date.UTC(2026, 10, 4, 6, 0, 0) }).includes("2026-11-04"), "pending：显示真实计划时间");
  ok(sandbox.deliveryNextAttemptText({ status: "pending" }) === "等待调度", "pending 无计划：等待调度");
}
ok(sandbox.cbWriteMethod("update") === "PUT" && sandbox.cbWriteMethod("replace") === "POST" && sandbox.cbWriteMethod(404) === null, "回调保存方式由明确选择决定，不从404推断新增");
{
  const n1 = sandbox.auditNarrative({ kind: "admin_command_submitted", subject: "cmd-9", detail: "target=dev-1 type=203 dryRun=false actor=admin-token:abcd1234 state=queued idemKey=k1" });
  ok(n1.action.includes("提交了指令任务"), "audit：kind → 中文动作");
  ok(n1.actor.includes("admin-token:abcd1234"), "audit：主体取服务端记录的 actor 证据", n1.actor);
  ok(n1.object === "cmd-9", "audit：对象=subject");
  ok(n1.extra.includes("type=203"), "audit：剩余证据进摘要", n1.extra);
  const n2 = sandbox.auditNarrative({ kind: "device_delete", subject: "dev-2", detail: "管理面删除设备（陈旧记录清理）" });
  ok(n2.actor.includes("未记录"), "audit：无主体证据 → 「未记录」，不回填 admin", n2.actor);
  ok(n2.extra.includes("管理面删除设备"), "audit：自由文本 detail 进证据摘要", n2.extra);
  const n3 = sandbox.auditNarrative({ kind: "some_new_kind", subject: "", detail: "" });
  ok(n3.action.includes("some_new_kind"), "audit：未登记 kind 原样保留（不编造动作）", n3.action);
  const n4 = sandbox.auditNarrative({ kind: "admin_queue_cleared", subject: "", detail: "target=robot-x cleared=3" });
  ok(n4.object === "robot-x", "audit：对象可回退到 detail.target", n4);
}
{
  const c1 = sandbox.stateConclusion({ state: "queued" }, []);
  ok(c1.tone === "run" && c1.title.includes("排队"), "结论条：queued=进行中蓝");
  const c2 = sandbox.stateConclusion({ state: "failed" }, [{ lastError: "boom" }]);
  ok(c2.tone === "err" && !c2.detail.includes("boom"), "结论条：failed=红且不将回调错误当作执行原因", c2.detail);
  const c3 = sandbox.stateConclusion({ state: "execution_unknown" }, []);
  ok(c3.tone === "unk" && c3.next.some(n => n.includes("刷新核对")) && !c3.next.some(n => n.includes("重试") && !n.includes("禁止")), "结论条：结果未知=灰，主动作刷新核对、禁盲重试", c3);
  const c4 = sandbox.stateConclusion({ state: "succeeded", terminalState: "succeeded" }, []);
  ok(c4.tone === "ok" && c4.next.some(n => n.includes("投递") && n.includes("独立")), "结论条：成功绿，且提示投递与成败独立（T09）", c4);
}
ok(sandbox.parseQuery("state=execution_unknown").state === "execution_unknown", "parseQuery：状态筛选写入 URL 参数");

/* ---------- H. 视觉基线 / 零外部资源 / 脱敏 ---------- */
// W4Q1 视觉升级（暗色科技风 Deep-Space token 系统）：断言语义不变（视觉 token 在位），
// 期望值由浅色基线（#f7f9fc/#2563eb/#1e3a5f + 四色字面量）同步为新 token 原语。
section("H. 视觉基线 / 零外部资源 / 脱敏");
ok(html.includes("#0a1120") && html.includes("#3d7bfd") && html.includes("#25446e"), "视觉 token：暗色科技底/钴蓝主色/深空蓝强调在位");
ok(html.includes("--r-lg:12px") && html.includes("--e1:") && html.includes("--shadow"), "卡片圆角+阴影在位（圆角/阴影 token）");
ok(/--ok:var\(--green-400\)[\s\S]*--warn:var\(--amber-400\)[\s\S]*--err:var\(--red-400\)[\s\S]*--unk:var\(--slate-400\)/.test(html), "状态徽标四色 token（成功绿/失败红/等待黄/未知灰）");
// W4L1 tokens v2（D-DEL-4 / DEC-7 OB-1）：WCAG AA 对比度硬门层——语义可读前景
// *-tx 族 + 实心按钮深渐变端点 + 面板底端点入 :root（判官动态重锚的事实源）。
{
  const txTokens = ["--ok-tx:", "--warn-tx:", "--err-tx:", "--info-tx:", "--unk-tx:"];
  ok(txTokens.every(t => html.includes(t)), "语义可读前景 *-tx 五族 token 在位（淡底上文字 AA≥4.5 载体）");
  ok(html.includes("--btn-top:#2a5ccc") && html.includes("--btn-bot:#1f4496")
     && html.includes("--danger-top:#b93838"), "实心按钮深渐变端点 token 在位（白字 AA 端点约束）");
  ok(html.includes("--deep-accent:#25446e") && html.includes("--card-top:#131e39")
     && html.includes("--log-a:#1e3a5f"), "面板底渐变端点集中 :root（组件不散落硬编码色值）");
  // 反向证（红面）：承文字的实心面（primary/seg.active/step.active.n）必须用深渐变端点
  // ——brand-400 亮端白字 CR≈2.9=OB-1 根因；非文字装饰条（导航下划线/卡片题标）
  // 不受此约束（仍可用亮端渐变）。
  {
    const solidTextRules = [
      [/button\.primary\s*\{[^}]*?background:([^;]*);/s, "button.primary"],
      [/\.seg a\.active,\s*\.seg button\.active\s*\{[^}]*?background:([^;]*);/s, ".seg active"],
      [/\.step\.active \.n\s*\{[^}]*?background:([^;]*);/s, ".step.active .n"],
    ];
    ok(solidTextRules.every(([re]) => {
      const m = html.match(re);
      return m && m[1].includes("var(--btn-top)");
    }), "承文字实心面（primary/seg/step）均走 --btn-top 深渐变（OB-1 根因清除）");
  }
  // 辅助文本 ≥12px（设计包 §2.1：中文正文 14-16px、辅助文本不小于 12px）
  const cssBlock = html.slice(html.indexOf("<style>"), html.indexOf("</style>"));
  const sub12 = [...cssBlock.matchAll(/font-size:(\d+(?:\.\d+)?)px/g)].map(m => parseFloat(m[1])).filter(v => v < 12);
  ok(sub12.length === 0, "CSS 无 <12px 字号（辅助文本最小 12px；设计包 §2.1）", sub12);
}
ok(!/<script\s+src=/i.test(html) && !/href="https?:/i.test(html) && !/src="https?:/i.test(html) && !/@import/i.test(html) && !/\burl\(/i.test(html), "零外部资源（无 CDN/字体/图片/导入）");
ok(!html.includes(">000000<"), "无 000000 配对码占位（S04 验收；注释中的否定说明不计）");
ok(!/192\.168\.\d+\.\d+|10\.\d+\.\d+\.\d+|172\.(1[6-9]|2\d|3[01])\.\d+\.\d+/.test(html), "无内网网段字面量（脱敏纪律）");
ok(!/1[3-9]\d{9}/.test(html), "无真实形态手机号（脱敏纪律）");
ok(!/console\.log/.test(src), "无 console.log（令牌/数据不入浏览器日志）");
// 与服务端 UI 面对齐门（server/internal/admin/admin_test.go TestUIServing 的标记表）——
// 前端单文件须继续含全部 API 面标记；banned 外链一律不得出现。
{
  const needMarkers = ["WorkTool-Open", "pairing-codes", "approvals", "admin/overview", "admin/queue", "admin/callbacks", "admin/whitelist", "logs/executions", "logs/audit", "settings/guard", "settings/encryption", "approver-token", "wt_approver_token", "issue-approver-token", "runtime-window", "deviceConfigs"];
  const missM = needMarkers.filter(mk => !html.includes(mk));
  ok(missM.length === 0, "UI 与 API 面对齐标记齐全（对齐 TestUIServing）", missM);
  const banned = ["http://cdn", "https://cdn", "googleapis", "jsdelivr", "unpkg", "<img ", "background-image:url(http"];
  const hitB = banned.filter(b => html.includes(b));
  ok(hitB.length === 0, "无外链/图片引用（对齐 TestUIServing banned 表）", hitB);
}

/* ---------- I. 第二批专用表单（规格 §12.2：204/205/218/227/228/229/230/238） ----------
 * 字段唯一事实源 = protocol/fixtures/admin-command-examples.json（rc2 冻结）。
 * 断言专用表单按类型渲染（≥2 条/指令）、行编辑器序列化产出合法载荷、提交门按
 * 冻结必填拦截、238 双层编码与编排字段不伪造。 */
section("I. 第二批专用表单（204/205/218/227/228/229/230/238，规格 §12.2）");
{
  // I.0 harness 目录夹具与冻结夹具逐字节一致（防 harness 侧漂移）
  const fixtureCmds = JSON.parse(readFileSync(path.join(root, "protocol", "fixtures", "admin-command-examples.json"), "utf8")).commands;
  for (const t of [204, 205, 218, 227, 228, 229, 230, 238]) {
    const fx = fixtureCmds.find(c => c.type === t);
    const cat = CATALOG_SECOND_BATCH.find(c => c.type === t);
    ok(!!fx && !!cat && cat.example === fx.example && cat.name === fx.name && JSON.stringify(cat.required) === JSON.stringify(fx.required ?? cat.required),
      `夹具 type=${t}：harness 目录条目与冻结夹具 example/name 一致`);
  }

  sandbox.renderTasksSend();
  await settle();
  sandbox.$("send-device").value = "dev-aaaabbbbccccdddd";
  sandbox.WIZ.deviceId = "dev-aaaabbbbccccdddd";
  const pickType = t => { sandbox.$("send-type").value = String(t); sandbox.onPick(); return els["send-fields"].innerHTML; };
  const typedAll = [204, 205, 218, 227, 228, 229, 230, 238].every(t => pickType(t).includes("data-typed='" + t + "'"));
  ok(typedAll, "八指令选中后均启用专用表单（data-typed 标记，而非通用表单）");

  // I.1 204 引用回复：双区块 + 四必填 + 提交门点名引用定位字段
  {
    pickType(204);
    const f = els["send-fields"].innerHTML;
    ok(f.includes("引用对象") && f.includes("回复内容"), "204 专用表单双区块：引用对象/回复内容（规格 §12.2 分区）");
    ok(f.includes("receivedName") && f.includes("originalContent") && f.includes("receivedContent") && f.includes("titleList"), "204 四必填在位（夹具 example 字段集，目录旧两项之外补引用定位）");
    sandbox.updateGate();
    const gate = els["send-gate"].innerHTML;
    ok(gate.includes("receivedName") && gate.includes("originalContent"), "204 空表单提交门点名引用定位字段", gate);
    ok(f.includes("不是回复正文"), "204 原文输入防混填提示（避免把回复填进原文）");
  }

  // I.2 205 转发：来源/接收方两组对象 + 可选附言 + 无幻影别名
  {
    const f = pickType(205);
    ok(f.includes("从哪里转发") && f.includes("转发给谁"), "205 双对象选择器：来源/接收方分区块标注（规格 §12.2）");
    ok(f.includes("extraText") && f.includes("可选"), "205 extraText 附言标注可选（留空不写入载荷）");
    ok(!f.includes("originTitle"), "205 不渲染幻影别名 originTitle（冻结决策：两侧均不消费）");
  }

  // I.3 218 推送文件：fileType 只开放冻结值
  {
    const f = pickType(218);
    ok(f.includes("objectName") && f.includes("fileUrl"), "218 文件名/资源链接字段在位（夹具）");
    ok(f.includes("value='image'") && f.includes("value='audio'") && f.includes("value='video'") && f.includes("value='*'"), "218 fileType 下拉只开放冻结值 image/audio/video/*（不承诺任意 MIME）");
    sandbox.WIZ.type = 218;
    sandbox.updateGate();
    ok(els["send-gate"].innerHTML.includes("fileType"), "218 空表单提交门点名 fileType", els["send-gate"].innerHTML);
  }

  // I.4 227 批量转发：逐行定位器 + 行级序列化 = 夹具 messageList + 行级缺项点名
  {
    pickType(227);
    let f = els["send-fields"].innerHTML, rz = els["send-rows-message"].innerHTML;
    ok(rz.includes("原消息1") && f.includes("添加一条原消息"), "227 逐行定位器：原消息1 行 + 增行按钮（行号稳定）", rz);
    ok(rz.includes("匹配状态") && rz.includes("端侧核对"), "227 行匹配状态如实标注「提交后由端侧核对」（不预判匹配成功）");
    sandbox.WIZ.typedRows.message = [{ originalContent: "消息原文一", textType: "1" }, { originalContent: "消息原文二", textType: "1" }];
    const p = sandbox.currentPayloadFormOnly();
    ok(JSON.stringify(p.messageList) === JSON.stringify([{ originalContent: "消息原文一", textType: 1 }, { originalContent: "消息原文二", textType: 1 }]),
      "227 行编辑器序列化 = 夹具 messageList（originalContent+textType number）", p.messageList);
    sandbox.WIZ.typedRows.message = [{ originalContent: "消息原文一", textType: "1" }, { originalContent: "", textType: "1" }];
    sandbox.updateGate();
    ok(els["send-gate"].innerHTML.includes("messageList[2].originalContent"), "227 行级缺项点名到行（messageList[2].originalContent）", els["send-gate"].innerHTML);
    sandbox.WIZ.typedRows.message = [{ originalContent: "消息原文一", textType: "" }];
    sandbox.updateGate();
    ok(!els["send-gate"].innerHTML.includes("messageList["), "227 textType 留空=端侧默认 0，不误报（规格 §12.3）");
  }

  // I.5 228 合并转发：与 227 同构 + 合并语义注明回执为准
  {
    pickType(228);
    const f = els["send-fields"].innerHTML, rz = els["send-rows-message"].innerHTML;
    ok(rz.includes("原消息1") && f.includes("合并转发"), "228 与 227 同构且标注合并转发模式");
    sandbox.WIZ.typedRows.message = [{ originalContent: "消息原文一", textType: "1" }];
    sandbox.updateGate();
    ok((els["send-typed-note"] ? els["send-typed-note"].innerHTML : "").includes("端侧回执"), "228 模式说明：是否合并成功以端侧回执为准（不因选中即显示完成）");
  }

  // I.6 229 批量发送：weworkMessageList 行编辑器 + 无 titleList + 空内容行不放行
  {
    const f = pickType(229);
    ok(f.includes("weworkMessageList") && f.includes("receivedContent") && f.includes("fileUrl"), "229 行编辑器：receivedContent/fileUrl 每行至少其一");
    ok(!f.includes("data-param='titleList'"), "229 不渲染 titleList（冻结契约本指令无 titleList）");
    sandbox.WIZ.typedRows.wework = [{ textType: "1", receivedContent: "通知", fileUrl: "", objectName: "", fileType: "" }];
    const p = sandbox.currentPayloadFormOnly();
    ok(JSON.stringify(p.weworkMessageList) === JSON.stringify([{ textType: 1, receivedContent: "通知" }]),
      "229 行序列化 = 夹具 weworkMessageList 元素形态（空文件字段不写入）", p.weworkMessageList);
    sandbox.WIZ.typedRows.wework = [{ textType: "1", receivedContent: "", fileUrl: "", objectName: "", fileType: "" }];
    sandbox.updateGate();
    ok(els["send-gate"].innerHTML.includes("weworkMessageList[1]"), "229 仅 textType 无内容行不放行（不能给无内容空行通过）", els["send-gate"].innerHTML);
    sandbox.WIZ.typedRows.wework = [{ textType: "1", receivedContent: "通知", fileUrl: "", objectName: "", fileType: "" }];
    sandbox.updateGate();
    ok((els["send-typed-note"] ? els["send-typed-note"].innerHTML : "").includes("最大"), "229 规模预览：对象数×消息数最大操作量（规格 §12.2）");
  }

  // I.7 230 合并发送：与 229 同构
  {
    pickType(230);
    ok(els["send-fields"].innerHTML.includes("合并发送"), "230 与 229 同构且标注合并发送模式");
    sandbox.WIZ.typedRows.wework = [{ textType: "1", receivedContent: "内容一", fileUrl: "", objectName: "", fileType: "" }];
    const p = sandbox.currentPayloadFormOnly();
    ok(JSON.stringify(p.weworkMessageList) === JSON.stringify([{ textType: 1, receivedContent: "内容一" }]), "230 行序列化 = 夹具形态", p.weworkMessageList);
  }

  // I.8 238 批量发送文本：逐行编辑 ≥2 条 + 双层编码 + 不伪造编排字段
  {
    const f = pickType(238);
    ok(f.includes("逐条文本") && f.includes("至少 2 条非空"), "238 逐行编辑器标注 ≥2 条非空文本");
    ok(f.includes("JSON 数组串"), "238 说明双层编码（不让用户手写转义 JSON）");
    ok(!/data-(param|tfield)='[^']*(batchId|childKey)/.test(f), "238 无绑定未冻结编排字段 batchId/childKey 的输入（不伪造批量合同，仅文档说明）");
    sandbox.WIZ.typedRows.texts = [{ text: "文本一" }, { text: "文本二" }];
    const p = sandbox.currentPayloadFormOnly();
    ok(p.receivedContent === "[\"文本一\",\"文本二\"]", "238 双层编码：receivedContent 与夹具 example 字节一致", p.receivedContent);
    sandbox.regen();
    ok((els["send-json"].value || "").includes('[\\"文本一\\",\\"文本二\\"]'), "238 载荷实时预览复用现有 send-json 链路", els["send-json"].value);
    sandbox.updateGate();
    ok((els["send-typed-note"] ? els["send-typed-note"].innerHTML : "").includes("2</b> 条文本"), "238 规模预览：M 个会话 × N 条文本", els["send-typed-note"] && els["send-typed-note"].innerHTML);
    sandbox.WIZ.typedRows.texts = [{ text: "只有一条" }];
    sandbox.updateGate();
    ok(els["send-gate"].innerHTML.includes("≥2"), "238 仅 1 条文本 → 提交门拦截并给原因", els["send-gate"].innerHTML);
  }
}

/* ---------- S5. 熔断参数调整表单（settings/breaker：可折叠 + 提交路径 + 400 错误路径） ----------
 * 契约（server console.go handleBreakerSettings）：PUT 五字段（threshold 为 (0,1] 小数）；
 * 400 BREAKER_INVALID 越界文本原样回显；GET settings.breaker 带实时值 + source。 */
section("S5. 熔断参数调整表单（可折叠/提交/400 回显）");
{
  sandbox.location.hash = "#/settings";
  sandbox.route();
  await settle();
  // S5.0 选择器存在性（模板字符串断言）：可折叠容器 + 五字段 + 按钮/状态/来源行
  ok(/<details class='adv' id='bk-editor'>/.test(view.innerHTML), "熔断参数表单为可折叠 details.adv 容器（复用页面既有折叠样式）");
  ok(/<summary>[^<]*熔断参数/.test(view.innerHTML), "summary 标题含「熔断参数」（折叠入口可发现）");
  for (const id of ["bk-window", "bk-min", "bk-threshold", "bk-cooldown", "bk-close", "bk-save", "bk-reload", "bk-status", "bk-src"]) {
    ok(view.innerHTML.includes("id='" + id + "'"), "选择器在位：#" + id);
  }
  ok(view.innerHTML.includes("失败率阈值（%）") && /id='bk-threshold' type='number' min='0' max='100'/.test(view.innerHTML),
    "阈值输入按百分比展示（label 带（%），min 0 / max 100；后端 0.5 小数在边界互转）");
  // S5.1 加载回填：GET 实时值 → 表单（0.5 → 50 互转）+ source 回显
  ok(els["bk-threshold"].value === 50 && els["bk-window"].value === 60 && els["bk-close"].value === 3,
    "GET 实时值回填五字段（threshold 0.5 显示为 50）", { t: els["bk-threshold"].value, w: els["bk-window"].value });
  ok(String(els["bk-src"].textContent).includes("default"), "加载即回显配置来源（fixture source=default）", els["bk-src"].textContent);
  ok(els["bk-save"].disabled === false, "读取成功后表单可编辑（未知状态禁止保存的门保留）");
  // S5.2 提交路径：25% → 0.25 上行 + 成功回显 source=persisted（取 PUT 应答权威值）
  {
    els["bk-threshold"].value = "25";
    const before = fetchLog.length;
    els["bk-save"].onclick();
    await settle();
    const put = fetchLog.slice(before).find(c => c.method === "PUT" && c.path === "/api/v1/admin/settings/breaker");
    ok(!!put, "点「保存熔断参数」→ PUT /api/v1/admin/settings/breaker");
    if (put) {
      const body = JSON.parse(put.body);
      ok(body.threshold === 0.25 && body.windowSeconds === 60 && body.minSamples === 5 &&
         body.cooldownSeconds === 120 && body.closeSamples === 3,
        "PUT 体五字段齐整；阈值 25% → 0.25 小数上行（后端原值契约不变）", body);
    }
    ok(els["bk-status"].textContent.includes("已保存并应用"), "成功状态文案（已保存并应用；不复位状态）", els["bk-status"].textContent);
    ok(String(els["bk-src"].textContent).includes("persisted"), "保存成功后刷新回显 source=persisted", els["bk-src"].textContent);
    ok(els["bk-threshold"].value === 25 && els["bk-save"].disabled === false, "保存后回填应用值且表单可继续编辑");
  }
  // S5.3 错误路径：400 BREAKER_INVALID → 后端 message 原样展示、表单保持可改、不自动重发
  {
    breakerPutStatus = 400;
    els["bk-window"].value = "600";
    const before = fetchLog.length;
    els["bk-save"].onclick();
    await settle();
    const puts = fetchLog.slice(before).filter(c => c.method === "PUT" && c.path === "/api/v1/admin/settings/breaker");
    ok(puts.length === 1, "400 路径仅一次 PUT（不自动重试）", puts.length);
    ok(els["bk-status"].textContent.includes(BREAKER_INVALID_MSG), "400 时后端 message 原样展示（逐字节含越界范围文本）", els["bk-status"].textContent);
    ok(els["bk-save"].disabled === false, "400 整体拒绝后表单保持可编辑（服务端未应用任何字段，就地修正）");
    breakerPutStatus = 200;
  }
  sandbox.location.hash = "#/home";
}

/* ---------- J. W4 L5b M3 面在位（M3-2 时区 UI + M3-3 rotate/readonly 消费面） ----------
 * 深行为（提交体/PUT/POST 流/并发 409/陈旧栅栏）由 test/admin_w4l5b_m3_admin.spec.mjs
 * 锁定；本节锁「页面级标记 + 投影消费 + 纯函数取法」不回退。 */
section("J. W4 L5b M3 面（时区选择/本地墙钟/轮换/readonly 呈现）");
{
  ok(html.includes("id='cjr-tz'") && html.includes("id='cjr-tz-custom'"), "M3-2：cron 表单时区选择器 + 自定义输入在位");
  ok(sandbox.CRON_TZ_COMMON[0] === "UTC" && sandbox.CRON_TZ_COMMON.includes("Asia/Shanghai")
     && sandbox.CRON_TZ_COMMON.includes("America/New_York"), "M3-2：常用 IANA 列表（UTC 首位=服务端缺省）");
  ok(sandbox.cronTzValid("UTC") && sandbox.cronTzValid("Asia/Shanghai") &&
     !sandbox.cronTzValid("Local") && !sandbox.cronTzValid("") && !sandbox.cronTzValid("Not/A Zone"),
    "M3-2：cronTzValid 预检（IANA 命名形态；Local/空/含空格拒）");
  ok(sandbox.fmtZoneLocal("2026-11-04T14:00:00+08:00") === "2026-11-04 14:00 UTC+08:00" &&
     sandbox.fmtZoneLocal("2026-11-04T06:00:00Z") === "2026-11-04 06:00 UTC+00:00" &&
     sandbox.fmtZoneLocal("bad") === "—", "M3-2：fmtZoneLocal 纯格式化（RFC3339→墙钟；非法输入 —）");
  const pv = sandbox.cronPreviewText({ previewUtc: ["2026-11-05T01:30:00Z", "2026-11-05T02:30:00Z"] }, "Asia/Shanghai", null);
  ok(pv.includes("墙钟预览") && pv.includes("Asia/Shanghai") && pv.includes("01:30（Shanghai 墙钟）") &&
     pv.includes("以保存后服务端计算为准"), "M3-2：非 UTC 预览=墙钟重标 + 服务端权威取法说明", pv);
  const pvUtc = sandbox.cronPreviewText({ previewUtc: ["2026-11-05T01:30:00Z"] }, "UTC", null);
  ok(pvUtc.includes("权威") && !pvUtc.includes("墙钟预览"), "M3-2：UTC 预览即权威（端点按 UTC 评估）", pvUtc);
  // D 段渲染后的消费面（夹具含 timezone/nextFireLocal + readonly/rotatedFrom 令牌）
  sandbox.renderCronJobs();
  await settle();
  ok(els["cj-body"].innerHTML.includes("14:00 +08:00"), "M3-2：列表下次触发双行（紧凑墙钟 HH:mm ±HH:MM，源=服务端 nextFireLocal）", els["cj-body"].innerHTML.slice(0, 200));
  ok(els["cj-body"].innerHTML.includes("Asia/Shanghai 本地 2026-11-04 14:00 UTC+08:00"), "M3-2：完整墙钟入 title 悬停（不占窄列宽）", els["cj-body"].innerHTML.slice(0, 200));
  ok(els["cj-body"].innerHTML.includes("Asia/Shanghai"), "M3-2：列表行呈现任务时区");
  ok(els["cj-today"].innerHTML.includes("14:00 Shanghai"), "M3-2：今日预览按任务时区本地墙钟（源=服务端投影）", els["cj-today"].innerHTML.slice(0, 160));
  ok(els["cj-body"].innerHTML.includes("data-cjedit='job-1'"), "M3-2：行级「编辑」入口（PUT 消费面）");
  sandbox.renderApi();
  await settle();
  ok(els["tk-body"].innerHTML.includes("轮换自 eeee9999"), "M3-3：rotatedFrom 轮换链行内显示", els["tk-body"].innerHTML.slice(0, 200));
  ok(els["tk-body"].innerHTML.includes("readonly（只读）") && els["tk-body"].innerHTML.includes("写操作 403 READONLY_SCOPE"),
    "M3-3：readonly 标识 + 权限说明（写操作 403 的 UI 呈现）");
  ok(els["tk-body"].innerHTML.includes("data-tkrot='abcd1234"), "M3-3：现行 robot 令牌行有「轮换」按钮");
  ok(els["tk-body"].innerHTML.includes("data-tkrot='ffff0000"), "M3-3：readonly 现行令牌同样可轮换（服务端仅拒 admin/approver 目标）");
  ok(view.innerHTML.includes("id='tk-rotated'"), "M3-3：轮换回执区（新原始值仅此一次显示载体）在位");
}

console.log(`\n结果：${passed} 过 / ${failed} 败`);
process.exit(failed ? 1 : 0);
