# WorkTool-Open Android 客户端 · UI 设计规范 v2

配套可视化稿:`design/android-ui/preview.html`(5 屏 × 393×852,亮/暗切换,零外部请求)。
适用范围:`android/app`(传统 View XML,零外部 UI 库,minSdk 26 / targetSdk 34)。

---

## 0. 定位与气质

**设备台账(deck log)**:与管理台「调度台账」同一套语言:瓷白底、墨色文、发丝线、
松墨青唯一交互色;彩色只表达状态;数据一律等宽。
App 是设备主人每天看的界面,文案只写"标签 + 状态 + 一句动作提示",不写说明性长句,
不陈述产品理念(全文案禁令见第 7 节)。

五条规则(全仓沿用):

1. **彩色只表达状态**:在线绿 / 告警琥珀 / 故障朱 / 未证灰。其余一切灰阶 + 墨青交互色。
2. **扁平**:无渐变、无阴影、无发光;分隔一律 1dp 发丝线。
3. **字重只有 400/500 两档**;时间戳 / seq / epoch / RTT / TTL 等**数字全部等宽**(tabular)。
4. **状态语法**:实心点 = 已发生 / 已证实;描边圈 = 未证实;**色点必须配文字**。
5. **中文 UI**;空态指路(下一步动作),错误态给动作而非道歉;图标 = 1.5dp 描边矢量,禁 emoji。

---

## 1. 设计令牌

### 1.1 色彩(values/colors.xml → `wt_*` 前缀;暗色放 values-night/colors.xml 同名覆盖)

| 令牌 | 亮色 | 暗色(MIUI) | 用途 |
|---|---|---|---|
| `wt_porcelain` | `#F3F5F2` | `#131714` | 窗口底 / 页面画布 |
| `wt_panel` | `#FFFFFF` | `#1B211E` | 卡片 / 顶栏 / 底部导航 |
| `wt_panel_deep` | `#FAFBFA` | `#232A26` | 卡内嵌区(指令详情面板、链路卡内嵌行) |
| `wt_ink` | `#1B211E` | `#E6EBE7` | 正文 / 标题 |
| `wt_ink_strong` | `#101512` | `#F4F7F4` | 强调标题(少用) |
| `wt_graphite` | `#59635D` | `#A4AEA8` | 次要文字 |
| `wt_graphite_soft` | `#8A948E` | `#74807A` | 占位 / 辅助 / 分组标签 |
| `wt_hairline` | `#E2E6E1` | `#2C3430` | 卡内分隔线、卡边框 |
| `wt_hairline_strong` | `#CCD3CC` | `#3E4844` | 控件描边、开关关态轨道、链路连线 |
| `wt_pine` | `#0D5A53` | `#6FB8AD` | 唯一交互色:主按钮、链接、开关开态、选中 Tab、输入聚焦 |
| `wt_pine_deep` | `#093F3A` | `#9BD2C8` | 墨青底上的文字 / 选中分段文字 |
| `wt_pine_tint` | `#E7EFEC` | `#1C2E2A` | 选中分段底、选中行底 |
| `wt_on_pine` | `#FFFFFF` | `#0C1F1C` | 主按钮文字(暗色下墨青变浅,文字反深) |
| `wt_ok` | `#0E7A64` | `#4CB39A` | 状态:在线 / 成功 / 正常 |
| `wt_warn` | `#96660A` | `#D2A24A` | 状态:告警 / 未验证 / 重连中 |
| `wt_fault` | `#BA3A2B` | `#E0756A` | 状态:故障 / 拒绝 / 破坏性操作 |
| `wt_idle` | `#6E7873` | `#7C8680` | 状态:未装配 / 未知 / 离线 |

对比度自检:亮色 `wt_graphite`(#59635D) on `#FFFFFF` ≈ 6.4:1;暗色全表 ≥ 4.5:1(正文)。
**旧 `primary #1E6FFF` 品牌蓝废弃**(彩色 ≠ 品牌装饰,交互色归墨青)。

### 1.2 字阶(sp;字重仅 400/500)

| 角色 | 规格 | 用途 |
|---|---|---|
| 页面大标题 | 20sp / 500 | 配对 / 引导页标题 |
| 顶栏标题 | 16sp / 500 | 状态 / 指令 / 设置 |
| 连接状态主行 | 16sp / 500 + 9dp 状态点 | 会话在线等 |
| 正文 | 14sp / 400 | 设置行标签、指令标题(13sp) |
| 次要 | 12–12.5sp / 400 | 说明、状态行 |
| 辅助 | 10.5–11sp / 400–500 | 分组标签(500 + letterSpacing 0.08em)、时间戳、seq |
| 数据 | 10.5–13sp 等宽 | 见 1.4 |

### 1.3 间距 / 圆角 / 尺寸(dp)

- 间距阶:4 / 8 / 10 / 12 / 14 / 16 / 20(无 24+ 大留白,工具密度)。
- 屏幕左右边距 14;卡片间垂直间隙 8;分组标签上下 4/2。
- 圆角:**卡片 12,控件(按钮/输入框/分段/内嵌面板) 8,风险小徽章 6**;开关轨道 = 胶囊(功能形状,唯一例外);状态点 = 正圆。
- 卡片:边框 1dp `wt_hairline`,内边距 12–14;**无阴影**(elevation=0)。
- 行高:设置行 ≥ 40(带说明 ~52);指令行 ~44;触控目标 ≥ 40×40。
- 顶栏 44 + 1dp 底发丝线;底部导航 58 + 手势区;图标 22dp。

### 1.4 等宽数字

所有 seq / epoch / RTT / 延迟 / 时间戳 / TTL / 版本 / 端口 / 风险级 / 指令号:
`android:fontFamily="monospace"`(或随包内置 JetBrainsMono-Regular 更整齐),
API 24+ 可加 `android:fontFeatureSettings="tnum"`。文案混排时仅数字段用 mono
(TextView 富文本或相邻两个 TextView,不做整句 mono)。

---

## 2. 状态语法(一页,与管理台同源)

| 符号 | 形状 | 含义 | 示例 |
|---|---|---|---|
| 实心点 `wt_ok` | 9dp 圆 | 已发生且正常 | 会话在线 / 指令 501 成功 |
| 实心点 `wt_warn` | 9dp 圆 | 已发生的降级 / 告警事实 | 可信发送 关闭 |
| 实心点 `wt_fault` | 9dp 圆 | 已发生的故障 | 指令被拒 / 心跳丢失 |
| 实心点 `wt_idle` | 9dp 圆 | 已发生的"不存在"事实 | 可靠面 未启用 / 企微未安装 |
| 描边圈 `wt_warn` | 9dp 圆 + 1.5dp 描边 | **未证实** | 企微 5.0.13 未验证 |
| 描边圈 `wt_idle` | 同上 | 未观测 / 未知 | RTT 未知 |
| 描边圈 `wt_pine` | 同上 | 有意不执行 | 预览(dry-run)结果 |

判定口诀:**先定"是否已证实"(实心/描边),再定"什么状态"(四色)**。
色点永远伴随文字(点只做定位锚,含义写在文字里)。诊断时间线的点 = 事件严重级实心点 + 左侧 1dp 竖轨。

**RTT 彩条规则保留**(采纳项 #8):<100ms 绿 / <999ms 琥珀 / ≥1000ms 朱 / 未知灰,只染数字与单位,不整行染色。

---

## 3. 组件规格(→ XML 映射)

全部可用平台组件 + shape/vector drawable 实现,**不引入 Material Components 库**。

| 组件 | 规格 | XML 实现 |
|---|---|---|
| 卡片 | 12dp 圆角,1dp `wt_hairline` 边,`wt_panel` 底,padding 12/14 | `bg_card.xml`(shape)替换现 `bg_card`(去圆角 16/去阴影) |
| 主按钮 | 高 40,8dp 圆角,底 `wt_pine`,字 `wt_on_pine` 13.5sp | `bg_btn_pine.xml` + 无边框 Button(`backgroundTint` 不用,直接 background) |
| 次按钮 | 1dp `wt_hairline_strong` 描边,`wt_panel` 底,字 `wt_ink` | `bg_btn_outline.xml` |
| 破坏性按钮 | 1dp `wt_fault` 描边,字 `wt_fault`(停止会话/断开配对/清空队列) | `bg_btn_fault.xml` |
| 墨青描边按钮 | 1dp `wt_pine` 描边,字 `wt_pine`(dry-run 预览/启动会话) | `bg_btn_pineo.xml` |
| 开关 | 轨道 40×22 胶囊:关 `wt_hairline_strong` / 开 `wt_pine`;拇指 18dp 白圆 + 1dp 描边 | `Switch` + `track`/`thumb` 自绘 drawable(selector);禁用用 alpha 0.4 |
| 分段控件 | 外框 1dp `wt_hairline_strong` 8dp;选中段底 `wt_pine_tint` 字 `wt_pine_deep` 13sp/500 | 两个 Button + `bg_seg_*.xml`,等 weight |
| 输入框 | 高 46–48,1dp `wt_hairline_strong`,聚焦 `wt_pine`,8dp 圆角,mono 内容 | `bg_input.xml` + `state_focused` selector |
| 配对码格 | 6 格,每格 50dp 高,8dp 圆角,已填格描边 `wt_pine` | 六个 TextView 网格或单一 EditText letterSpacing |
| 设置行 | 标签 13sp + 说明 10.5sp `wt_graphite`;右侧 值(mono)/开关/chevron;行间 1dp 发丝线(卡内全宽) | LinearLayout 行 + divider |
| 列表分组标签 | 10.5sp/500 `wt_graphite_soft`,letterSpacing 0.08em,卡外 2dp | TextView,沿用 `item_catalog_section` 思路 |
| 底部导航 | 58dp `wt_panel` + 顶 1dp 发丝线;图标 22dp 1.5dp 描边 + 10.5sp 标签;选中 `wt_pine`(图标+文字染色) | 现三 TextView 结构保留,加 ImageView + tint selector |
| 风险徽章 | 6dp 圆角 1dp `wt_hairline_strong` 描边,mono 10sp `wt_graphite`(L1/L2/上报/只读/本地) | `bg_chip.xml` + TextView;**不着色**(风险是属性不是运行态) |
| 顶栏 | 44dp `wt_panel`,标题 16sp/500,右侧可挂 mono 辅助(v0.4.7),底发丝线 | LinearLayout,替换主题默认 actionBar |
| 链路三段 | 三节点(9dp 点 + 12.5sp/500 标签 + mono 10.5sp 副标)× 两条 1dp `wt_hairline_strong` 连线 | ConstraintLayout 横向链 / LinearLayout + weight 连线 View |
| 诊断时间线 | 行 = 时间(mono 10.5sp, 50dp 列)+ 9dp 事件点 + 1dp 竖轨 + 12sp 文本 | 自定义 item 布局;点用 `dot_*.xml` |

图标:全部 24dp 网格 vector drawable,`android:strokeWidth="1.5"`,strokeLineCap/Joint=round,
`android:tint` 跟随文字色。清单:`ic_tab_status`(脉冲折线)/`ic_tab_commands`(列表滑块)/
`ic_tab_settings`(三滑杆)/`ic_back`/`ic_chevron_right`/`ic_check`/`ic_pause`/`ic_shield`/`ic_link_probe`。
**现有 `⚠️`/`✓` emoji TextView 一律替换为 drawable**。

---

## 4. 各屏信息架构与状态列表

### 4.1 状态页 v2(核心屏)

```
顶栏:状态 | v0.4.7(mono)
├ 连接状态卡
│  ├ 主行:[● ok] 会话在线 …… RTT 5 ms(ok 染色)+「心跳 14 s 前」(mono)
│  ├ 链路三段:服务端(TLS 5 ms)— 会话(epoch 12041)— 无障碍(已连接)
│  ├ 发丝线后:设备 ID / 会话 ID(mono 10.5sp 两行)
│  └ [◯ warn] 企微 5.0.13 未验证 …… 建议先跑一条只读指令
├ 指令执行卡
│  ├ [● warn] 可信发送 关闭(企微账号未核验)
│  ├ [● idle] 可靠面 未启用(lab 构建)
│  └ [● ok] 消息采集 运行中
├ 最近指令卡(3 条,链接「全部指令」)
│  行 = #seq(mono)| 标题+指令号 | 状态点+结果+耗时 | 时间戳(mono)
└ 诊断事件卡(4 行 + 「查看全部」)时间线;事件文案带真实噪点(如「WS 重连(第 2 次)」)
```

链路三段的状态矩阵(每节点独立着色):

| 段 | 实心 ok | 实心 warn | 描边 warn | 实心 idle |
|---|---|---|---|---|
| 服务端 | 连接开 + RTT<100ms | RTT≥100ms / 重连中(第 N 次) | — | 未启动 / 未配对 |
| 会话 | 握手通过 | 握手中 / 重连中 | — | 未启动 |
| 无障碍 | instance 已连接 | — | **已授权未绑定(MIUI 绑定延迟)** | 未授权 |

状态文案状态机(沿用现 RobotStatusComputer / W2G-1 三态,只换视觉):在线 / 启动中 / 握手中 /
重连中(第 N 次)/ 离线 / 未启动 / 启动失败(前台服务失败、缺凭据、通用)。
无障碍警示块已并入链路第三段与指令执行卡,不再单独一大段灰字。

### 4.2 指令页

```
顶栏:指令 | 已同步 hh:mm(mono)
├ 分段:目录(53) | 待执行(2,暂停期入队数,mono 徽标)
├ dry-run 卡:标签「dry-run 关」+ 说明一行 + 开关(与设置页同源同态)
├ 分组标签:P0 快捷(8 条)
│  └ 指令行:标题 13sp | 指令号 mono + 风险徽章 | 右:上次结果(点+文字)
│     └ 详情展开(选中行):panel_deep 面板
│        ├ 上次执行轨迹:01 接收 02 发送检查(拒绝)03 回执,每步一行
│        ├ 参数名一行(titleList、receivedContent、atList)
│        └ [dry-run 预览] 按钮 + mono 预览块,末行写明「不会执行真实操作」
└ 分组标签:服务端目录(53 条,随服务端同步)
```

行状态列表:未执行(灰)/ ● 成功(ok)/ ● 拒绝(fault)/ ◯ 预览(dry-run,pine 描边)/
● 部分成功(warn)。待执行段:入队时间 + 指令号 + 「清空队列」破坏性按钮(确认对话框文案不变)。

### 4.3 设置页

分组卡:**服务器**(地址行[mono 值+chevron,点开=修改流程,说明"换地址需重新配对"] /
断开配对[fault]);**调度**(机器人[运行中● + 暂停按钮,两步恢复状态机文案:请求恢复→确认恢复→取消请求] /
运行时段[值 08:00–22:00] / dry-run / 跳过过期[值 TTL 2 小时] / 悬浮窗控制);**诊断**(日志上报 /
采集失败重试[值 0 首错即停] / 系统通知深链);**恢复**(说明一行 + 2×2 按钮:启动会话[pineo] /
停止会话[faulto] / 恢复历史 / 采集同意);页脚关于一行(版本号 + Apache-2.0)。
**每个开关必须带一行说明**(一句后果,不写第二句)。

### 4.4 配对页

顶栏(返回箭头 + 连接你的服务端)→ 第 1 步 地址输入(mono,placeholder `wss://your-server.example.com`)+
测试连接(次按钮)→ **连接测试卡**:TCP 端口(可达,mono 耗时)/ TLS 证书(自签,有效期)/
服务端接口(/healthz,版本),逐行独立点+文字,失败行给"下一步"文字动作 →
第 2 步 配对码(6 格 mono,旁注"服务端生成,5 分钟内有效")→ 主按钮「配对并绑定设备」→
底部常驻无障碍状态卡(三态,描边 warn + 去开启)。
错误态:格式错误/安全检查失败用行内 11sp `wt_fault` 文案(现 Toast 保留但降级为兜底)。

### 4.5 启动引导页

顶栏(无返回,首启路由)→ 副标题一句 → 三步卡:**左 26dp 实心 `wt_ok` 圆 + 白勾**(完成态)或
描边圈(未完成)+ 序号(mono)+ 标题 + 状态行(点+文字)+ 动作按钮(未完成态显示
「去设置」/「我已完成设置」),不挂说明段落 → 每卡「不再询问」收为页尾单一 checkbox(跳过本页)→
全部绿勾后主按钮「完成,去配对」由禁用态解锁(pine 实心)。
MIUI 无检测接口,状态行直接显示「已手动确认」,不加解释文字。

---

## 5. 与现有 activity_main.xml 的迁移要点

原则:**Kotlin 逻辑零改动为上限,id 全部保留**,分三步走,每步独立可发版。

**第 1 步 令牌替换(半天,零结构变化)**
- `colors.xml` 全量替换为 `wt_*` 十七枚 + 旧名 alias(`primary`→`wt_pine` 等,布局零改动先跑起来);
  新增 `values-night/colors.xml` 同名覆盖。
- `themes.xml`:`windowBackground`→`wt_porcelain`;`statusBarColor`→`wt_porcelain` +
  `windowLightStatusBar=true`(values-night 反转);navigationBar 同理。删除品牌蓝状态栏。
- `bg_card.xml` 改 12dp 圆角 + 1dp `wt_hairline` 描边(现无描边);新增 `bg_btn_*.xml` 四枚、
  `bg_chip.xml`、`bg_input.xml`、dot 家族(`dot_ok/warn/fault/idle` + `ring_*` 描边版,替换 dot_online/offline)。

**第 2 步 逐屏换装(1–2 天,改 XML 为主)**
- 主界面:顶部状态卡重排为连接状态卡(链路三段用 LinearLayout+weight 连线即可,不必 ConstraintLayout);
  `main_collection_status` 的四行 joinToString 诊断文案改为「指令执行」卡的逐行视图
  (Kotlin 改动:4 个 diagnostic() 各喂一行,数据源不变);`main_event_log` 单块 mono 文本
  升级为时间线 RecyclerView(RecentEventLogRenderer 输出结构化行)。
- emoji TextView(`guide_*_icon`/`pair_a11y_icon`)→ ImageView + vector;Switch 换 track/thumb drawable。
- 指令 tab:`item_command.xml` 三行重排(风险徽章 + 状态点);详情由 AlertDialog 升级为
  底部内嵌展开行(或保留 Dialog 但套新令牌);目录/待执行分段换分段控件样式。
- 设置 tab:从"按钮堆叠"改为分组卡列表(ScrollView+LinearLayout 即可,无需 RecyclerView)。
- 字体:全局默认即可(系统 CJK);数据 TextView 加 `fontFamily="monospace"`。

**第 3 步 深色与打磨(半天)**
- `values-night/` 全套 + 真机 MIUI 深色验证:面板不透明(半透明在 MIUI 深色下会露底)、
  手势条对比度、开关 thumb 在深色轨道上的描边。
- 空态/错误态文案过一遍(空目录 → "目录尚未下发,连接服务端后自动同步";事件空 → "暂无诊断事件;
  会话启动后此处显示心跳与回执")。

**明确不做**:Compose 迁移、Material3 库引入、动画除开关/分段 150ms 外新增、任何品牌色装饰。

---

## 6. 自查清单(发布前)

- [ ] 彩色是否只出现在状态与交互(墨青)?全屏截图逐点核对。
- [ ] 暗色全可读?(正文 ≥4.5:1;`wt_on_pine` 暗色下为深字)。
- [ ] 数字全部等宽?(时间戳/seq/epoch/RTT/TTL/端口/版本/风险级)。
- [ ] 无渐变、无阴影、无 emoji、无 ALL-CAPS 英文标签?
- [ ] 每个色点旁都有文字?描边圈只用于"未证实"?
- [ ] 黑名单词与黑名单样式零出现(第 7 节逐条 grep 过一遍)?

---

## 7. 文案禁令(App 界面)

界面是设备主人每天看的,不是需求文档。以下禁令适用于所有落在屏上的字符串
(strings.xml、动态拼接文案、通知、对话框、mock 示例)。

**黑名单词**(出现即改):诚实 / 纪律 / 舰桥 / fail-closed / 零遥测 / 部署 / 语义 / 如实 /
设计内 / 能力面 / 干跑(界面一律写 dry-run)。

**禁止样式**:

- 眉标题全大写;间隔点串联的长串(改用空格或括号);
- 破折号对偶句与「关键词——片段」句式;
- 装饰性 monospace(等宽只给数据用);
- 同构卡片阵列,每张卡下面跟一行灰色小字解释;
- 胶囊徽章套娃;
- 「引导:A → B → C」箭头链(改一行短句,或只留按钮)。

**写法原则**:

- 界面文字 = 标签 + 状态 + 一句动作提示。例:「无障碍服务 / 已开启」,不再挂说明段落。
- 不陈述需求与理念:不写"数据默认不出内网""通过无障碍接口读取屏幕节点树"这类句子,
  也不做"WorkTool-Open 的自动化执行通道"式自我介绍。
- 空态一句话;错误态给动作,不道歉。
- mock / 示例数据要像真实日志:带重试次数等噪点(如「WS 重连(第 2 次)」),不造排比句。
- [ ] 错误/空态都有下一步动作?被拒绝 / 未启用的状态可见?
