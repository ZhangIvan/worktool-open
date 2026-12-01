# R16 — 危险 / 影响真人指令的分步执行手册（R16-DANGEROUS-OPS-PLAN）

> 2026-12-01 接手注记：本文记录 510b033 的历史方案。220、227/228 和 244 的闸、停止位置与验收标准已更新；正文中旧版“移除 DENY”、点击接收人、退群恒败等步骤已失效。恢复工作请从 [执行计划](R16-HANDOVER-GOAL-20261201.md) 和 [所有者清单](R16-OWNER-CHECKLIST.md) 开始。

- 日期：2026-11-30（按所有者同日裁决编写；HEAD 510b033，分支 zcode/main）
- 性质：**执行手册**（可直接照做），不是盘点。每型从代码求证（文件 + 步骤 id + 选择器占位 + 服务端闸），再给副作用、前置、逐步、验收、善后。
- 与 `R16-CLOSEDAPK-PARITY-CHECK.md`（11-24 闭源对标）只是编号相邻，内容无关。
- 取数口径：**本文所有「现状」均来自源码实读**（行号为 HEAD 510b033），引用文档只作交叉印证；代码与文档不一致处以代码为准并显式登记（见 §0.3）。

## 0. 裁决边界与速查

### 0.1 所有者裁决（2026-11-30）

| 类别 | 型 | 处置 |
|------|----|------|
| **放行** | 219 解散群 / 244 退群 | 「先建群再删除」链路可以真机做；219 由主代理本轮真机执行（本文不展开）；**244 写全步骤（§2.17）**，前置=ovan 建群拉测试账号、设备账号须为非群主 |
| **不做** | 234 删除联系人 / 236 删单向联系人 | 不实现、不取证（§2.18 只登记现状） |
| **暂不实现，规划到位** | 220、221、**222**、223、227/228、212、233、237、239、240、243、511、203、205/208/209/218、503/508、213 | 每型一节（§2.1~§2.16），等所有者配合（牺牲性账号/群、在场确认、裁决开闸） |

> ⚠️ **222 打卡 = 真实考勤**。它不是「测试群里的可见消息」，是一条进企业考勤报表、可能影响工资/考勤统计、员工无法自行撤回的记录。**本手册对 222 的任何真机步骤都以「所有者在场 + 考勤测试企业（或书面确认不影响统计）」为硬前置**，不满足一律不跑（§2.3）。

### 0.2 每型一行速查（现状 / 占位 / 闸）

| 型 | 名称 | 端侧现状（HEAD） | 占位/未校准 | 服务端闸 | acceptance.py | 阶段 |
|----|------|------------------|-------------|----------|---------------|------|
| 220 | 群内加好友 | 真实现，链止于点「添加好友」入口，申请表单/发送步未建模 | `CONTACT_ADD_FRIEND_BUTTON`=text「添加好友」未对 dump 复核；成员按全名 findByText（225 经验：树内为截断文本→大概率 201001） | L1（限速 10/min/目标；白名单看 friend.name/phone） | **DENY** | 3 |
| 221 | 添加待办 | 真实现，逐目标 4 步 + 格结果 | `TODO_CONTENT_INPUT`=`todo_content_input` 占位（snake_case 假 id）→预期止于 fill-todo 201001，零副作用 | L0；titleList 受白名单 | **DENY**（titleList 在 ROOM_KEYS→需 --allow-room 填人名） | 2 |
| 222 | 打卡 | 真实现 5 步 | `CLOCK_ACTION_BUTTON`=`clock_action_button` 占位→预期止于 click-clock 201001；一旦校准=真实打卡 | L0 无参 | **DENY** | 2（在场） |
| 223 | 切换企业 | **首步 calibration-gate 恒败**（ILLEGAL_OPERATION 101005，零 UI） | `HOME_CORP_NAME`=`home_corp_name` 占位；`CurrentCorpPort.currentCorpName()` 生产恒 null | L0 | **DENY** | 4（需改代码+校准） |
| 227 | 逐条转发 | 真实现（多选→逐条转发→选人→确认） | `RELAY_PICKER_CONFIRM` 占位→预期止于 confirm 201001；**无 require 闸** | L1（限速；**接收人 nameList 不在白名单字段族**） | **未列入任何名单（脚本缺口）** | 3 |
| 228 | 合并转发 | 同 227，模式按钮「合并转发」 | 同 227 | L1 | 同 227 | 3 |
| 205 | 转发单条 | **首步 `require-trusted-send-evidence` 恒败**（201004，零 UI）+ 末步 verify-unconfirmed 恒败 | `RELAY_PICKER_*` 占位 | L0（代码）；titleList 受白名单 | **DENY** | 4（开闸） |
| 212 | 通过好友请求 | 真实现；`verify-no-pending` 两分支皆 Failure（命令级成功不可达） | 「接受」=text 选择器；无「清空页」锚点 | L0 | **DENY** | 1（空列表探针）/3（真实接受） |
| 233 | 扫一扫 | **首步 `require-bound-qr-evidence` 恒败**（201004，零 UI） | `SCAN_ALBUM_GRID_CONTAINER`/`SCAN_ALBUM_RECENT_IMAGE` NOT_CALIBRATED | L0 | 未列入（可直接跑，预期 201004） | 1 / 4（设计） |
| 237 | **清理企微缓存** | 真实现 7 步（互斥→我→设置→存储→清理→确定） | 首步 open-me-tab 找底栏「我」Tab——**5.0.13 底栏无「我」**→预期 201001 零副作用 | L2（审批） | **DENY** | 2（在场） |
| 239 | 客户群活码 | 真实现 6 步 | `LIVE_QR_NAME_INPUT`/`LIVE_QR_CONFIRM`/`GROUP_QRCODE_CONTENT` 占位；「客户群」入口本账号形态未开通 | L2（审批）；`-enable-query-239` 是服务端留存旗标，与执行无关 | **DENY** | 2 / 4 |
| 240 | 群看板网页 | 真实现 7 步 | `BOARD_URL_INPUT` 占位；「群看板」仅内部群 | L2（审批）；**fileUrl 过 SR-11 域白名单** | **DENY** | 2 |
| 243 | 二维码 URL 入群 | **首步 `require-calibrated-wechat` 恒败**（101002，零下载零 UI） | 个微相册流整族未校准 | **未登记→L2 fail-closed**（审批理由带「未登记」）；REST 面排除集不收 | **DENY** | 4（FR-56） |
| 511 | 日程 | 真实现（工作台→日历→日期格→分页→详情） | 4 选择器 NOT_CALIBRATED；测试企业工作台**无日历入口**→首步 201001 | L0 只读 | 未列入（可直接跑） | 1 / 4 |
| 203 | 发送文本 | **首步 `require-trusted-send-evidence` 恒败**（trustedSend null→101004，零 UI） | 产品装配 `screenEvidenceSend=null`；V2 开关默认关 | L0；titleList 受白名单 | **DENY** | 4（R8 B1 裁决） |
| 208/209 | 微盘图片/文件 | 同 203 闸（`require-trusted-send-evidence` 201004 零 UI）+ verify-unconfirmed | `MICRO_DISK_*` 占位 | L0（代码） | **DENY** | 4 |
| 218 | 推送文件 | 同 203 闸 + fetch-file 真实下载器（闸后不可达） | `FILE_PICKER_ITEM` 占位 | L0；**fileUrl 过 SR-11** | **DENY** | 4 |
| 503 | 我的信息 | **真机达标**（CalibratedMyInfoExecutor，15 发） | — | 服务端 `-enable-query-retention` 默认关 | 未列入 | 4（旗标裁决） |
| 508 | 全部群 | 真实现；载荷须 `queryResultVersion=1`（`require-result-version`） | 本账号通讯录无「群聊」入口→读到空 | `-enable-query-508` 默认关 | 未列入 | 4 |
| 213 | 手机号加好友 | 添加语义 4 步；止于 input-phone（搜索结果卡） | `SEARCH_RESULT_ITEM`=`search_result_item_name` NOT_CALIBRATED；**手机号已输入搜索框** | L1（限速；friend.phone/name 受白名单） | **DENY** | 3 |
| 244 | 退出群 | 真实现；confirm 真实点击，`verify-exited` 恒败（副作用型） | 「退出群聊」=text；弹窗「确定」=text 未对 dump 复核 | L2（审批） | **DENY**（主代理改名单+所有者放行） | 1（本轮主代理） |
| 234/236 | 删除联系人 | 真实现、副作用型恒败 | — | L2 | DENY（**不做**） | — |

### 0.3 代码与文档不一致（本文以代码为准）

1. **237 不是「客户群活码」**。`ExtendedCommandTypes.kt:29` `CLEAN_CACHE = 237`、`guard.go:61` `237: RiskL2 // WEWORK_CLEAN_CACHE`、`dryrun.go:138` 「237: 清理企微缓存」；客户群活码是 **239**。所有者指令与 docs/05 C 类行写「237/239/240 客户群活码/群活码/群看板网页」系错位——本文按代码写 237=清理缓存（§2.8）、239=客户群活码（§2.9）、240=群看板（§2.10）。
2. **205/208/209 风险级**：代码三处均为 L0（`guard.go` 未钉表且在 `plannedActionNames` 内→L0；`Intents.kt:103-105` L0；执行器自报 L0）；docs/10 §B 写 L1。以代码为准。
3. **227/228 未进 acceptance.py 任何名单**（既非 DENY 也非 WRITE）：`acceptance.py:41-43`。文件头宣称「破坏性/会碰真人类型硬拒」，但转发到真人恰是会碰真人的类型——**这是验收脚本的缺口**。放行 227/228 前主代理须先把两型补进 WRITE/DENY（§2.5 步骤 0）。
4. **227/228 接收人字段 `nameList` 不在白名单判定字段族**（`guard.go:352-412 payloadRecipients` 只看 targetRoom/receivedName/groupMembers/addMembers/titleList/selectList/removeMembers/friend.*）→ 服务端白名单对转发接收人**不生效**，只能靠人工核对参数。
5. docs/05 B 类写 205/208/209/218「发送动作可达，上屏校验未校准」；代码事实更强：`require-trusted-send-evidence` 是**首步**且无条件 Failure，`CommandRunner.runSteps` 首错即返（`CommandRunner.kt:281-289`）→ **零 UI 动作**，不是「发送后校验失败」。

## 1. 通用机制（各节只引用，不重复）

### 1.1 链路与回执

```
POST /api/v1/admin/commands {target,type,params}
  → scheduler.Submit：熔断→L2 审批门→白名单→L1 限速→SR-11→FR-53 冻结→入队
  → 派发泵 → 设备 WS → IntentNormalizer（必填/格式，101001）
  → CommandRunner.runSteps（首错即返；步边界重查 FR-52 暂停门）
  → RAW_CONFIRM → 服务端终态 succeeded/failed + exec_result.errorCode
```

- 读回：`GET /api/v1/admin/commands/{cid}` → `results[0].payload.errorCode/errorReason`（acceptance.py 即此口径）。
- 端侧错误码（`ExecutorErrors.kt`）：101001 载荷不合法｜101002 未注册/不支持｜101003 用户接管暂停｜**101004 按设计不实现（203 闸）**｜**101005 语义拦截（223 校准门、群主拦截）**｜101006 互斥忙｜201001 节点未找到｜201002 步超时｜201003 点击/输入被拒｜**201004 执行后校验失败（require-* 闸、verify-* 恒败）**｜201006 下载失败｜201008 已退群｜201009 二维码无效｜201010 企微不在前台（detect-only）｜201099 步内异常。
- **「首步 require-* 恒败」= 零副作用**：203/205/208/209/218（`require-trusted-send-evidence`）、233（`require-bound-qr-evidence`）、243（`require-calibrated-wechat`）、223（`calibration-gate`）均在任何导航前失败。跑它们的真机意义只是**取证「门在」**（预期 `failed/201004` 或 `101005`/`101002`），不是功能验证。
- **「末步 verify-* 恒败」= 副作用型**：212（verify-no-pending）、244（verify-exited）、219（verify-dismissed）——**破坏动作已真实发生而回执恒 FAILED**。这类型的验收只能以**设备界面读回**为准，不能以回执为准。

### 1.2 风险分级三表同源

服务端 `guard.go:40-66 riskClassByType`（权威）↔ 端侧 `Intents.kt:50-147 RiskLevels.of` ↔ 各执行器 `riskLevel()`，夹具 `protocol/risk-levels.json`，三处对照测试任一红即未对齐。本手册涉及：**L1**={213,220,227,228}；**L2**={237,239,240,244}（钉表）∪ {243}（未登记 fail-closed）；其余 L0。

### 1.3 服务端闸（`pipeline.go:214-309`，顺序即执行顺序）

| 闸 | 触发 | 表现 | 对本手册的影响 |
|----|------|------|----------------|
| 全局熔断 | 错误率阈值 | 503 `CIRCUIT_OPEN`，60s 后 half-open | acceptance.py 自动等 65s 重试 ≤3 次 |
| **L2 审批** | risk==L2 且无 approvalId | 202 `awaiting_approval` + approvalId（`pipeline.go:221-257`）；未登记类型审批理由带「未登记」 | 237/239/240/243/244 每发两阶段：提交→决议→带 approvalId 重交；审批与参数指纹绑定（`ApprovalDigest`），一次性消费 |
| 白名单 | 载荷含接收人字段 | 字段族见 §0.3-4；未配置白名单=不拦截（`WhitelistDefaultDeny=false`） | 203/221/227/228 的 titleList、220/213 的 friend.* 受判；默认不拦 |
| L1 限速 | risk==L1 | `RATE_LIMITED`（10 条/分钟/目标） | 220/213/227/228 连发勿超 10/min |
| SR-11 fileUrl 域 | 载荷含 fileUrl | `FILE_DOMAIN_NOT_ALLOWED`，默认零域全拒 | **218/240/243** 必须先在管理台「外链资源域名白名单」登记域名 |
| FR-53 冻结 | 同风险级存在 pending execution_unknown | 拒新提交 `ErrRiskFrozen` | 任一 L2（如 244）出现 execution_unknown → **全部 L2 被冻结**，须经 E15 人工裁决（`POST /api/v1/admin/commands/{id}/resolve`）后才能发下一条 L2 |

审批握手（审批人 ≠ 申请主体，`guard.go:215-242`）：决议用 **approver 令牌**（`-issue-approver-token` 签发）调 `POST /api/v1/admin/approvals/{approvalId}/decision {"decision":"approve","approver":"…","reason":"…"}`，再携 `approvalId` 重交同一载荷。

### 1.4 端侧闸与前置

- **detect-only 前台门**：端侧不拉起企微；企微不在前台 → 201010。每发前用计划 `pre` 把企微拉前台（`monkey -p com.tencent.wework … LAUNCHER 1`，既有计划写法）。
- **占位选择器两类**：①带 `NOT_CALIBRATED` 注释（`WeworkScreenRules.kt:86,94,185,275-294,371-378`）；②**snake_case 假 resourceId**（`todo_content_input`、`clock_action_button`、`relay_picker_confirm`、`live_qr_name_input`、`board_url_input`、`home_corp_name`、`search_result_item_name`、`group_qrcode_content` 等）——企微真实 id 是混淆短 id（`ibi/o6j/iu5…`），这类**永远 0 命中**。两类在真机都如实 201001。
- **text 选择器**（「添加好友」「打卡」「退出群聊」「确定」…）：可能命中，但**未对 dump 复核**——命中与否要看当时页面文案。
- **外置规则配置**（`RuleConfig`）可覆盖任何选择器：**校准 = 改外置配置/DEFAULTS + 重建包**，不是本手册的动作；本手册只写「在哪一步会停」。

### 1.5 `test/e2e/device/acceptance.py` 的放行方式

脚本安全闸（`check_safety`，`acceptance.py:174-195`）按顺序：
1. `type in DENY`（:41）→ 直接 `SystemExit`，**任何参数不放行**；
2. `type in WRITE`（:43）且无 `--allow-writes` → 拒；
3. 参数键在 `PEOPLE_MUTATING={addMembers,removeMembers}` → 一律拒；
4. 参数键在 `NAME_KEYS`（receivedName/memberName/friendName/name/addMembers/removeMembers/at/atList/personName/userName）→ 值须在 `--allow-name`；
5. 参数键在 `ROOM_KEYS`（groupName/targetRoom/titleList/groupNames/chatRoomName/receivedName/memberName/friendName/name）→ 值须在 `--allow-room`。

**对本手册各型的含义**：
- 在 DENY 的型（220/221/222/223/212/237/239/240/243/203/205/208/209/218/213/244）：**唯一放行方式 = 主代理改 `acceptance.py:41` 的 DENY 集合，移除该型并单独提交（提交信息写明「所有者 <日期> 明示放行 <型>」），跑完再还原**。这是前提，不是建议。改前先 `--dry-run`（只做安全检查与计划展开，不下发）确认通过。
- 233/511/503/508 不在任何名单：可直接跑（都只读或首步恒败）。
- 227/228 不在任何名单：**先补进 WRITE**（§0.3-3）再按 DENY 同法放行。
- 人名/群名闸的覆盖面有限：**`friend{name,phone}` 嵌套对象不被检查**（220/213），`nameList` 不被检查（227/228/205）→ 放行前主代理必须人工逐字核对这些参数指向牺牲账号/测试群。
- 审批握手：步骤写 `"approve": true` + 环境变量 `WT_APT`（approver 令牌）才决议；否则 `awaiting_approval` 记为不达预期（`acceptance.py:112-118`）。
- 证据落点：`<out>/receipts/<cid>.json`（全量指令文档）、`results.json`、`summary.md`；证据目录建议 `local-private/evidence/2026-11-30/device-acceptance/r16-<型>/`。
- 环境：`bash test/e2e/device/lab-acceptance-env.sh up`（.53 临时服务端，端口 18465，前缀 `~/wt-capacc-<user>`，令牌写 `/dev/shm/wt-acceptance.env`——**/dev/shm 不跨 bash 调用保留**）；503 需 `RETENTION=1`；fileUrl 型需 `WT_FILE_DOMAIN=<域名>`。设备须在线且非暂停态（`status` 含 pause 直接退出）。

### 1.6 真机作业规程（docs/12 铁律，适用于每一发）

- **两次失败=终局停止**：任一 UI 流程连续失败 2 次（含找不到节点/跳转没发生）→ 停、留现场、如实上报，不试第三次。
- 会话 ≤20 分钟（企微前台连续 ≤10 分钟）；相邻动作 ≥800ms 抖动；单会话 UI 动作 ≤300。
- **风控信号 → 立即全停**：验证码/滑块/人脸、「操作频繁/账号异常」、非预期账号选择页、登录页。撤离=HOME 键（**不要 force-stop**，会连带清掉无障碍绑定），终态截图归档。
- 禁区仍然有效：登录/退出/切账号、真实联系人/真实群写操作、支付确认。**本手册所有写动作只对牺牲性账号/测试群**。
- 设备基线：D1 RIG `192.168.5.78:5555`（当前设备号 `lab-40b9b024`，企微 5.0.13 / versionCode 84802）；覆盖安装后回路须重新配对（先 BACK 关旧配对页）；改执行器必跑产品变体单测。
- 每发停手条件（通用）：拿到 **101003**（设备被接管暂停）→ 收班；出现风控信号 → 全停；回执 `execution_unknown` → 不重试、先裁决（E15）；**破坏性型的界面读回与预期不符 → 立即停并上报所有者**。

### 1.7 本手册的「逐步」模板

每型步骤按：**0 放行**（acceptance.py/白名单/SR-11）→ **1 前置核对**（账号/群/页面）→ **2 下发**（参数、审批握手）→ **3 预期界面与停手**（按步 id）→ **4 验收读回**（服务端 + 设备）→ **5 善后**。计划 JSON 给可直接复制的最小形态（`<T>` 为整次运行同一时间戳）。

## 2. 逐型手册

### 2.1 220 群内加好友（ADD_FRIEND_BY_GROUP，L1）

**执行器现状**（`AddFriendExecutors.kt:171-224` `AddFriendByGroupExecutor`，L1）：`open-conversation`（CommonSteps，精确会话名+滚动/搜索兜底）→ `await-chat-ready` → `open-group-settings`（点「更多，按钮」o70，已校准）→ `open-member-detail`（`findByText(memberName)` 点成员）→ `click-add-friend`（`CONTACT_ADD_FRIEND_BUTTON`=text「添加好友」，`WeworkScreenRules.kt:780`）。**链到入口点击为止，申请表单/附言/发送步未建模**。载荷：`groupName`（必填）+ `friend{name(必填), markName?, markExtra?, tagList?, leavingMsg?}`（`IntentNormalizer.kt:520-536`）。服务端：L1 限速 10/min/目标；`friend.name/phone` 受白名单（默认未配置=不拦）。acceptance.py：**DENY**；`friend` 嵌套不被人名闸检查。

**副作用**：对被加成员——若 5.0.13 的「添加好友」点击直接发出申请，对方「新的朋友」出现申请（**不可撤回**，对方可忽略）；若点击只是打开表单则零副作用。对群：无。**这两种形态未在真机区分过**，所以第一次必须按「会发出申请」准备。

**真机前置**：牺牲账号 B 已在测试群内（与设备账号 A 同群），且 A 对 B **非好友**（外部联系人/同事形态都可，但页面文案会不同）；群名与会话名精确一致；B 的名字在成员网格里的 a11y 文本若是截断串（225 经验），`findByText` 全名必 201001——这是 220 自己的校准缺口（225 修了前缀寻址，220 没修），本轮不修，如实记。

**逐步**：
0. 放行：从 DENY 移除 220，提交「所有者 11-30 放行 220（牺牲账号 B）」；`--dry-run` 通过。
1. 核对：企微前台；会话列表能看到测试群；B 在群成员里且非 A 好友。
2. 下发（无审批，L1）：
```json
{"name":"220 群内加 B","type":220,
 "params":{"groupName":"<测试群全名>","friend":{"name":"<B 的群内显示名>","leavingMsg":"[WT-E2E] 220 自测 <T>"}},
 "pre":[["shell","input","keyevent","KEYCODE_WAKEUP"],["shell","monkey","-p","com.tencent.wework","-c","android.intent.category.LAUNCHER","1"],["sleep:2"]]}
```
3. 预期：进群→群设置页→成员区；`open-member-detail` 若 201001（截断名）即停，**零副作用**，记录后结束。若进到 B 的资料页并点到「添加好友」：**盯屏**——出现申请表单（附言/发送按钮）= 零副作用，回执 `succeeded`；直接弹出「申请已发送」= 已发出，**不要再发第二发**。停手：打开的是别人的资料页（名字不符）→ 立即 BACK，不发。
4. 验收读回：服务端回执；设备侧 uiautomator dump 当前页标题/文案；B 账号侧（所有者持 B）看「新的朋友」有无申请。
5. 善后：B 对申请**忽略不处理**（接受会让 B 成为 A 的联系人，之后无法用 234 删——234 不做）。记录 A 对 B 已申请，下次换 B' 或让 B 忽略后再发（企微对同一人重复申请有频控）。

### 2.2 221 添加待办（ADD_NEED_DEAL，L0）

**执行器现状**（`EfficiencyExecutors.kt:24-87` `AddNeedDealExecutor`）：逐目标 `open-<t>`（`openConversationViaHome`）→ `await-chat-<t>` → `open-todo-<t>`（`CHAT_PLUS_ENTRY`=text「+」→ `CHAT_TODO_ENTRY`=text「待办」）→ `fill-todo-<t>`（`TODO_CONTENT_INPUT`=**占位 `todo_content_input`**，`WeworkScreenRules.kt:864`；`TODO_SUBMIT`=text「添加」）→ `finish-<t>`。载荷：`titleList`（内部成员数组）+ `receivedContent`（`IntentNormalizer.kt:222-228`）。服务端 L0；`titleList` 受白名单。acceptance.py：**DENY**；`titleList` 属 ROOM_KEYS → 放行后还要 `--allow-room '<成员名>'`（人名当会话名放行，脚本口径如此）。

**副作用**：目标内部成员收到一条**真实待办**（进其待办列表 + 聊天消息）；**当前链在 `fill-todo` 必停于占位**（201001）→ 点「添加」不可达 → 零待办产生。前提是「待办」入口存在且点击只打开页面。

**真机前置**：牺牲性**内部成员**账号 B（同企业，与 A 可单聊）；B 的名字精确匹配单聊会话名。

**逐步**：
0. 放行：DENY 移除 221；`--allow-room '<B 名>'`；`--dry-run`。
1. 核对：A 与 B 的单聊在会话列表可定位。
2. 下发（L0 无审批）：
```json
{"name":"221 给 B 加待办","type":221,
 "params":{"titleList":["<B 名>"],"receivedContent":"[WT-E2E] 221 自测 <T>（不应创建）"},
 "pre":[["shell","input","keyevent","KEYCODE_WAKEUP"],["shell","monkey","-p","com.tencent.wework","-c","android.intent.category.LAUNCHER","1"],["sleep:2"]],
 "post":[["shell","input","keyevent","KEYCODE_BACK"],["sleep:1]]}
```
3. 预期：进 B 单聊→点「+」→面板出现→点「待办」→新建待办页→**找不到输入框 201001**，零副作用。停手：「+」面板无「待办」项（201002）同样零副作用，如实记；**若页面出现已填内容并自动保存**（形态异常）→ 停，B 侧删除该待办。
4. 验收：回执 `failed/201001`（预期）；dump 当前页（新建待办页）；B 侧待办列表为空。
5. 善后：BACK 复位；若异常创建了待办，由 B 在待办里删除/完成。

### 2.3 222 打卡（CLOCK_IN，L0）— ⚠️ 真实考勤

> ⚠️ **这是真实考勤。** 一旦打卡按钮被点到，设备账号当天多一条上班/下班打卡记录，进企业考勤报表，可能影响工资与考勤统计；员工端**不可撤回**，只能由考勤管理员在企微管理后台作废/补卡。**本节任何真机动作的硬前置：所有者在场 + 考勤测试企业（或书面确认该账号打卡不进统计）+ 事先定好「只允许失败在哪一步」。不满足一律 NOT_RUN。**

**执行器现状**（`EfficiencyExecutors.kt:94-175` `ClockInExecutor`，无参）：`open-workbench`（底栏「工作台」）→ `open-clock`（`CLOCK_ENTRY`=text「打卡」；docs/05 v1.8 实证测试企业工作台**有**打卡入口）→ `await-in-range`（等文本含「已在打卡范围」）→ `click-clock`（`CLOCK_ACTION_BUTTON`=**占位 `clock_action_button`**，`WeworkScreenRules.kt:797`）→ `await-success`（文案「上班·正常」/「之后可打下班卡」/「今日打卡已完成」）。服务端 L0 无参。acceptance.py：**DENY**。

**当前真实结局**：`await-in-range` 通过后，`click-clock` 找占位 id → **201001，打卡未发生**。零副作用的前提有两个：占位 id 不被外置规则覆盖；页面确实显示「已在打卡范围」（否则更早在 await-in-range 停，同样零副作用）。**危险点在「校准后」**：任何让 `clock_action_button` 指向真实按钮的改动，都会让这一发变成真打卡。

**真机前置**：所有者在场确认；考勤测试企业/不进统计的账号；设备定位在打卡范围内（企微打卡按 Wi-Fi/定位判定）；知道当前页面会出现的是「上班打卡」还是「下班打卡」（取决于当天是否已打上班卡）；不在考勤高峰时段。

**逐步**：
0. 放行：DENY 移除 222，提交信息写明「所有者 <日期> 在场放行 222 探针（预期止于 click-clock）」。
1. 核对：所有者在旁；企微前台；工作台可见「打卡」。
2. 下发：
```json
{"name":"222 打卡探针（预期 click-clock 201001，不应打卡）","type":222,"params":{},
 "expect":{"terminal":"failed","ec":201001},
 "pre":[["shell","input","keyevent","KEYCODE_WAKEUP"],["shell","monkey","-p","com.tencent.wework","-c","android.intent.category.LAUNCHER","1"],["sleep:2"]]}
```
3. 预期与停手：工作台→打卡页→「你已在打卡范围内」→**找不到按钮 201001**。**盯屏**：页面出现打卡动画/「上班·正常」/「打卡成功」= **已打卡，立即停手**，不要再发，记录时间并通知所有者走后台作废。出现「外勤打卡」「打卡异常」「请人脸验证」→ 风控/异常信号，全停。
4. 验收：回执 `failed/201001`；dump 打卡页仍显示未打卡态按钮；企微打卡页「今日打卡」记录为空（或所有者后台核对）。
5. 善后：若误打卡——所有者/考勤管理员在企微管理后台「打卡」→统计→作废该条；设备 HOME。

### 2.4 223 切换企业（SWITCH_CORP，L0）

**执行器现状**（`EfficiencyExecutors.kt:182-315` `SwitchCorpExecutor`）：**首步 `calibration-gate`**（`calibrated=false` 默认，生产装配 `ExecutorRegistry.kt:214 SwitchCorpExecutor(bindings.corp)` 未传 true → `ILLEGAL_OPERATION 101005` 零 UI）→ `check-already`（`CurrentCorpPort.currentCorpName()` 生产恒 null，`DevicePortImpls.kt:342-344`）→ `open-drawer`（o7p 已校准）→ `click-target-corp`（findByText + 滚动）→ `verify-switched`（`HOME_CORP_NAME`=**占位 `home_corp_name`**，`WeworkScreenRules.kt:839`）。载荷：`objectName`=目标企业名（`IntentNormalizer.kt:231-235`）。服务端 L0。acceptance.py：**DENY**。门是 2026-11-25 审计补的：506 把抽屉入口校准后，223 从「恒败于入口」变成「真切换后必报失败」=副作用型，故显式 fail-closed。

**副作用**：设备账号**切换企业**（企微身份切换，「每次切换=登出登录勿频繁」）；所有后续指令的会话/通讯录/群全部变化；需再切回。不可由回执判断成败（verify 恒败）。

**真机前置**（若将来做）：设备账号属 ≥2 企业；两个企业名精确；切回路径（手动抽屉切回或再发一次 223）；**三项代码/校准前置**：`calibrated=true` 接线、`HOME_CORP_NAME` 校准、`CurrentCorpPort` 接线——均不在本轮。

**逐步（本轮只做门取证）**：
0. 放行：DENY 移除 223；`--dry-run`。
1. 下发 `{"type":223,"params":{"objectName":"<任一企业名>"},"expect":{"terminal":"failed","ec":101005}}`。
2. 预期：**零 UI 动作**，回执 `failed/101005`「223 切换企业未校准…fail-closed 零副作用」；设备界面不动（dump 前后一致）。
3. 停手：界面有任何抽屉打开/企业切换 = 门失效，停并上报。
4. 善后：无。真实切换留待阶段 4（校准后按 223 自身 verify 读回 + 手动切回）。

### 2.5 227/228 逐条转发 / 合并转发（L1）与 205 转发单条（L0）

**执行器现状**：
- 227 `RelayMultiMessageExecutor` / 228 `RelayMergeMessageExecutor`（`RelayBatchExecutors.kt:25-56`，共用体 `:62-150`）：逐（源会话 × 接收人）：`open-<room→recv>` → `enter-multiselect-<t>`（长按首条→菜单 `CHAT_MENU_MULTI_SELECT`=text「多选」，5.0.13 实测菜单含「多选」）→ `select-<i>-<t>`（按 `originalContent` 定位气泡并点击勾选）→ `mode-<逐条转发|合并转发>-<t>`（text 选择器）→ `pick-<t>`（`findByText` 接收人）→ `confirm-<t>`（`RELAY_PICKER_CONFIRM`=**占位 `relay_picker_confirm`**）→ `finish-<t>`。**没有 `require-trusted-send-evidence`**。载荷：`titleList`（源会话数组）+ `messageList`（条目 `originalContent` 为定位键）+ `nameList`（接收人）+ `extraText?`（`IntentNormalizer.kt:423-434`）。
- 205 `RelayMessageExecutor`（`RelayMessageExecutor.kt:29-116`）：**首步 `require-trusted-send-evidence` 恒败 201004**，之后 `open/locate/longpress-relay/pick/confirm/verify-unconfirmed` 不可达。载荷：`titleList`+`receivedName`+`originalContent`+`nameList`+`extraText?`。
- 服务端：227/228 L1（限速 10/min；`titleList` 受白名单，**`nameList` 不受**）；205 L0（`titleList` 受白名单）。acceptance.py：**227/228 不在任何名单（缺口）**；205 **DENY**。

**副作用**（227/228 真实链）：多选与点「逐条转发」本身零外部副作用；**选了接收人后若企微直接发送（无确认步）→ N 条消息已到接收人会话**，执行器随后在 `confirm` 找占位 201001 报失败——这是「副作用型」风险点，是否发生取决于 5.0.13 转发面板是否有「发送」确认（未取证）。228 为一条合并聊天记录卡片。善后：接收会话内逐条 226 撤回（226 已达标，但合并卡片能否撤回未验）。

**真机前置**：源=测试群内 A 自己发的可定位消息（先用 224 发 2 条带 `<T>` 的链接卡，不撤回）；接收人=**牺牲账号 B 的单聊**（不是任何真实联系人）；B 与 A 是好友/可见联系人（转发面板能搜到）。

**逐步**：
0. 放行：**先把 227/228 补进 acceptance.py WRITE**（修复 §0.3-3 缺口，单独提交），再按 DENY 法放行本次；`--allow-room '<测试群全名>' --allow-room '<B 名>'`（titleList 是源会话）；**人工核对 `nameList` 只有 B**。
1. 核对：测试群里有两条刚发的 `[WT-E2E] src A/B <T>`；B 单聊可定位。
2. 下发（L1 无审批；205 另见下）：
```json
{"name":"227 逐条转发 2 条给 B","type":227,
 "params":{"titleList":["<测试群全名>"],"messageList":[{"originalContent":"[WT-E2E] src A <T>"},{"originalContent":"[WT-E2E] src B <T>"}],"nameList":["<B 名>"]},
 "expect":{"terminal":"failed","ec":201001},
 "pre":[["shell","input","keyevent","KEYCODE_WAKEUP"],["shell","monkey","-p","com.tencent.wework","-c","android.intent.category.LAUNCHER","1"],["sleep:2"]]}
```
3. 预期与停手（逐步盯屏）：进群→长按首条→「多选」→勾选 2 条→点「逐条转发」→选择聊天页→点 B→**找「发送/确认」按钮失败 201001**。停手条件：①勾选数 ≠ 2（多选后首条已默认选中，再点一次会取消——**不确定点 A**，第一次先只发 1 条观察）；②点了 B 之后**立即出现消息已发出**（无确认步）= 已发送，停，不重试，逐条 226 撤回；③选择聊天页里出现非 B 的真人被高亮 → 停。
4. 验收：回执（预期 `failed/201001` 于 `confirm-<t>`）；dump 转发面板；B 侧会话为空（或如有消息，记录并撤回）。
5. 善后：BACK 退出多选；撤回任何已发消息；228 同法（合并卡片若发出，尝试 226，不能撤回则由 B 删除会话记录）。
- 205：DENY 移除后发一发，预期 `failed/201004`「未执行：缺可信发送后验…」零 UI；真实转发归阶段 4 与 203 同案开闸。

### 2.6 212 通过好友请求（PASS_ALL_FRIEND_REQUEST，L0）

**执行器现状**（`PassFriendExecutor.kt:51-117`）：`open-contacts-tab` → `open-new-friends`（`NEW_FRIENDS_ENTRY`=text「新的朋友」）→ `accept-request-1..50`（每个「接受」一步；无按钮=空过成功；`FRIEND_ACCEPT_BUTTON`=text「接受」）→ `verify-no-pending`（有按钮→201004；无按钮→**也 201004**「未观察到已校准的请求清空凭据」）。**命令级成功不可达**。无参（limit 固定 50，载荷不读）。服务端 L0。acceptance.py：**DENY**。

**副作用**：**每一个「接受」点击都真实接受一条好友请求（不可逆，对方成为联系人）**，上限 50——「新的朋友」里若有任何真人申请，会**全部被接受**。回执恒 FAILED 不代表没接受。

**真机前置**：①**先清点「新的朋友」列表：必须为空或只有牺牲账号的申请**（所有者在设备上肉眼确认）；②真实接受取证时，牺牲账号 B 向 A 发 1 条申请。

**逐步**：
- 1a 空列表探针（阶段 1）：DENY 移除 212；所有者确认「新的朋友」为空；下发 `{"type":212,"params":{},"expect":{"terminal":"failed","ec":201004}}`；预期：通讯录→新的朋友（空页）→50 步空过→201004；**零副作用**。停手：页面出现任何申请行 → 立即停（下一秒就会被点「接受」）。
- 1b 真实接受（阶段 3）：B 向 A 发申请；所有者确认列表**只有这一条**；下发同上；预期：`accept-request-1` 点「接受」成功，后续空过，`verify-no-pending` 201004；回执 `failed/201004` **但接受已发生**——验收以设备读回为准：dump「新的朋友」页显示「已添加」/列表清空；B 侧看到 A 已成为联系人。
- 善后：接受后不可撤销（234 不做）；记录 B 已与 A 互为联系人，下次用 B'。

### 2.7 233 扫一扫（SCAN_QR_CODE，L0）

**执行器现状**（`ScanAndQrJoinExecutors.kt:27-148`）：**首步 `require-bound-qr-evidence` 恒败 201004**（「缺二维码输入与目标页面的可信绑定；不导航、不选择相册首图、不点击入群」）。历史链保留不可达：直传分支 `direct-qr-result`→`join-group`；相机分支 `open-scan`→`open-album`→`pick-recent-image`（`SCAN_ALBUM_GRID_CONTAINER`/`SCAN_ALBUM_RECENT_IMAGE` **NOT_CALIBRATED**，`WeworkScreenRules.kt:369-380,878-887`）→`await-result`→`join-group`（`SCAN_JOIN_BUTTON`=text「加入群聊」）。载荷：`qrContent` 可选。服务端 L0。acceptance.py：**未列入**（可直接跑）。

**副作用**：当前零。设计缺口：`qrContent`（调用方给的串）与「页面实际解码出的目标」没有绑定——给任意串就可能加入任意群；相册首图选择也未校准。

**前置**：设计评审（可信绑定：解码结果回读↔目标页签指纹）属所有者/架构决策；若做 join 分支需牺牲性群二维码。

**逐步（本轮只做门取证）**：下发 `{"type":233,"params":{"qrContent":"https://example.com/wt-e2e/noop"}}`（带与不带 qrContent 各一发），预期 `failed/201004` 零 UI；dump 前后一致。善后：无。

### 2.8 237 清理企微缓存（CLEAN_CACHE，L2）— 注意：237 不是客户群活码

**执行器现状**（`CleanCacheExecutor.kt:26-124`）：`acquire-mutex`（单飞，再触发 101006）→ `open-me-tab`（底栏「我」Tab——**企微 5.0.13 底栏无「我」，个人页在左上抽屉**，docs/05 v1.14/R15 实证）→ `open-settings`（text「设置」）→ `open-storage`（text「存储空间」）→ `click-clean`（text「清理」）→ `confirm-clean`（`DIALOG_CONFIRM`=text「确定」）→ `release-mutex`；`cleanup` 兜底释放互斥。无参。服务端 L2 钉表→审批。acceptance.py：**DENY**。范围=「缓存 + 资源文件和其他企业的聊天记录」（本地）。

**副作用**：**不可逆**删除设备本地缓存与「其他企业的聊天记录」；不影响服务端数据、对他人不可见；清理后企微需重新拉资源（流量/时间）。当前链在 `open-me-tab` 201001 → 零副作用（前提是没人把 `ME_TAB` 校准到抽屉入口）。

**真机前置**：所有者在场；设备上有可清理量；**接受本地聊天记录丢失**（或用牺牲账号/备份设备）。

**逐步**：DENY 移除 237；审批握手（`approve:true`+`WT_APT`）；下发 `{"type":237,"params":{},"expect":{"terminal":"failed","ec":201001}}`；预期：找「我」Tab 失败 201001，零动作；停手：进入设置→存储空间页并出现「清理」确认弹窗 = 门失效，**在确认前 BACK**；善后：无（若已清理，不可恢复，记录丢失范围）。

### 2.9 239 客户群活码（CREATE_CUSTOMER_GROUP_LIVE_QRCODE，L2）

**执行器现状**（`CustomerGroupLiveQrExecutor.kt:28-165`）：`open-workbench` → `open-customer-group`（`CUSTOMER_GROUP_ENTRY`=text「客户群」；本账号 0 外部客户、功能形态未开通→201001）→ `fill-new-group-name`（`LIVE_QR_NAME_INPUT`=**占位**）| `select-<group>` → `generate-live-qr`（`LIVE_QR_CONFIRM`=**占位**）→ `save-to-album`（text「保存到相册」）→ `push-504`（`GROUP_QRCODE_CONTENT`=**占位**；二维码页只有图片无文本节点，docs/05 D 类）。载荷：`groupMode`（create/select）、`newGroupName`、`selectList`(≤5)、`groupTemplate?`。服务端 L2 钉表→审批；**`-enable-query-239` 是服务端「活码留存/schema 扩展」旗标，与执行放行无关**。acceptance.py：**DENY**。

**副作用**：create 模式真实创建**永久群活码**（群满自动建群——会在企业内自动建群拉人！）；保存到相册在设备相册留一张图；活码可在企微管理后台删除（可逆）；自动建的群不可自动撤。

**真机前置**：有「客户联系」权限的企业账号（认证企业）；所有者确认；约定活码名含 `WT-E2E`；事后在后台删除活码。

**逐步**：DENY 移除 239；审批握手；下发 `{"type":239,"params":{"groupMode":"create","newGroupName":"WT-E2E-活码-<T>"},"expect":{"terminal":"failed","ec":201001}}`；预期止于 `open-customer-group`（入口不存在）或 `fill-new-group-name`（占位），零副作用；停手：出现「生成」按钮被点到 = 活码已创建，记录名称、所有者后台删除。善后：删活码、删相册图。

### 2.10 240 群看板网页（ADD_GROUP_BOARD_WEBPAGE，L2）

**执行器现状**（`GroupBoardWebpageExecutor.kt:24-100`）：`open-conversation` → `await-chat-ready` → `open-group-settings` → `open-group-board`（`GROUP_BOARD_ENTRY`=text「群看板」，**仅内部群**；当前测试群为外部群形态→201001）→ `open-add-webpage`（text「添加」）→ `input-url`（`BOARD_URL_INPUT`=**占位**）→ `submit-webpage`（text「确定」）。载荷：`groupName` + **`fileUrl`**（http(s)，`IntentNormalizer.kt:203-218`）→ **过 SR-11 域白名单**。服务端 L2 钉表→审批。acceptance.py：**DENY**。

**副作用**：内部群看板新增网页项（群成员可见）；可在看板删除（可逆）。当前止于入口/占位 → 零副作用。

**真机前置**：内部测试群（ovan 建的内部群可复用 244 的牺牲群）；SR-11 白名单登记域名（`WT_FILE_DOMAIN` 或管理台设置页）。

**逐步**：DENY 移除 240；白名单登记；审批握手；下发 `{"type":240,"params":{"groupName":"<内部测试群>","fileUrl":"https://example.com/wt-e2e/board-<T>"},"expect":{"terminal":"failed","ec":201001}}`；预期 `open-group-board` 或 `input-url` 201001；停手：网页项出现在看板 = 已添加，手动删除。善后：看板内删除。

### 2.11 243 二维码 URL 入群（QR_CODE_JOIN_GROUP，未登记→L2）

**执行器现状**（`ScanAndQrJoinExecutors.kt:156-208` `QrCodeJoinGroupExecutor`，自报 L2）：**首步 `require-calibrated-wechat`**（`QrCodeJoinPort.calibrated` 生产装配未覆盖→false→`COMMAND_UNSUPPORTED 101002`「未下载或写入相册」）→ `download-and-save-album`（真实下载器，写系统相册，`DevicePortImpls.kt:363-380`）→ `wechat-scan-album-join`（`weChatScanAlbumJoin()` 恒 `QR_NOT_RECOGNIZED`，FR-56 未交付）。载荷 `fileUrl`（过 SR-11）。服务端：**243 不在 `plannedActionNames` 也不在钉表→`riskUnregistered`→L2 fail-closed**（审批理由「未登记」）；openapi REST 面排除集不收（`openapi_registry.go:44-47`，101002）；**管理台 `POST /admin/commands` 不查排除集**，经审批可入队到端侧。acceptance.py：**DENY**。

**副作用**：当前零。若开闸：相册写入一张图（本地）；个微扫码入群=**不可逆加入微信群**（且是微信侧，不是企微）。

**前置**：FR-56 个微规则包（排期外）；牺牲性微信群；SR-11 白名单。

**逐步（本轮只做门取证）**：DENY 移除 243；审批握手；白名单登记 example.com；下发 `{"type":243,"params":{"fileUrl":"https://example.com/wt-e2e/qr-<T>"},"expect":{"terminal":"failed","ec":101002}}`；预期 101002 零下载零 UI（相册不变）。善后：无。

### 2.12 511 日程（GET_MEETING_INFO，L0 只读）

**执行器现状**（`GroupInfoQueryExecutors.kt:222-448` `GetMeetingInfoExecutor`）：`open-workbench` → `open-calendar`（`CALENDAR_ENTRY`=text「日历」；**测试企业工作台无日历入口**→201001）→ `click-date-cell`（「N日」）→ `await-meeting-list` → `collect-meetings`（分页）→ `read-meeting-details`（跨页重找+返回签名校验）。**4 选择器 NOT_CALIBRATED**：`CALENDAR_MEETING_LIST_CONTAINER`、`MEETING_DETAIL_SCHEDULED_TIME/ACTUAL_TIME/ORGANIZER`（`WeworkScreenRules.kt:273-296,806-822`）。载荷 `objectName`=yyyy-MM-dd（格式端侧校验；窗口归服务端）。服务端 L0。acceptance.py：**未列入**。

**副作用**：无（只读）。

**逐步**：直接下发 `{"type":511,"params":{"objectName":"<今天或未来 28 天内 yyyy-MM-dd>"},"expect":{"terminal":"failed","ec":201001}}`；预期 `open-calendar` 201001 零动作；善后：无。真实取证需有日历入口的企业形态 + dump 校准 4 项（阶段 4）。

### 2.13 203 发送文本（SEND_MESSAGE，L0）— 可信发送闸

**执行器现状**（`SendTextExecutor.kt:26-66`）：唯一步 `require-trusted-send-evidence`（`trustedSend==null` → `COMMAND_NOT_IMPLEMENTED 101004`「SEND_NOT_ATTEMPTED… blocked before navigation, input or send」）。产品装配：`SessionRuntime.kt:469 screenEvidenceSend = null`（「203 remains closed」）；`ordinaryTrustedSendV2` 仅当 `TrustedSendV2EnableSwitch.enabled()`（`explicitlyEnabledByUserAdjudication` 默认 false，`TrustedSendV2Assembly.kt:28-33`）；关闭原因枚举含 NOT_ADJUDICATED/NO_CALIBRATED_PROFILE/TITLE_WINDOW_EVIDENCE_UNBOUND/ACCOUNT_AND_TARGET_EVIDENCE_UNAVAILABLE。载荷 `titleList`+`receivedContent`+`atList?`。服务端 L0；`titleList` 受白名单。acceptance.py：**DENY**。R8 B1 裁决书：真机「点击真实发生而回执恒败」——开闸=接受发送后验未校准的 L0 写操作。

**副作用**（若开闸）：真实文本到会话，全员可见；善后 226 撤回（已达标）。

**逐步**：本轮门取证：DENY 移除 203；下发 `{"type":203,"params":{"titleList":["<测试群>"],"receivedContent":"[WT-E2E] 203 门探针 <T>"},"expect":{"terminal":"failed","ec":101004}}`；预期零 UI。真实开闸三选一（所有者）：①开闸接受未校准回执（风险：发了但回执败/没发但回执成）；②维持闸；③提供可信发送证据校准路径（durable claim + 校准 profile + 窗口证据绑定）→ 阶段 4。

### 2.14 205/208/209/218 — 同闸 `require-trusted-send-evidence`

| 型 | 执行器 | 首步 | 后续（不可达） | 载荷 | 服务端 |
|----|--------|------|----------------|------|--------|
| 205 | `RelayMessageExecutor.kt:49` | require-trusted-send-evidence → 201004 | open/locate/longpress-relay/pick/confirm/**verify-unconfirmed**（恒 201004）| titleList, receivedName, originalContent, nameList, extraText? | L0 |
| 208 | `PushMicroDiskExecutors.kt:48` | 同 | open/await-chat/open-micro-disk/pick/send/verify-unconfirmed | titleList, objectName, extraText? | L0 |
| 209 | 同上（文件） | 同 | 同 | 同 | L0 |
| 218 | `PushContentExecutors.kt:46` | 同 | **fetch-file（真实下载）**/…/send-file/verify-unconfirmed | titleList, objectName, fileType?, **fileUrl**, extraText? | L0 + SR-11 |

acceptance.py 全部 **DENY**。门取证：移出 DENY 后各发一发，预期 `failed/201004`「未执行：缺可信发送后验…」零 UI；218 需先登记 SR-11 域。真实发送与 203 同案（R8 B1）；218 另需真机发一次文件取证（R15 B 类）。

### 2.15 503/508 生产旗标

**现状**：503 真机达标 15 发（`CalibratedMyInfoExecutor`，包资产 `assets/wework-profile/wecom-5_0_13-84802.json` 钉扎），**但服务端需 `-enable-query-retention`**（否则端侧 101010 `queryReceiptVersion=null`；`lab-acceptance-env.sh RETENTION=1`）；`-query-503-global-device <Lab设备>` 仅限 Lab 全局回调，**绝不进生产启动行**。508：载荷须 `queryResultVersion=1`（`AllListExecutors.kt:147 require-result-version`），服务端 `-enable-query-508`（`config.go:211`「versioned multi-item508 results」）；本账号通讯录无「群聊」入口→读到空。相关旗标（`config.go:208-215`）：`-enable-query-514`、`-enable-query-239`、`-enable-message-observations` + `-message-observation-policy`。生产：`infra/prod/server.env.example:24-31` 全部「v0.1.0 保持关闭（均未做生产验收）」；`infra/53-deploy/deploy-53.sh` 支持 `EXTRA_ARGS`。

**副作用**：执行面只读零副作用；**旗标是全局产品决策**：开留存=服务端持久化查询正文（503 七字段 / 508 多项体），涉及数据留存与隐私口径；开 508 改变回执 schema。不是设备风险，是发布风险。

**逐步**：所有者定默认值（阶段 4）→ 若开：改 `server.env` 对应 `WT_*`/EXTRA_ARGS、`systemctl restart`、用 acceptance.py 发 503×1（预期 succeeded ec=0）与 508×1（预期 succeeded，nameList 可能为空）读回；验收=服务端 `query_retention_v1` 落库 + 回执字段；善后=回滚旗标即关。

### 2.16 213 手机号加好友（ADD_FRIEND_BY_PHONE，L1）

**执行器现状**（`AddFriendExecutors.kt:25-164`，双语义由 `friend.leavingMsg` 存在与否分流，`IntentNormalizer.kt:497-517`）：**添加**：`open-contacts-tab` → `open-add-friend`（text「添加朋友」）→ `input-phone`（`SEARCH_INPUT` m0f 已校准；**输入手机号后等 `SEARCH_RESULT_ITEM`=占位 `search_result_item_name`，NOT_CALIBRATED**，`WeworkScreenRules.kt:185,724`→201001）→ `send-request`（text「发送」，不可达）。**修改**（无 leavingMsg）：`open-contact-detail`→`write-mark`（`CONTACT_MARK_INPUT` 占位）→`confirm-mark`。服务端 L1（限速 10/min/目标；`friend.phone/name` 受白名单）；执行器 KDoc 称「日配额 100 人次/风控由服务端治理」（本轮未核实服务端配额实现）。acceptance.py：**DENY**；`friend` 嵌套不被人名闸检查。

**副作用**：当前止于 `input-phone`——**手机号已被键入企微搜索框并发出搜索请求**（对目标不可见，但是风控信号：手机号查询频次）；申请未发出。若校准结果卡：真实发出好友申请（对方「新的朋友」可见，不可撤回）。R15 C 类另注「搜索结果项=加陌生人」。

**真机前置**：牺牲账号 B 的手机号；A 对 B 非好友；控制频次（同一号码不反复搜）。

**逐步**：DENY 移除 213；人工核对 `friend.phone` 是 B；下发 `{"type":213,"params":{"friend":{"phone":"<B 手机号>","leavingMsg":"[WT-E2E] 213 自测 <T>"}},"expect":{"terminal":"failed","ec":201001},"post":[["shell","input","keyevent","KEYCODE_BACK"],["sleep:1]]}`；预期：通讯录→添加朋友→搜索框出现 B 的号码→**结果卡定位失败 201001**，零申请；停手：页面出现「发送申请」且被点到 = 已发出；善后：BACK 清空搜索框；B 忽略申请。搜索结果卡校准属阶段 4（dump → 外置规则）。

### 2.17 244 退出群（EXIT_GROUP，L2）— 所有者已放行，本轮主代理真机执行

**执行器现状**（`GroupOpsExecutors.kt:102-179` `ExitGroupExecutor`，自报 L2）：`open-conversation`（精确群名）→ `await-chat-ready` → `open-group-settings`（「更多，按钮」）→ `open-exit`（`SETTINGS_EXIT_ENTRY`=text「退出群聊」，`WeworkScreenRules.kt:729`；**未对 dump 复核**，群设置页底部首屏不可见时 201001）→ `confirm-exit`（找含「群主」文本或 `DIALOG_CONFIRM`=text「确定」；文本含「群主」→ **101005 群主拦截，不退出**；否则点「确定」）→ `verify-exited`（单次 `goBack` 后会话列表无该群名→**也 201004**「目标未显示不等于操作完成」）。载荷 `groupName`。服务端 L2 钉表→审批。acceptance.py：**DENY**。

**副作用**：**不可逆退群**——会话从列表消失、聊天记录不可再访问、群成员看到「xxx 退出了群聊」；回执恒 FAILED 不代表没退。**善后=群主重新邀请**（ovan 拉回），记录不可恢复。

**真机前置**（所有者/ovan 侧）：
1. **ovan 建一个新群，拉设备账号 A 进群**（A 为普通成员，**非群主**）；群名唯一、不含其他真人（只 ovan + A）。
2. A 的会话列表能定位该群（新建群通常在首位）。
3. 所有者明示放行 244（本轮已给）。

**主代理逐步**：
0. 放行：从 `acceptance.py:41` DENY 移除 244，单独提交「所有者 11-30 放行 244 退群（牺牲群）」；`--allow-room '<牺牲群全名>'`；`--dry-run` 通过。准备 `WT_APT`（L2 审批）。
1. 核对：企微前台；会话列表首屏有牺牲群；**记录退群前基线**：截图 + `505` 查询最近会话（L0，已达标）读回 messageList 含该群名。
2. 下发：
```json
{"name":"244 退出牺牲群","type":244,"approve":true,
 "params":{"groupName":"<牺牲群全名>"},
 "expect":{"terminal":"failed","ec":201004},
 "pre":[["shell","input","keyevent","KEYCODE_WAKEUP"],["shell","monkey","-p","com.tencent.wework","-c","android.intent.category.LAUNCHER","1"],["sleep:2"]]}
```
   提交→202 awaiting_approval→approver 决议→携 approvalId 重交→queued→派发。
3. 预期界面（逐步盯屏，`open-exit` 前任一步失败都是零副作用）：
   - `open-conversation`：进群聊天页，标题「<群名>(2)」。
   - `open-group-settings`：群设置页（群聊名称行可读）。
   - `open-exit`：找到「退出群聊」并点击。**找不到 201001**（入口在页底需滚动/文案不同）= 零副作用，如实记，**不滚动硬找、不第二次**（铁律 2）。
   - `confirm-exit`：出现确认弹窗。若文案含「群主」（A 是群主）→ 101005 拦截，零副作用。否则点「确定」→**退出发生**。
   - `verify-exited`：单次 goBack——**注意**：企微退群后多已回到会话列表，这一下 BACK 落在首页=「再按一次退出」提示或退出企微（R15 goHome 根因）；回执 201004。
   - 停手：进的不是牺牲群（标题不符）→ 立即 BACK，不继续；弹窗文案与预期不同（如「解散」「移出」）→ 取消，停。
4. 验收读回（回执不可信，以设备为准）：①`505` 再查，messageList **不含**该群名；②uiautomator dump 会话列表无该群；③ovan 侧看到「A 退出了群聊」；④服务端回执 `failed/201004` 且 `errorReason` 含「缺少绑定目标的已校准后验」（证明是 verify 恒败而非中途失败——若 reason 是其他步的，按该步重判是否已退）。
5. 善后：企微被 BACK 弹出则用 `pre` 的 monkey 拉回；HOME 撤离；记录群名/时间到证据目录；ovan 视需要重新拉 A 进群（下一轮 244 复验或 225 用）。
6. 若出现 `execution_unknown`：**不重试**；E15 人工裁决后再发任何 L2（FR-53 冻结）。

### 2.18 明确不做：234 删除联系人 / 236 删单向联系人

所有者裁决不做。现状登记：`DeleteContactExecutors.kt` 234 `open-contact-detail→open-more-menu→click-delete→confirm-delete→verify-removed`（两分支皆败）、236 `open-my-customers→…→click-batch-delete→confirm-batch-delete→verify-batch-deleted`；均 L2、副作用型、acceptance.py DENY。**不写执行步骤。**

## 3. 阶段化顺序（按「零副作用优先、破坏性最后」）

| 阶段 | 内容 | 型 | 所有者需要做什么 |
|------|------|----|------------------|
| 0 | 环境：`lab-acceptance-env.sh up`、设备在线非暂停、企微手动前台、基线截图、DENY 放行提交、`--dry-run` | — | 无（主代理） |
| 1 | **门取证（零副作用，预期如实失败）** | 233(201004)、223(101005)、243(101002, L2 审批)、203/205/208/209/218(201004)、511(201001)、212 空列表探针(201004) | 212 探针前**肉眼确认「新的朋友」为空** |
| 1' | **244 退群（本轮放行）** | 244 | ovan 建牺牲群拉 A（A 非群主）+ 明示放行 |
| 2 | **所有者在场的低副作用探针** | 222（在场 + 考勤测试企业）、237（接受缓存/他企业记录丢失）、239/240/221（预期止于入口/占位） | 逐型在场点头；240 需内部群；239 需客户联系权限 |
| 3 | **牺牲账号到位后的真实执行** | 220(B 在群内)、213(B 手机号)、212 真实接受(B 发申请)、227/228(测试群→B 单聊) | 提供 B（可互为好友/拉群）；先补 227/228 进脚本名单 |
| 4 | **需裁决/设计/校准** | 203 开闸（R8 B1）与同闸族、233 可信绑定、223 校准+接线、511 企业形态+4 选择器、243 FR-56、503/508 旗标默认值、513 SEARCH_RESULT_ITEM 校准 | 一句裁决 / 设计评审 / 定默认值 |

依赖关系：阶段 3 的 220/213/212 共用 B——**212 真实接受会让 B 成为 A 联系人，之后 220/213 对 B 不再是「非好友」**，所以顺序应 **220 → 213 → 212**（先加、最后接受）。244 的牺牲群可复用给 240（若 ovan 建的是内部群）。

## 4. 所有者配合清单

| 阶段 | 型 | 所有者要做什么 | 主代理做什么 | 验收读回 |
|------|----|----------------|--------------|----------|
| 1 | 244 退群 | ① ovan 建新群、拉设备账号 A 入群（**A 非群主**，群内只 ovan+A）② 回复「放行 244，群名=…」 | 改 DENY 提交；`--allow-room`；L2 审批握手；下发；前后 505 对照；dump | 505 不含群名；ovan 侧「退出了群聊」；回执 201004（verify 恒败） |
| 1 | 212 探针 | 在设备上看一眼「新的朋友」**为空**，回复确认 | 下发 212，预期 201004 零接受 | dump 新的朋友页；回执 201004 |
| 1 | 233/223/243/203/205/208/209/218/511 | 无（233/511 可直接跑；其余需 DENY 放行提交——**所有者一句「同意门取证」**即可批量做） | 各 1 发，钉住门码（201004/101005/101002/201001） | 回执 + dump 前后一致 |
| 2 | **222 打卡** | **在场**；确认考勤测试企业/不进统计；指定「只允许止于 click-clock」；若误打卡走后台作废 | DENY 放行；下发探针；盯屏 | 回执 201001；打卡页无记录 |
| 2 | 237 清理缓存 | 在场；接受本地缓存/其他企业聊天记录丢失 | DENY 放行；L2 审批；下发 | 回执 201001（无「我」Tab）；存储页未变 |
| 2 | 239 客户群活码 | 在场；确认账号有客户联系权限；约定事后删活码 | DENY 放行；L2 审批；下发 | 回执 201001；工作台无「客户群」入口 |
| 2 | 240 群看板 | 提供内部测试群（可复用 244 牺牲群）；SR-11 登记 example.com | DENY 放行；L2 审批；下发 | 回执 201001；看板未变 |
| 2 | 221 待办 | 提供内部成员 B 名 | DENY 放行；`--allow-room B`；下发 | 回执 201001；B 待办为空 |
| 3 | 220 群内加 B | B 进测试群；A 对 B 非好友 | DENY 放行；人工核对 friend.name；下发 | 回执；B「新的朋友」 |
| 3 | 213 手机号加 B | 给 B 手机号 | DENY 放行；核对 phone；下发 | 回执 201001；搜索框已清 |
| 3 | 212 真实接受 | B 向 A 发 1 条申请；确认列表只有这一条 | 下发 | 回执 201004 但 dump「已添加」 |
| 3 | 227/228 | 确认接收人=B 单聊 | 先补 WRITE；放行；人工核对 nameList | 回执 201001 于 confirm；B 会话为空 |
| 4 | 203 + 同闸族 | 三选一：开闸接受未校准回执 / 维持闸 / 给校准路径 | 按裁决 | — |
| 4 | 233 | 设计评审：可信绑定方案 | — | — |
| 4 | 223 | 确认设备账号是否多企业；批准接线+校准 | 校准 HOME_CORP_NAME、接 CurrentCorpPort | — |
| 4 | 511 | 提供有日历入口的企业形态 + 带日程账号 | dump 校准 4 项 | — |
| 4 | 243 | 决定是否排 FR-56 个微规则包 | — | — |
| 4 | 503/508 | 定旗标默认值（留存/隐私口径） | 改 env、重启、复验 | 回执 + 留存落库 |
| — | 234/236 | 不做（已裁决） | 不动 | — |

## 附录 A：回执读法速查

| 看到什么 | 含义 | 下一步 |
|----------|------|--------|
| `succeeded ec=0` | 命令级成功 | 看 dump 确认副作用是否如预期 |
| `failed 201004` + reason「未执行：缺可信发送后验/缺可信绑定」 | 首步 require 闸 | 零副作用，门在；记录 |
| `failed 201004` + reason「…不等于操作完成；缺少绑定目标的已校准后验」 | **末步 verify 恒败** | **破坏动作可能已发生**，立即设备读回 |
| `failed 101005` | 223 校准门 / 244 群主拦截 | 零副作用 |
| `failed 101002` | 243 个微未校准 / 未注册 | 零副作用 |
| `failed 201001` | 节点未找到（占位或页面不符） | 看 stepId 判断停在哪一步、之前有没有点击 |
| `failed 201010` | 企微不在前台 | `pre` 拉前台后重发（不算失败次数） |
| `failed 101003` | 设备被接管暂停 | 收班；设备悬浮窗「恢复」 |
| `execution_unknown` | 不可知 | 不重试；E15 裁决；L2 会被冻结 |
| `awaiting_approval` | L2 待批 | 步骤 `approve:true` + `WT_APT`；或人工决议后携 approvalId 重交 |
| 503 `CIRCUIT_OPEN` | 全局熔断 | 等 65s（脚本自动） |

## 附录 B：源码索引（HEAD 510b033）

- 执行器：`android/feature/executor/src/main/java/cn/worktool/open/feature/executor/commands/`：`AddFriendExecutors.kt`（213/220）、`PassFriendExecutor.kt`（212）、`EfficiencyExecutors.kt`（221/222/223）、`RelayBatchExecutors.kt`（227/228）、`RelayMessageExecutor.kt`（205）、`ScanAndQrJoinExecutors.kt`（233/243）、`CleanCacheExecutor.kt`（237）、`CustomerGroupLiveQrExecutor.kt`（239）、`GroupBoardWebpageExecutor.kt`（240）、`GroupInfoQueryExecutors.kt:222-448`（511）、`SendTextExecutor.kt`（203）、`PushContentExecutors.kt`（218/224）、`PushMicroDiskExecutors.kt`（208/209）、`GroupOpsExecutors.kt`（219/244）、`DeleteContactExecutors.kt`（234/236）、`CommonSteps.kt`/`ChatFlowSteps.kt`（共享导航步）。
- 选择器：`…/runtime/WeworkScreenRules.kt`（NOT_CALIBRATED：86/94/185/275-294/371-378；DEFAULTS 551-928）。
- 运行时：`…/runtime/CommandRunner.kt:235-289`（runSteps 首错即返）、`…/exec/ExecutorErrors.kt`（错误码）、`…/exec/ExecutorRegistry.kt:214`（223 装配）、`…/intent/IntentNormalizer.kt`、`…/intent/CommandIntent.kt:704-827`（载荷字段）。
- 端侧分级：`android/core/task-engine/src/main/kotlin/cn/worktool/open/core/task/Intents.kt:50-147`；夹具 `protocol/risk-levels.json`。
- 产品装配：`android/app/src/main/java/cn/worktool/open/app/SessionRuntime.kt:462-469`、`TrustedSendV2Assembly.kt:28-40`、`DevicePortImpls.kt:342-344,359-383`。
- 服务端：`server/internal/scheduler/guard.go`（分级 40-66、审批 163-272、白名单 279-412、SR-11 433-486）、`pipeline.go:214-309`、`dryrun.go:127-176`、`server/internal/config/config.go:208-215`、`server/internal/api/openapi_registry.go:38-47`、`server/internal/admin/console.go:487+`、`server/internal/admin/admin.go:142-151`。
- 验收脚本：`test/e2e/device/acceptance.py:41-49,174-195,101-152`、`test/e2e/device/lab-acceptance-env.sh`、`plans/b-writes-testgroup.json`（写法范例）。
- 规程与台账：`docs/12-DEVICE-SAFETY.md`、`docs/05-SUPPORT-MATRIX.md` v1.21（B/C 类台账）、`docs/delivery/R15-MATRIX.md`、`docs/10-PARITY-PLAN.md`。
