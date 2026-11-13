# App 完善自检与冲刺方案（App Completeness Sprint）v1.1

- 版本：v1.1（2026-11-13，W2G-7 文档对齐包：按 W2G App 生命周期离线审计（`deliverables/2026-11-12-zcode-full-system-execution/W2G-APP-LIFECYCLE-OFFLINE.md` §5）落账 **11 条漂移**（D1~D11，声明过时 4 + 描述滞后 7）——补 file:line 证据、更正 a3b29e0 不可达引用为 3b53d5d、修 SP 编号错位；**不宣称任何 L4（真机）项完成**：R-L1~R-L5 / SP-5 30 分钟存活 / FR-57 DoD 真机 ≥5 次照留开放。路径缩写：`android/app/src/main/java/cn/worktool/open/app/`=`app/`，`android/core/accessibility/src/main/java/cn/worktool/open/core/accessibility/`=`core/a11y/`，行号以本树为准）
- v1.0（2026-11-03；起因：所有者指出"配对都无法正常完成"，深度自检证实缺口）
- 结论：配对链路（UI→签码→Keystore 落盘→路由）代码完整；**断裂点在配对之后与设备环境层**。以下按断点排序。v1.1 状态：A 表 7 断点中 6 项代码面已闭合（BP-2/BP-4 代码闭合待真机复测、BP-3 五层根因已修待 MIUI 复测），1 项（BP-6 DoD 真机面）开放。

## A. 自检发现的断点（按用户旅程顺序；v1.1 逐条对齐实况）

| # | 断点 | 根因 | 影响 | 修复归属 | v1.1 实况（file:line 为证） |
|---|------|------|------|----------|------------------------------|
| BP-1 | **配对成功→会话不自启**：配对落盘凭据后无代码调 SessionRuntime.start；重启 App 也不会自动恢复会话 | MainActivity 只做路由判定，无"已配对→自动 start"分支；无 BOOT_COMPLETED receiver | 用户配对完回到主界面=离线状态，必须懂内部机制才能手动拉起 | SP-1 | ✅ 已闭合（D1 更正，声明过时）：配对成功回调即 start（`app/PairingActivity.kt:272`，`replacePendingAfterPairing=true` stop-then-start）；MainActivity onStart 自启（`app/MainActivity.kt:222-226` → 后台代次加载 → `app/MainActivity.kt:284-320`，幂等判定 `app/SessionAutoStart.kt:46-66`）；BOOT_COMPLETED receiver（`app/BootCompletedReceiver.kt:29-32` → 仅 `SessionForegroundService.start`，恢复归服务）；四启动方同口径（审计 §2.1） |
| BP-2 | **会话存活 45s 就断**（W-M4 会话 2 实证）：重连拨一次性 wsPath→404 永久离线→唯一绕行=重配对（=高频切企微，所有者目睹的乱跳） | ProtocolClient urlProvider 无 wsPath 过期语义 | 每次断线都要重新配对=不可用 | ✅ 已修（**v1.1 引用更正，D2**：原文引 a3b29e0，该提交在本仓**不可达**（git cat-file 缺失）；实质修复祖先=**3b53d5d**「reconnect dials one-shot wsPath after expiry → dial /api/v2/device-sessions rebuild entry（wsPathUsedAndExpired flag）+ interactiveRoots 观测面」，两根因一并修）——重连语义后续经 5ac3781（会话 21 重连+epoch）/ b7435f1（生命周期锁外预备重连态）/ c2f0bb6（H2 心跳计链路活）多轮演进；「每次断线都要重新配对」现状已不存在（docs/05 v1.5：502 真机 3/3 连续重建在线）；**真机复测仍开放**（L4-7/R-L4 族） | SP-1 |
| BP-3 | **MIUI 无障碍绑定陷阱**（会话 2 实证）：`settings put secure` 写 enabled_services 不触发 AMS 绑定（enabled 0→1 往返后才生效）；且 MIUI 安全中心可能降权 | MIUI 定制行为；非标准 Android 路径 | 执行器拿到 null 根→201001 | SP-5（v1.1 更正归属，**D11**：原引 SP-2 与 B 表定义错位） | ✅ 代码面五层根因已修（**D3 更正**：docs/05 v1.5 会话 9 系列 ②force-stop 杀绑定→HOME 撤离、⑤僵尸绑定换血规约；配对页 instance 真值卡 `app/PairingActivity.kt:83-90`）；**W2G-1（2026-11-13）主界面增 enabled≠Bound 三态观测行**（`app/MainActivity.kt:451-465`，`main_a11y_pending_bound` 文案）——陷阱态同屏可辨；**MIUI 真机复测仍开放**（R-L3 / L4-4，不可静态宣称关闭） |
| BP-4 | **执行观测面**（会话 2 实证）：绑定后 rootInActiveWindow 仍不见企微节点 | rootInActiveWindow 只看活动窗口 | 201001（通讯录 Tab 找不到） | ✅ 已修（**v1.1 方案描述更新，D4**：a3b29e0 第一代「interactiveRoots 按包名挑窗口」已被 2026-11-04 会话 9l 修正取代——现行=**currentRoot 以 rootInActiveWindow 优先（包名命中即用），interactiveRoots 包名匹配兜底，活动窗回退**，`app/AccessibilityUiDriver.kt:123-136`；查询面 MainRootSelection window-id 强绑定 `app/MainRootSelection.kt`）——**真机复测仍开放**（501/502 已绿于 docs/05 v1.5/v1.6，通用观测面复测归 L4） | SP-5（D11：原引 SP-2 错位） |
| BP-5 | **产品变体无开机自启/前台保活**：上游闭源版有 PlayNotifyService（媒体投影前台服务）保活，我方无 | 未实现 FR-52 前台服务 | 熄屏/后台被杀→机器人掉线 | SP-2（v1.1 更正归属，**D11**：原引 SP-3 与 B 表定义错位） | ✅ 已闭合（**D5 更正**，声明过时）：SessionForegroundService（dataSync FGS + 常驻通知「机器人运行中」+ START_STICKY 自愈）`app/SessionForegroundService.kt:18,59,76-83`；manifest `android/app/src/main/AndroidManifest.xml:80-82`；Activity onDestroy 不停会话（`app/MainActivity.kt` onDestroy 注释）；**熄屏 30 分钟存活 DoD 仍开放**（SP-2 DoD，L4-5/R-L2/R-L4） |
| BP-6 | FR-57 权限弹窗自动授权 | 未实现（会话 2 建议人工授权过渡） | MIUI 弹窗阻断自动化 | SP-4 | ✅ 代码已实现（**D6 更正**，声明过时）：PermissionGrantWatcher 已装配（`core/a11y/WorkToolAccessibilityService.kt:51,74,82-103`，onServiceConnected 注册为事件 sink；四级授权流 + 两连败放弃 MANUAL_REQUIRED + ≥800ms 拟人间隔）；**DoD「真机触发弹窗 ≥5 次自动处理」仍开放**（L4-6，不可静态宣称） |
| BP-7 | **用户指引缺失**：无障碍开启、电池优化白名单、MIUI 自启动权限——这些 Android 厂商坑没有产品内引导 | 未实现 | 用户卡在系统设置层 | SP-3（v1.1 更正归属，**D11**：原引 SP-5 与 B 表定义错位） | ✅ 已闭合（**D7 更正**，声明过时）：SetupGuideActivity 三卡引导（`app/SetupGuideActivity.kt:43-389`：卡 a 无障碍 5s 轮询 + 直达系统页、卡 b 电池豁免直达、卡 c MIUI 手动确认如实标注）+ 状态机 `app/SetupGuideCards.kt` + U7 skip 记忆 + 未授权路由强制 `app/AppLaunchRoute.kt:44-49`；**W2G-2（2026-11-13）检测读后台化**（`app/SetupGuideActivity.kt:206-223`，5s 轮询零主线程 binder） |

## B. 冲刺任务（SP-1~SP-5；v1.1 对齐 DoD 实况）

| 任务 | 内容 | DoD | v1.1 DoD 实况 |
|------|------|-----|---------------|
| SP-1 会话自启 | 配对成功回调里直接 SessionRuntime.start；已配对→自动 start（幂等）；BOOT_COMPLETED receiver（开机恢复） | 配对完成=主界面状态卡变"在线"（无手动步骤）；重启 App 自动恢复 | 代码面 ✅（D1/D8）；**DoD 形态更正（D8）**：现行非「MainActivity onCreate 检测」而是 **onStart 后台代次加载后 applyStartupData 判定**（D1 改造 2026-11-10：`app/MainActivity.kt:222-226` onStart → 后台 Thread 解密 → `app/MainActivity.kt:284` applyStartupData；W2G-3 起该段零主线程 binder），语义等价；配对即在线链路的真机取证归 docs/05 会话 4+（502 3/3）与 L4 族 |
| SP-2 前台服务 | ForegroundService（dataSync 类型）+ 常驻通知（"机器人运行中"）；熄屏/后台不被杀 | 熄屏 30 分钟后会话仍 alive | 代码面 ✅（D5）；**「30 分钟存活」⬜ 仍开放**（真机 L4-5/R-L2/R-L4，账本 CAP-STOP live=NOT_RUN；JVM 侧 `SessionRecoveryCompletionTest` 已锁代次竞态面） |
| SP-3 引导页 | 首次配对前插一页"系统设置引导"：无障碍开启（直达系统设置页+检测结果实时显示）、电池优化豁免、MIUI 自启动指引文案 | 用户按引导操作后，检测项全绿 | ✅（D7/D9）；**措辞更正（D9）**：原文「电池优化豁免（**DIRECT boot** 意图）」有误——实际意图=`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`（`app/SetupGuideActivity.kt:323-327`），与 DIRECT boot（直接启动模式）无关；W2G-2 起检测查询后台化，轮询只消费快照 |
| SP-4 FR-57 权限弹窗自动授权 | 按 audit 证据（j2/m0.java）实现 4 类弹窗识别+授权 | 真机触发弹窗 ≥5 次自动处理 | 代码面 ✅（D6：watcher 已装配注册）；**DoD 真机 ≥5 次 ⬜ 仍开放**（L4-6） |
| SP-5 真机回归 | 会话 3：配对→自启→在线 30 分钟存活→501/502 真实只读 ×5（人工经系统设置授权无障碍后）→翻格 | 501/502 ✅；30 分钟存活 | **部分达成（D10 回填，未全关）**：502 真机 ✅ 3/3（docs/05 v1.5，会话 9m）；501 真机 ✅ 3/4（docs/05 v1.6，会话 10）；「30 分钟存活」⬜ 仍未执行（同 SP-2 开放项）；BP-2/BP-4 复测与 MIUI BP-3 复测（R-L3）照留开放 |

## C. 明确不做的（防发散）
- 不做 UI 美化（现有 Material 3 够用）；不动 68 执行器（已完成）；不做微信（FR-56 P2 已定）。

## D. v1.1 对齐遗留登记（不新增范围）
- 漂移修正清单与证据链：W2G 审计报告 §5（D1~D11 ↔ 本表各行内联标注一一对应）。
- 仍开放的真机（L4）项**未因本文档更新而关闭**：R-L1 冷启动 ANR 基线 / R-L2 BOOT→FGS→restore 全链 / R-L3 MIUI enabled 0→1 绑定往返（BP-3 复测）/ R-L4 START_STICKY 自愈代次竞态 / R-L5 Android 15 dataSync 禁令前瞻（详见审计 §1.3、§6.2 L4-1~L4-10）。
- 同批 W2G 代码包（2026-11-13，均 JVM 验证、无真机宣称）：W2G-1 三态观测行（BP-3 行已引）、W2G-2 引导检测后台化（SP-3 行已引）、W2G-3 启动应用段 binder 消除（SP-1 行已引）、W2G-4 悬浮撤销自愈（`app/FloatControlService.kt`）、W2G-5 通知拒绝深链恢复（`app/NotificationPermissionGate.kt` + 主界面设置 tab）、W2G-6 失绑事件行提示（`app/MessageCollectionSubscription.kt`）。
