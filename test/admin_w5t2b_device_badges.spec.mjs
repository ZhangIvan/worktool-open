/*
 * W5-T2b（M3-4 设置页设备域四态徽标）回归测试（零依赖：node test/admin_w5t2b_device_badges.spec.mjs）
 *
 * 覆盖（WAVE5-TAIL-PLAN T2b + WAVE3-R7 卡 M3-4 第4/5点 + docs/17 §4.5 UI 合同）：
 *  A. 四态逐态断言（deviceConfigBadge 纯函数）
 *     已生效=三版相等+applied；待应用=desired>persisted（未下发/已下发两形）+
 *     configAck 已到 301 未到；收敛失败=failed/degraded 或下发超时（ack TTL 同尺）+
 *     最近失败原因+「重新下发」；设备未回报=unreportable 中性灰——不假绿不假红，
 *     且 unreportable 不显示已生效（版本/状态任一不满足都不显示已生效）。
 *  B. 渲染面（合成 fixture 下真实渲染）：四设备四态同屏 + restartRestored info 徽标
 *     + 期望值/版本列 + 「下发配置/重新下发」行内键 + 审计补全（config_dispatched/
 *     config_reconcile_failed/config_ack_rejected 三类 kind 过滤取数）。
 *  C. 交互链：点「重新下发」→ 确认弹层 → POST /settings/{domain}/reconcile →
 *     下发≠生效文案；失败原因 esc()（审计 detail 注入不落原始 HTML）。
 *  D. tokens 门禁：四态徽标/ info 徽标类均由引用 var(--ok/--warn/--err/--unk/--info)
 *     族的 CSS 规则承载（禁硬编码色值——admin_ui_v3 同口径）；新增节标记无内联色值。
 *  E. 降级面：deviceConfigs 节缺失/空数组/审计读取失败——如实呈现不假态。
 *
 * 运行：cwd = 仓库根，`node test/admin_w5t2b_device_badges.spec.mjs`；退出码 0=全过。
 */
import { readFileSync } from "node:fs";
import vm from "node:vm";
import path from "node:path";
import { fileURLToPath } from "node:url";

process.env.TZ = "Asia/Singapore";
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

/* ---------- 沙箱（admin_ui_v3 同款最小 DOM stub；虚拟按钮注册表支持行内键点击） ---------- */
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
const NOW = Date.UTC(2026, 10, 14, 6, 0, 0);
const fetchLog = [];
let auditFail = false; // E 段切 true：审计读取失败不毁四态
const SYNTH = {
  applied: {
    domain: "device.dev-applied-synth-0001.runtime_window", deviceId: "dev-applied-synth-0001",
    runtimeWindow: { enabled: true, startMinute: 480, endMinute: 1080 },
    configState: { versions: { desired: 2, persisted: 2, runtime: 2 }, runtimeStatus: "applied", restartRestored: true, lastAppliedMs: NOW - 60000 },
  },
  pendingFresh: {
    domain: "device.dev-pending-synth-0002.runtime_window", deviceId: "dev-pending-synth-0002",
    runtimeWindow: { enabled: false, startMinute: 600, endMinute: 1100 },
    configState: { versions: { desired: 2, persisted: 2, runtime: 1 }, runtimeStatus: "pending", restartRestored: false },
  },
  pendingNoDispatch: {
    domain: "device.dev-pending-nodsp-0005.runtime_window", deviceId: "dev-pending-nodsp-0005",
    runtimeWindow: { enabled: true, startMinute: 0, endMinute: 720 },
    configState: { versions: { desired: 1, persisted: 0, runtime: 0 }, runtimeStatus: "pending", restartRestored: false },
  },
  unreportable: {
    domain: "device.dev-old-synth-00000003.runtime_window", deviceId: "dev-old-synth-00000003",
    runtimeWindow: { enabled: true, startMinute: 0, endMinute: 1439 },
    configState: { versions: { desired: 3, persisted: 1, runtime: 1 }, runtimeStatus: "unreportable", restartRestored: false },
  },
  failed: {
    domain: "device.dev-failed-synth-0004.runtime_window", deviceId: "dev-failed-synth-0004",
    runtimeWindow: { enabled: true, startMinute: 540, endMinute: 1200 },
    configState: { versions: { desired: 2, persisted: 1, runtime: 1 }, runtimeStatus: "failed", restartRestored: false },
  },
};
let settingsBody = null; // E 段可切 null / []
const canned = [
  [/^\/api\/v1\/admin\/settings$/, () => settingsBody],
  // 审计补全三类（kind 过滤由服务端 ?kind= 承担；此处按真实 detail 形态合成）
  [/^\/api\/v1\/admin\/logs\/audit\?kind=config_dispatched/, () => auditFail ? Promise.reject(new Error("audit-offline")) : ({
    entries: [
      { id: 9, kind: "config_dispatched", subject: "cmd-synth-601-0001", atMs: NOW - 60_000,
        detail: "domain=" + SYNTH.failed.domain + " version=2 commandId=cmd-synth-601-0001 replay=false actor=admin-token:synth" },
      { id: 8, kind: "config_dispatched", subject: "cmd-synth-601-0000", atMs: NOW - 86_400_000,
        detail: "domain=" + SYNTH.failed.domain + " version=1 commandId=cmd-synth-601-0000 replay=false actor=admin-token:synth" },
    ], count: 2, limit: 50, offset: 0,
  })],
  [/^\/api\/v1\/admin\/logs\/audit\?kind=config_reconcile_failed/, () => auditFail ? Promise.reject(new Error("audit-offline")) : ({
    entries: [
      { id: 11, kind: "config_reconcile_failed", subject: SYNTH.failed.domain, atMs: NOW - 30_000,
        detail: "dispatchError=模拟下发失败<script>alert(1)</script> desired=2 persisted=1（保持 pending，由人再次触发，不自动重试）" },
    ], count: 1, limit: 50, offset: 0,
  })],
  [/^\/api\/v1\/admin\/logs\/audit\?kind=config_ack_rejected/, () => auditFail ? Promise.reject(new Error("audit-offline")) : ({
    entries: [], count: 0, limit: 50, offset: 0,
  })],
  [/^\/api\/v1\/admin\/logs\/audit/, () => ({ entries: [], count: 0, limit: 50, offset: 0 })],
  [/^\/api\/v1\/admin\/catalog/, () => ({ commands: [], statusLegend: {}, riskLegend: {} })],
  [/^\/api\/v1\/admin\/settings\/device\.[^/]+\.runtime_window\/reconcile$/, () => ({
    domain: SYNTH.failed.domain, dispatched: true, replay: false, commandId: "cmd-synth-601-0002",
    commandType: 601, versions: { desired: 2, persisted: 1, runtime: 1 }, runtimeStatus: "failed",
    note: "下发≠生效：persisted/runtime 由设备 configAck 与 301 configVersions 双回报推进（docs/17 §4.4）",
  })],
];
const sandbox = {
  console: { log() {}, error() {}, warn() {} },
  localStorage: (() => { const s = {}; return { getItem: k => (k in s ? s[k] : null), setItem: (k, v) => { s[k] = String(v); }, removeItem: k => { delete s[k]; } }; })(),
  location: { hash: "#/settings", pathname: "/", search: "" },
  history: { replaceState() {}, pushState() {} },
  navigator: {},
  fetch(p, opt) {
    fetchLog.push({ path: String(p), method: (opt && opt.method) || "GET" });
    for (const [re, fn] of canned) {
      if (re.test(String(p))) {
        const body = fn();
        const resp = body && typeof body.then === "function"
          ? body.then(() => { throw new Error("audit-offline"); }) // reject 注入
          : Promise.resolve(body);
        return resp.then(j => ({ status: 200, ok: true, json: async () => j }));
      }
    }
    return Promise.resolve({ status: 200, ok: true, json: async () => ({}) });
  },
  setTimeout, clearTimeout,
  setInterval: () => 0, clearInterval: () => {},
  AbortController,
  Date, Math, JSON, Promise, Object, Array, String, Number, Boolean, RegExp, Error, isFinite, parseInt, parseFloat,
};
sandbox.window = sandbox;
sandbox.addEventListener = () => {};
sandbox.globalThis = sandbox;
// 虚拟按钮注册表：renderDeviceConfigs 以 innerHTML 出行内键后经 forEach 挂 onclick；
// 本 stub 按 dev-cfg.innerHTML 中的 data-devcfg 属性生成可点击存根（注册表持久化
// onclick 挂接——同一域键跨查询返回同一存根）。
const devBtnRegistry = {};
sandbox.document = {
  getElementById(id) { if (!els[id]) els[id] = makeEl(id); return els[id]; },
  querySelectorAll(sel) {
    const m = /^\[data-devcfg(?:='([^']+)')?\]$/.exec(sel);
    if (!m) return [];
    const raw = String(els["dev-cfg"] ? els["dev-cfg"].innerHTML : "");
    const domains = [...raw.matchAll(/data-devcfg='([^']+)'/g)].map(mm => mm[1]);
    return domains
      .filter(d => !m[1] || d === m[1])
      .map(d => {
        if (!devBtnRegistry[d]) {
          const b = makeEl("btn-devcfg-" + d);
          b.getAttribute = () => d;
          devBtnRegistry[d] = b;
        }
        return devBtnRegistry[d];
      });
  },
  querySelector() { return null; },
  createElement() { return makeEl("tmp-" + Math.random()); },
  addEventListener() {},
  body: makeEl("body"),
};
vm.createContext(sandbox);
vm.runInContext(src, sandbox, { filename: "admin/index.html#script" });
const settle = () => new Promise(r => setTimeout(r, 80));

/* ---------- A. 四态逐态断言（deviceConfigBadge 纯函数） ---------- */
section("A. 四态逐态断言（deviceConfigBadge：已生效/待应用/收敛失败/设备未回报）");
{
  const badge = (entry, audits, now) => sandbox.deviceConfigBadge(entry, audits, now == null ? NOW : now);
  const APPLIED_CLS = "pill st-succeeded", PENDING_CLS = "pill warn", FAILED_CLS = "pill st-failed", UNK_CLS = "pill unk";

  // 已生效：三版相等 + applied（双回报齐）
  const applied = badge(SYNTH.applied, null);
  ok(applied.cls === APPLIED_CLS && applied.label === "已生效" && applied.action === "",
    "已生效：三版相等+applied → success 徽标、无收敛键", applied);
  // 三版相等但 runtimeStatus≠applied → 不显示已生效（不假绿）
  const eqNotApplied = badge({ configState: { versions: { desired: 2, persisted: 2, runtime: 2 }, runtimeStatus: "pending" } }, null);
  ok(eqNotApplied.cls !== APPLIED_CLS && eqNotApplied.label !== "已生效",
    "三版相等但 status≠applied → 不显示已生效（不假绿）", eqNotApplied);
  // runtime 落后（configAck 已到、301 未到）→ 待应用
  const half = badge({ configState: { versions: { desired: 2, persisted: 2, runtime: 1 }, runtimeStatus: "pending" } }, null);
  ok(half.cls === PENDING_CLS && half.label === "待应用" && /301/.test(half.reason) && half.action === "重新下发",
    "待应用（半回报）：persisted=desired 但 runtime 落后 → warning+等待 301", half);
  // 待应用·未下发
  const fresh = badge({ configState: { versions: { desired: 1, persisted: 0, runtime: 0 }, runtimeStatus: "pending" } }, {});
  ok(fresh.cls === PENDING_CLS && fresh.label === "待应用" && fresh.action === "下发配置" && /未下发/.test(fresh.reason),
    "待应用（未下发）：desired>persisted 无下发记录 → warning+「下发配置」键", fresh);
  // 待应用·已下发（300s TTL 内）
  const recent = badge({ configState: { versions: { desired: 1, persisted: 0, runtime: 0 }, runtimeStatus: "pending" } },
    { dispatched: { atMs: NOW - 60_000 } });
  ok(recent.cls === PENDING_CLS && recent.action === "重新下发" && /下发时间/.test(recent.reason),
    "待应用（已下发·TTL 内）：附下发时间+「重新下发」键", recent);
  // 收敛失败·下发超时（> ack TTL 300s）
  const stale = badge({ configState: { versions: { desired: 1, persisted: 0, runtime: 0 }, runtimeStatus: "pending" } },
    { dispatched: { atMs: NOW - 301_000 } }, NOW);
  ok(stale.cls === FAILED_CLS && /超时/.test(stale.label) && stale.action === "重新下发" && /ack TTL/.test(stale.reason),
    "收敛失败（下发超时）：pending 超 ack TTL → error+「重新下发」收敛键", stale);
  // 收敛失败·runtimeStatus=failed + 最近失败原因
  const failedB = badge(SYNTH.failed, { failed: { detail: "dispatchError=管道占线", atMs: NOW - 1000 } });
  ok(failedB.cls === FAILED_CLS && failedB.label === "收敛失败" && failedB.reason.indexOf("最近失败：dispatchError=管道占线") === 0 && failedB.action === "重新下发",
    "收敛失败（failed）：显示最近失败原因+「重新下发」", failedB);
  // 收敛失败·degraded 同族
  const degraded = badge({ configState: { versions: { desired: 2, persisted: 2, runtime: 1 }, runtimeStatus: "degraded" } }, null);
  ok(degraded.cls === FAILED_CLS && degraded.label === "收敛失败", "收敛失败（degraded）→ error", degraded);
  // failed 无审计原因 → 如实显示 runtimeStatus 语义（不伪造原因）
  const failedNoAudit = badge({ configState: { versions: { desired: 1, persisted: 0, runtime: 0 }, runtimeStatus: "failed" } }, null);
  ok(failedNoAudit.cls === FAILED_CLS && /runtimeStatus=failed/.test(failedNoAudit.reason), "failed 无审计 → 原因如实=runtimeStatus 语义", failedNoAudit);
  // 设备未回报：unreportable 中性灰——优先于 pending（老设备永不显示待收敛红/黄）
  const unrep = badge(SYNTH.unreportable, null);
  ok(unrep.cls === UNK_CLS && unrep.label === "设备未回报",
    "设备未回报：unreportable → 中性灰（desired>persisted 也不显示待应用/收敛失败）", unrep);
  ok(unrep.cls !== APPLIED_CLS && unrep.label !== "已生效" && !/已生效/.test(unrep.label),
    "设备未回报不显示已生效（不假绿——卡第4点验收）", unrep);
  ok(unrep.cls !== PENDING_CLS && unrep.cls !== FAILED_CLS, "设备未回报不绿不红（中性灰独占）", unrep.cls);
  // 影子行缺失（configState 整体缺）→ 中性 + note 原因
  const noCs = badge({ domain: "device.x.runtime_window" }, null);
  ok(noCs.cls === UNK_CLS && /configAck\/301/.test(noCs.reason), "影子行缺失 → 中性灰如实（不假版本）", noCs);
  // 0/0/0 → 不显示已生效（desired=0 无合同）
  const zero = badge({ configState: { versions: { desired: 0, persisted: 0, runtime: 0 }, runtimeStatus: "applied" } }, null);
  ok(zero.cls !== APPLIED_CLS, "0/0/0 applied 也不显示已生效（desired=0 无生效合同）", zero);
}

/* ---------- B. 渲染面（四设备四态同屏） ---------- */
section("B. 设置页渲染（四态同屏 + restartRestored + 期望值/版本列 + 审计补全）");
{
  settingsBody = {
    guard: { l1WindowSeconds: 60, l1MaxPerTx: 10, whitelistDefaultDeny: false, source: "default" },
    breaker: { state: "closed", windowSeconds: 60, minSamples: 5, threshold: 0.5, cooldownSeconds: 120, closeSamples: 3, source: "default" },
    encryption: { enabled: false, note: "synthetic" },
    eventCallbacks: { pushEventCallback: true, pushImage: false, source: "default" },
    deviceConfigs: [SYNTH.applied, SYNTH.pendingFresh, SYNTH.pendingNoDispatch, SYNTH.unreportable, SYNTH.failed],
    counts: { activeTokens: 1, whitelistEntries: 0 },
  };
  sandbox.renderSettings();
  await settle(); await settle();
  const box = els["dev-cfg"];
  const rendered = String(box.innerHTML);
  ok(box.className === "", "dev-cfg 已脱离 dim 加载态", box.className);
  ok(rendered.indexOf(SYNTH.applied.domain) >= 0 && rendered.indexOf(SYNTH.failed.domain) >= 0, "设备域键逐行呈现");
  ok(/class='pill st-succeeded'>已生效/.test(rendered), "已生效行：success 徽标");
  ok(/class='pill warn'>待应用/.test(rendered), "待应用行：warning 徽标");
  ok(rendered.indexOf(">下发配置</button>") >= 0, "未下发的待应用行带「下发配置」行内键（保存后须下发 601 才有回报）");
  ok(/class='pill st-failed'>收敛失败/.test(rendered), "收敛失败行：error 徽标");
  ok(/class='pill unk'>设备未回报/.test(rendered), "设备未回报行：unknown 中性灰徽标");
  ok(rendered.indexOf("重启后已从持久化恢复") >= 0 && /class='pill info'/.test(rendered),
    "restartRestored info 徽标（淡底信息族）呈现", null);
  ok(rendered.indexOf("480–1080") >= 0 && rendered.indexOf("600–1100") >= 0, "期望值（运行时段）列呈现");
  ok(/2\/2\/2/.test(rendered) && /3\/1\/1/.test(rendered), "d/p/r 版本列呈现");
  // 审计补全：failed 行下发时间（v2 当前版本）+ 最近失败原因；旧版本下发不算当前下发
  ok(rendered.indexOf("cmd-synth-601-0001") < 0, "渲染不落 commandId 噪声（下发时间以时间呈现）");
  // failed 态走 runtimeStatus 分支：reason=审计 detail（esc 后）
  ok(rendered.indexOf("最近失败：dispatchError=模拟下发失败&lt;script&gt;") >= 0,
    "收敛失败：最近失败原因来自 config_reconcile_failed 审计（esc 转义）");
  ok(rendered.indexOf("<script>alert(1)</script>") < 0, "审计 detail 中的脚本注入不得以原始 HTML 落页");
  // unreportable 行不显示已生效（且该行无 success 类）
  {
    const rows = rendered.split("<tr>").slice(1);
    const unrepRow = rows.find(r => r.indexOf(SYNTH.unreportable.domain) >= 0) || "";
    ok(unrepRow.indexOf("已生效") < 0 && unrepRow.indexOf("st-succeeded") < 0,
      "unreportable 行不含「已生效」/success 类（不假绿）", unrepRow.slice(0, 200));
    ok(unrepRow.indexOf("st-failed") < 0 && unrepRow.indexOf(">待应用<") < 0,
      "unreportable 行不含红/黄态（中性灰独占）", unrepRow.slice(0, 200));
  }
  // 三类审计取数（kind 过滤 + limit）
  const kinds = fetchLog.filter(f => f.path.indexOf("/api/v1/admin/logs/audit?kind=config_") === 0).map(f => f.path.split("kind=")[1].split("&")[0]);
  ok(["config_dispatched", "config_reconcile_failed", "config_ack_rejected"].every(k => kinds.indexOf(k) >= 0),
    "审计补全三类 kind 过滤取数", kinds);
  // 图例（卡第4点：图例随设置页编号分区嵌入）
  const pageHtml = html.slice(html.indexOf("设备域配置四态徽标"), html.indexOf("设备域配置四态徽标") + 4000);
  ok(/pill st-succeeded'>已生效/.test(pageHtml) && /pill warn'>待应用/.test(pageHtml) &&
     /pill st-failed'>收敛失败/.test(pageHtml) && /pill unk'>设备未回报/.test(pageHtml),
    "设置页 07 分区图例四态齐全（徽标带状态点形态）");
}

/* ---------- C. 交互链（重新下发 → 确认 → POST reconcile） ---------- */
section("C. 交互链：「重新下发」确认弹层 → POST reconcile → 下发≠生效回执");
{
  fetchLog.length = 0;
  const btns = sandbox.document.querySelectorAll("[data-devcfg='" + SYNTH.failed.domain + "']");
  ok(btns.length === 1 && typeof btns[0].onclick === "function", "收敛失败行「重新下发」键已挂接", btns.length);
  ok(/重新下发/.test(String(els["dev-cfg"].innerHTML)), "行内键文案=「重新下发」");
  btns[0].onclick();
  const modal = String(els["modal-box"].innerHTML);
  ok(modal.indexOf("确认下发") >= 0 && modal.indexOf("下发≠生效") >= 0 && modal.indexOf(SYNTH.failed.domain) >= 0,
    "确认弹层：按 desired 下发 601 + 下发≠生效影响说明", modal.slice(0, 160));
  els["modal-ok"].onclick();
  await settle(); await settle();
  const post = fetchLog.filter(f => f.method === "POST" && f.path === "/api/v1/admin/settings/" + SYNTH.failed.domain + "/reconcile");
  ok(post.length === 1, "确认后恰一次 POST /settings/{domain}/reconcile（encodeURIComponent 域键）", fetchLog.filter(f => f.method === "POST"));
  ok(String(els["okmsg"].textContent).indexOf("已下发 601") >= 0 && String(els["okmsg"].textContent).indexOf("下发≠生效") >= 0,
    "回执文案：已下发 601+等待 configAck/301 双回报（下发≠生效）", els["okmsg"].textContent);
}

/* ---------- D. tokens 门禁（禁硬编码色值） ---------- */
section("D. tokens 门禁（--success/--warning/--error/--unknown 语义色四件套经 var() 引用）");
{
  const cssBlock = html.slice(html.indexOf("<style>"), html.indexOf("</style>"));
  const ruleOf = (needle) => {
    const i = cssBlock.indexOf(needle);
    if (i < 0) return "";
    const j = cssBlock.indexOf("}", i);
    return cssBlock.slice(i, j);
  };
  const okRule = ruleOf(".pill.on, .pill.st-delivered"), warnRule = ruleOf(".pill.st-pending, .pill.warn"),
    errRule = ruleOf(".pill.off, .pill.st-dead"), unkRule = ruleOf(".pill.st-skipped, .pill.unk"),
    infoRule = ruleOf(".pill.info");
  ok(/var\(--ok-tx\)/.test(okRule) && /var\(--ok-line\)/.test(okRule) && /var\(--ok-bg\)/.test(okRule),
    "已生效=--success 族（st-succeeded → var(--ok-*)）", okRule);
  ok(/var\(--warn-tx\)/.test(warnRule) && /var\(--warn-bg\)/.test(warnRule),
    "待应用=--warning 族（warn → var(--warn-*)）", warnRule);
  ok(/var\(--err-tx\)/.test(errRule) && /var\(--err-bg\)/.test(errRule),
    "收敛失败=--error 族（st-failed → var(--err-*)）", errRule);
  ok(/var\(--unk-tx\)/.test(unkRule) && /var\(--unk-bg\)/.test(unkRule),
    "设备未回报=--unknown 族（unk → var(--unk-*)）", unkRule);
  ok(/var\(--info-tx\)/.test(infoRule) && /var\(--info-bg\)/.test(infoRule),
    "restartRestored=info 淡底族（info → var(--info-*)）", infoRule);
  const five = [okRule, warnRule, errRule, unkRule, infoRule].join(" ");
  ok(!/#[0-9a-fA-F]{3,8}\b/.test(five), "五条徽标规则零硬编码色值（全部 var() 引用）", five);
  ok(/--ok:var\(--green-400\)/.test(cssBlock) && /--warn:var\(--amber-400\)/.test(cssBlock) &&
     /--err:var\(--red-400\)/.test(cssBlock) && /--unk:var\(--slate-400\)/.test(cssBlock),
    "Q1 语义映射层在位（--ok/--warn/--err/--unk 四件套单一事实源）");
  // 新增 07 分区标记内无内联色值（style='color:#…' 之类）——切片止于本 section 结束
  const sectionStart = html.indexOf("设备域配置四态徽标");
  const sectionEnd = html.indexOf("</section>", sectionStart);
  const sectionHtml = html.slice(sectionStart - 200, sectionEnd > 0 ? sectionEnd : sectionStart + 4200);
  ok(!/style='[^']*#/.test(sectionHtml) && !/style="[^"]*#/.test(sectionHtml), "07 分区无内联硬编码色值", null);
}

/* ---------- E. 降级面（缺节/空数组/审计失败——不假态） ---------- */
section("E. 降级面（deviceConfigs 缺失/空/审计读取失败）");
{
  const prev = settingsBody;
  settingsBody = { guard: { l1WindowSeconds: 60, l1MaxPerTx: 10, whitelistDefaultDeny: false, source: "default" }, counts: {} };
  sandbox.renderSettings();
  await settle();
  ok(String(els["dev-cfg"].textContent).indexOf("deviceConfigs 节未上报") >= 0 && els["dev-cfg"].className === "dim",
    "deviceConfigs 节缺失 → 如实「未上报·不显示假态」", els["dev-cfg"].textContent.slice(0, 80));
  settingsBody = Object.assign({}, prev, { deviceConfigs: [] });
  sandbox.renderSettings();
  await settle();
  ok(String(els["dev-cfg"].textContent).indexOf("暂无设备域配置") >= 0, "空数组 → 空态说明（含保存面指引）");
  settingsBody = prev;
  auditFail = true;
  sandbox.renderSettings();
  await settle(); await settle();
  const degraded = String(els["dev-cfg"].innerHTML);
  ok(/class='pill st-failed'>收敛失败/.test(degraded) && /审计读取失败/.test(degraded),
    "审计读取失败：四态照出（版本/状态来自 settings），时间/原因标注不全提示", degraded.slice(0, 160));
  auditFail = false;
}

console.log("\n结果：" + passed + " 过 / " + failed + " 败");
process.exit(failed ? 1 : 0);
