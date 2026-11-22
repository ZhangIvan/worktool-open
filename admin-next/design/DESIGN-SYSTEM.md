# WT·调度台 · 视觉系统 v2 — 设计系统说明

配套静态稿:`design/preview.html`(单文件,零外部请求,双击即开;顶部可切深浅)。
概念一句话:**调度台账(dispatch ledger)——状态即墨色**。瓷白为面,墨黑为文,发丝线为界;
发生过的事用实墨,未证实的事只有描边;彩色只表达状态,其余一切都是灰阶;
数字一律等宽。克制即高级。

---

## 1 纪律(硬约束,冲突时以本仓规范优先)

| # | 纪律 | 落法 |
|---|------|------|
| 1 | 扁平 | 零渐变、零阴影、零发光、零纹理;全部边框 0.5px 发丝线 |
| 2 | 彩色只表状态 | 四色 ok/warn/fault/idle + 唯一交互色墨青(pine);无装饰色 |
| 3 | 状态语法 | 实心圆点 = 已发生/在线;描边空圈 = 未证实/离线;色点旁必有可读文字,不许裸色块 |
| 4 | 等宽数字 | `.num` = mono + `font-variant-numeric: tabular-nums`,数字列右对齐 |
| 5 | 字重 | 只有 400/500;`b, strong { font-weight: 500 }` 全局兜底 |
| 6 | 英文句首大写 | `dry-run` / `same-origin` / `queued` 小写原文,不全大写、不加字距 |
| 7 | 暗色模式 | `html.dark` 整组令牌翻转;初始跟随 `prefers-color-scheme`,手动切换记忆 `localStorage('wt-theme')` |
| 8 | 零外联 | 无 webfont、无 CDN、无网络图片;图标一律手绘内联 SVG(1.5px 描边、24 视窗、`stroke: currentColor` 经 `<use>` 继承) |
| 9 | 空态指路 | 例:"舰队为空——到设备页签发配对码,App 填 6 位码入列" |
| 10 | 密度 | 运维台账风:正文 13px,粘性表头,行 hover 微反馈(90ms) |

---

## 2 令牌表

### 2.1 色彩(CSS 变量,亮 / 暗两套)

| 令牌 | 亮 | 暗 | 用途 |
|---|---|---|---|
| `--surface-0` | `#f1f3f0` | `#101412` | 页面底(瓷) |
| `--surface-1` | `#ffffff` | `#171c19` | 面板 / 卡片(白瓷) |
| `--surface-2` | `#f6f8f5` | `#1d2320` | 内嵌区:表头、代码块、hover 行 |
| `--text-primary` | `#1c221f` | `#e8ece8` | 墨(正文/标题) |
| `--text-secondary` | `#59635d` | `#a3ada6` | 石墨(次要文字) |
| `--text-muted` | `#8a948e` | `#7f8983` | 浅石墨(占位/微注) |
| `--border` | `#dfe4dd` | `#272e2a` | 发丝线(0.5px) |
| `--border-strong` | `#c6cfc6` | `#3b453e` | 强发丝线(控件/表头下边) |
| `--accent` | `#0d5a53` | `#4cc4ae` | 墨青:链接/主按钮/选中/波形 |
| `--accent-deep` | `#093f3a` | `#6bd4c0` | 墨青 hover |
| `--accent-tint` | `#e6efec` | `rgba(76,196,174,.13)` | 选中底 |
| `--accent-ink` | `#0a4c46` | `#bfe9df` | 青底上的文字 |
| `--on-accent` | `#ffffff` | `#0d1a16` | 青面按钮上的文字 |
| `--ok` | `#0e7a64` | `#41bd9c` | 成功 / active / 已投递 / 已批准 |
| `--warn` | `#96660a` | `#d2a03e` | 待决 / 重试 / 暂停 |
| `--fault` | `#b23a2b` | `#e2694f` | 失败 / 驳回 / 超时 / 错误码 |
| `--idle` | `#76817a` | `#8a958e` | 排队 / 离线 / 未知(描边) |
| `--toast-bg` / `--toast-fg` | `#1c221f` / `#f2f5f1` | `#e8ece8` / `#171c19` | toast 墨底反白,两模式互反 |

### 2.2 字体

| 项 | 值 |
|---|---|
| UI 字族 | `system-ui, -apple-system, 'Segoe UI', 'PingFang SC', 'HarmonyOS Sans SC', 'MiSans', 'Microsoft YaHei', sans-serif`(系统栈,零外联) |
| 数据字族 | `ui-monospace, 'Cascadia Mono', 'SF Mono', Consolas, 'Roboto Mono', monospace` |
| 字号阶梯 | h1 22 / h2 18 / h3 16 / 正文 13 / 辅助 12 / 说明 11.5 / 微注 11 / 闸门大数 26 / 配对码 16(0.12em 字距) |
| 字重 | 400、500,别无其他 |
| 行高 | 1.55 |
| 数字 | `.num` = 数据字族 + tabular-nums + -0.01em;`td.num, th.num` 右对齐,例外用 `.ta-l` |

### 2.3 间距 / 圆角 / 骨架

| 项 | 值 |
|---|---|
| 间距 | 4px 网格:4 / 8 / 12 / 16 / 20 / 24 / 32;表格单元格 8px 12px |
| 圆角 | 控件(按钮/输入/表/徽记容器)`--r-ctl: 8px`;卡片/面板/外框 `--r-card: 12px`;tag 4px;胶囊 999px |
| 骨架 | 书脊 232px,顶栏 52px,内容内边距 22/26,舰队格 180px 定宽 |
| 边线 | `--hairline: 0.5px solid var(--border)`;单侧强调(notice 左 3px)必须伴随全边框,才保圆角 |

### 2.4 状态语法(徽记映射,与 `ui/util.ts stateGlyph()` 一致)

| 语义 | 形 | 色 | 台账用例 |
|---|---|---|---|
| 成功 / active / 已投递 / 已批准 | 实心点 | ok | `成功` `active · 调度中` |
| 在线会话 / 执行中 | 实心点 + 呼吸(1.9s) | 墨青 | `会话在线` `执行中` |
| 待审批 / 重试中 / 暂停 | 实心点 | warn | `重试中` `paused · 已暂停` |
| 失败 / 驳回 / 超时 | 实心点 + 红字 | fault | `失败` `已驳回`、errCode |
| 排队 / 离线 / 未知 | **描边空圈** | idle | `排队中` `离线` |
| 干跑(dryRun) | 虚线徽记 | warn 墨 | `干跑` |
| 闸门告警 | 数字着色,不加底色 | warn=温 / fault=热 | 待审批 1(warm)、错误率 4.2%(hot) |

---

## 3 组件清单(preview.html 中的类名)

| 组件 | 类名 | 要点 |
|---|---|---|
| 书脊导航 | `.spine` `.spine-brand` `.capsule` `a.nav(.active)` `.nav-count` `.spine-foot` | 品牌墨青 mono;分组小标 11px;激活 = 青底 + 左 2px 青边;胶囊呼吸点示舰队 |
| 顶栏 | `.topbar` `.jump` `.kbd` `.env-chip` | 15px 标题 + mono 面包屑;跳转器 + Ctrl K;same-origin 虚线胶囊 |
| 舰队格 | `.fleet-band` `.fleet-cell(.is-off)` `.fc-bars` | 9 柱波形:在线墨青变高、离线 idle 3px 平桩;点格跳设备页 |
| 闸门卡 | `.gates` `.gate(.is-warm/.is-hot)` `a.gate-link` | 四格连体,0.5px 分隔;26px mono 数字;warm/hot 只着数字色 |
| 台账表 | `.ledger` `.ledger-scroll` `.cell-sub` | 粘性表头(surface-2 底);行 hover surface-2;两行单元格主+辅;`.num` 右对齐 |
| 状态徽记 | `.glyph g-ok/g-run/g-warn/g-fault/g-idle` | 见 2.4;文字永随点 |
| 标签 | `.tag` `.tag-dry(虚线)` `.tag-warn/.tag-fault/.tag-acc` | mono 10.5px;干跑虚线 = "不是真执行" |
| 舰队空态 | `.empty` + `.hint` | 指路文案:"舰队为空——到设备页签发配对码" |
| 提示条 | `.notice(.is-warn)` `.paircode` | 全边框 + 左 3px 语义色;配对码墨青大字 |
| toast | `.toast-dock` `.toast(.is-fault)` | 墨底反白、0.5px 描边立边,无阴影 |
| 过滤条 | `.filterbar` `.seg` `.fb-input` | 状态分段(mono 原值,aria-pressed);类型/目标 mono 输入 |
| 分页 | `.pager` `.pages` | "N 条 · 每页 M" + 数字页钮 |
| 抽屉 | `.drawer-demo`(静态示意)`.kv` | kv 两栏 120px/1fr,dd 全 mono;落地版为右侧滑入抽屉 |
| 轨迹时间线 | `.trail li(.warn/.fault/.pending)` `.code` `.sub` | 已发生 = 实心墨点 + 发丝连线;warn/fault 节点着色;pending 空圈;E 码 mono |
| 代码块 | `pre.codeblock` | surface-2 底 + 发丝边,mono 11.5px |
| 审批卡 | `.appr-card` `.appr-head` `.appr-line` `.appr-actions` | L2 待决:审批号 mono + 风险徽记 + 等待时长;载荷代码块;批准(青)/驳回(朱) + 理由输入 |
| 表单 | `.field` `.field-row` `.check` | 输入 0.5px 强边、8px 圆角;聚焦 outline 2px 墨青(不用 box-shadow) |
| 图标 | `svg.i` / sprite `#i-*` | 1.5px 描边、24 视窗、round cap;尺寸 `.i` 16 / `.i-sm` 14 / `.i-lg` 18;描边属性设在 svg 上靠继承穿透 `<use>` 影子树 |

---

## 4 与现有 `src/ui/tokens.css` 的 diff 要点

1. **命名对齐规范**:`--porcelain/--panel/--panel-deep` → `--surface-0/1/2`;`--ink/--ink-strong/--graphite/--graphite-soft` → `--text-primary/--text-secondary/--text-muted`;`--hairline(/-strong)` → `--border(/-strong)`。墨青 `--pine*` → `--accent*`(语义更中性)。
2. **圆角分级**:单一 `--radius: 6px` → `--r-ctl: 8px`(控件/表)+ `--r-card: 12px`(卡片/面板/外框)。
3. **字重收敛**:550/600/650 全部收为 500;`b, strong` 全局 500(消灭浏览器 700 默认)。正文字号 13.5 → 13。
4. **阴影清零**:`.jump-list/.drawer/.toast` 的 box-shadow → 0.5px 描边立边;输入框聚焦 box-shadow 光环 → `outline: 2px solid var(--accent)`。
5. **骨架屏去渐变**:`.skel` 的 linear-gradient 光扫 → surface-2 底 + 透明度呼吸(纪律 1)。
6. **图标体系**:字符符号(⌕、Ⅱ)与空白 → 手绘内联 SVG sprite;Tabler webfont 不可用(零外联),也不引入。
7. **暗色令牌集(新增)**:`html.dark { … }` 整组翻转 + 启动脚本读 `prefers-color-scheme` / localStorage,防闪烁。现有文件完全没有暗色。
8. **状态语法成文**:`.glyph` 的 run 用墨青呼吸点,queued/offline 统一描边空圈——沿用现有 `stateGlyph()` 映射,只是把规则写成上表。
9. **新增构件**:`.seg` 分段过滤、`.trail` 连线升级(节点连线 + warn/fault 着色)、`.appr-card` 审批卡、`tr.cmd-detail` 展开行、`.ledger-scroll` 粘性表头滚动容器、`.ta-l` 数字左对齐例外。
10. **保留不动**:`.fleet-cell` 波形算法、`.gates` 四连格、`.kv`、`.notice` 左条语义、`.kbd`、`.env-chip`、nav 结构与命名——React 侧几乎零重构。

## 5 落地到 React 的映射说明

| 静态稿 | React 落点 | 动作 |
|---|---|---|
| `:root` / `html.dark` 令牌段 | `src/ui/tokens.css` | 整段替换现 `:root`;类样式按 preview 逐条更新(类名多数沿用) |
| `.frame` 骨架 | `App.tsx` 的 `.shell` | 改名或保留;`NAV` 分组、`FleetCapsule`、`Jump` 不动 |
| `svg.i` sprite | 新建 `src/ui/icons.tsx` | `<Icon name="phone"/>` 输出 `<svg class="i"><use href="#i-phone"/></svg>`;sprite 挂在 `index.html` 或组件内联 |
| `.ledger` / `.ledger-scroll` | `ui/kit.tsx DataTable` | 表包一层滚动容器;`th.num/td.num` 列定义已有 `num: true` 字段,直接对上 |
| `.glyph g-*` | `ui/kit.tsx Glyph` + `util.ts stateGlyph` | cls 换成 `g-ok/g-run/…`;映射函数零改动 |
| `.fleet-cell` / `.fc-bars` | `views/Overview.tsx FleetCell/pulseBars` | 算法保留;离线柱改 3px 平桩(class `is-off` 自带) |
| `.gates` / `.gate.is-warm/.is-hot` | `views/Overview.tsx` | 结构不变;数字 26px/500;可点的包 `a.gate-link` |
| `tr.cmd-detail` + `.trail` | `views/Commands.tsx DetailDrawer` | 表内展开行用于快速审计;抽屉保留完整版(kv + trail + payload);trail li 加 `warn/fault/pending` 类 |
| `.appr-card` | `views/Approvals.tsx` | 待决从表格行升级为卡片;历史表沿用 ledger |
| `.filterbar .seg` | `views/Commands.tsx` 过滤条 | select 可先保留;分段过滤做增强(aria-pressed) |
| 主题切换 | 新建 `src/state/theme.ts` | 操作 `documentElement.classList('dark')` + localStorage;初始化在 `index.html` 内联脚本防闪 |
| 静态稿 `data-demo` / `data-copy` | — | 仅演示开关;落地换成真实 API 与剪贴板调用,toast 文案去掉"演示稿"前缀 |

## 6 交付自查

无渐变 ✓ 无阴影 ✓ 彩色只表状态(墨青为唯一交互色)✓ 暗色全量可读 ✓
数字全部等宽右对齐 ✓ 字重仅 400/500 ✓ 中文 UI、英文句首大写 ✓ 零外部请求 ✓
字段与结构照抄 `api/types.ts`(devicesTotal/queuedCommands/pendingApprovals/deviceId/epoch/tokenVersion/commandId/terminalState/errorCode/riskClass/dryRun/approvalId…)✓

## 9. 文案禁令(界面)

- 界面 = 数据 + 控件标签 + 状态词 + 极短动作提示。**不陈述需求、理念、部署形态**:
  "数据不出内网""零外联""双令牌分持""fail-closed""调度台账"等自我介绍句一律不上界面。
- 术语:**dry-run**(不用"干跑")。
- 黑名单词:诚实 / 纪律 / 舰桥 / 零遥测 / 零外联 / 语义 / 如实登记 / 设计内 / 启封。
- 黑名单样式:全大写眉标题、间隔点串联、破折号对偶句、"关键词——片段"、装饰性
  monospace(数据列除外)、箭头缀尾、每卡后跟灰色解释行、同构卡片阵列。
- 空态一句话;错误态给动作。mock 数据像生产日志(保留真实错误串,时间跨度数日)。
- 交付前 grep 黑名单自检,零命中才可交付。

## 10. 指令可读性(UX 铁律,2026-11-20 用户复核追加)

- **编号永远与中文名成对出现**:表格里"发送文本消息 203"两行式(名 13px/编号小号 mono 等宽),
  下拉里"发送文本消息(203)",绝不出现裸编号。
- 指令筛选用**分组下拉**(optgroup=服务端目录分组:消息·发送/群·写操作/查询…),不用"输入编号"文本框。
- 状态与风险用**服务端官方中文图例**(catalog 的 statusLegend/riskLegend):成功/失败/已入队;只读/低风险写/高风险。
  不自造映射,不显示英文状态词。
- 详情抽屉展示:中文名 + 编号 + 风险中文 + 必填参数清单(catalog.required)。
- 已知上游数据问题登记:catalog 中 203/204/205 等发送类标为 L0(只读),与服务端审批实践不符,
  待上游修正;前端如实渲染不私自改写。
