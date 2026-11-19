# WorkTool-Open 通讯协议规格 v1.0（T2.1）

- 版本：1.4.0（2026-11-13，W4Q9：版本头勘误——头部仍写 1.3.0「八型」而内容已九型（W4Q6 补 244，W6-Q6 Low）；本版纯登记勘误，零行为变更；变更明细见 §10 变更记录）
- 权威声明：本目录（`protocol/`）是协议**唯一权威**（ADR-08）。机器可读权威件：`schema/*.schema.json`（报文）、`state-transitions.csv`（状态机边集）、`state-policy.json`（终态与策略）。本文与机器件冲突时，以机器件为准并登记 AUD 复核。
- 字段语义来源：v1 兼容面 = 上游开源仓库 v2.8.1 还原（证据 `local-private/audit/02` §A，仅字段名/指令号/枚举值/行为语义入库，涉密值一律不录入）；v2 增量 = `docs/02-ARCHITECTURE.md` §5（2026-11-02 用户审阅意见精确规格）。
- 消费方：L1 `android core:protocol`（T2.2）、L2 `server internal/gateway|scheduler|api`（T2.3/T3.2/T3.4）。夹具与金标准向量见 `fixtures/`（§7 消费契约）。

## 1. 范围

| 项 | 内容 |
|----|------|
| In | WS 帧信封（v1 兼容 / v2 安全）、配对与凭据、逐帧鉴权、会话与投递语义、加密、执行状态机、REST 幂等键约定 |
| Out | REST 业务 API 路由细节（apifox 兼容面，T3.2 冻结于 server/）、回调出站签名（T3.2，范式 docs/06 借鉴⑤）、admin API |

## 2. 版本与兼容策略

- **v1 兼容信封**：与上游 v2.8.1 报文互通（服务端须能解上游形态、端侧须能发上游形态）；**鉴权薄弱是已知事实**（上游 robotId 即身份，audit/02 §A.2/E4），v1 面仅用于兼容与迁移，新客户端一律 v2。
- **v2 安全增量**：不改 v1 信封字段，扩展 `meta` 为对象并新增配对/凭据/逐帧鉴权/投递语义。`meta` 为对象 = v2 帧判别条件。
- 服务端必须**同时**服务 v1 兼容路径与 v2 安全会话；同一设备会话只能是一种版本（不混用）。

## 3. 通道与端点

| 通道 | 路径 | 心跳 | 失联判定 | 说明 |
|------|------|------|----------|------|
| v1 兼容 WS | `{host}/webserver/wework/{robotId}` | 5s（`{"type":11}`） | 发送失败即重连 | 上游还原路径；`{host}` 为用户显式配置（SR-04 白名单，禁默认值 ws:// 与裸 IP，SR-09/G9） |
| v2 安全会话 | `POST {base}/api/v2/device-sessions` → `WSS {base}/api/v2/device-sessions/{sessionId}` | 15s | 45s 关闭 | 新客户端首选（docs/02 §5） |
| 配对 | `POST {base}/api/v2/pair` | — | — | TLS 强制（SR-01/09） |

- v1 连接建立：onOpen 后客户端立即发送 `{"td": <Unix毫秒>}`（上游还原）；重连指数退避 5s→600s 上限无限循环（上游还原）。
- v1 确认幂等：`confirm()` 30 秒去重窗口（上游还原）；v2 确认语义由 seq/eventId 承载（§5.4）。
- v2 重连退避：同指数算法，起步 5s，上限默认 120s（可配）；重连后从 `lastReceivedSeq+1` 补发（§5.4.2）。
- 错误码 501013（重复登录/多端互踢）为我方服务端职责（上游客户端已定义该码，服务端未开源；docs/02 §8 鉴权差异行）。

## 4. v1 兼容信封（WeworkMessageListBean）

### 4.1 全字段表（schema：`schema/wire-v1-envelope.schema.json`）

| 字段 | 类型 | 必含 | 语义 | 来源 |
|------|------|------|------|------|
| `socketType` | int | ✅ | 0=心跳 1=消息确认 2=消息列表（指令或上报）3=指令执行结果确认（RAW_CONFIRM） | audit/02 §A.2 |
| `messageId` | string | ❌ | `yyyy-MM-dd#HH:mm:ss#<UUID>`（上游生成时把日期与时间之间的空格替换为 `#`） | audit/02 §A.2 |
| `meta` | string | ❌ | 透传自定义信息（v1 为字符串；v2 扩展为对象，见 §5.2） | audit/02 §A.2 |
| `apiSend` | int | ❌ | 0=后台消息 1=API 指令调用 | audit/02 §A.2 |
| `list` | WeworkMessageBean[] | 条件 | `encryptType=0` 时明文载荷 | audit/02 §A.2 |
| `encryptedList` | string(hex) | 条件 | 加密后 list 的 hex；`encryptType=1` 上游 AES/CBC/PKCS7 | audit/02 §A.2 |
| `encryptType` | int | ❌ | 0=不加密 1=AES/CBC/PKCS7（**默认禁用**：上游硬编码 key/iv，值不录入本目录；本项目实现默认关闭，仅保留解码兼容，SR-02/G2）2=AES-256-GCM（v2，§5.3） | audit/02 §A.2 + docs/02 §5 |

### 4.2 指令/消息类型全表（`WeworkMessageBean.type`）

| 类别 | type | 名称 | 方向 | 备注 |
|---|---|---|---|---|
| 心跳 | 11 | HEART_BEAT | 双向 | v1 裸形态 `{"type":11}` 与信封形态（socketType=0）均须接受 |
| 上报 | 101 | TYPE_RECEIVE_MESSAGE_LIST | 端→云 | 聊天消息列表上报 |
| 上报 | 102 | TYPE_CONSOLE_TOAST | 云→端 | 交互提示 |
| 操作 | 201 | STOP_AND_GO_HOME | 云→端 | 停止任务回首页 |
| 操作 | 202 | LOOP_RECEIVE_NEW_MESSAGE | 端自发/云→端 | 主循环开关 |
| 操作 | 203 | SEND_MESSAGE | 云→端 | 发文本（支持 at/atList） |
| 操作 | 204 | REPLY_MESSAGE | 云→端 | 引用回复 |
| 操作 | 205 | RELAY_MESSAGE | 云→端 | 转发 |
| 操作 | 206 | INIT_GROUP | 云→端 | 建群（拉人/公告/备注/模板） |
| 操作 | 207 | UPDATE_GROUP | 云→端 | 改群配置 |
| 操作 | 208 | PUSH_MICRO_DISK_IMAGE | 云→端 | 推微盘图片 |
| 操作 | 209 | PUSH_MICRO_DISK_FILE | 云→端 | 推微盘文件 |
| 操作 | 210 | PUSH_MICROPROGRAM | 云→端 | 推小程序（R6：WWAPI 剥离后评估替代） |
| 操作 | 211 | PUSH_OFFICE | 云→端 | 推腾讯文档 |
| 操作 | 212 | PASS_ALL_FRIEND_REQUEST | 云→端 | 上游开源版空实现 |
| 操作 | 213 | ADD_FRIEND_BY_PHONE | 云→端 | 手机号加好友（2026-11-14 WAVE4 AD-3·REC-D6 user-adjudicated 补注：双语义——添加语义 friend.phone 必填（提交面/prevalidate fail-fast 口径）；修改语义 friend.name 定位；端侧 friend 必填且 phone\|name 至少其一，leavingMsg 有无=添加/修改分流键） |
| 操作 | 214 | SHOW_GROUP_INFO | 云→端 | 展示群信息 |
| 操作 | 215/216/217 | INIT/UPDATE/DELETED_ANTI_HARASSMENT_RULE | 云→端 | 上游仅常量定义，未见调用；DEC-3 落账（2026-11-14）：首发排除——用户裁定排除，非自动缩减 |
| 操作 | 218 | PUSH_FILE | 云→端 | fileUrl/fileBase64/fileType（G11 外链白名单） |
| 操作 | 219 | DISMISS_GROUP | 云→端 | 解散群 |
| 操作 | 220 | ADD_FRIEND_BY_GROUP | 云→端 | 群内加好友 |
| 操作 | 221 | ADD_NEED_DEAL | 云→端 | 添加待办 |
| 操作 | 222 | CLOCK_IN | 云→端 | 上下班打卡 |
| 操作 | 223 | SWITCH_CORP | 云→端 | 切换企业 |
| 操作 | 224 | PUSH_LINK | 云→端 | 推链接（R6 同 210） |
| 操作 | 225 | MODIFY_GROUP_MEMBER_INFO | 云→端 | 改群成员备注/标签 |
| 操作 | 226 | RECALL_MESSAGE | 云→端 | 撤回消息 |
| 操作 | 227 | RELAY_MULTI_MESSAGE | 云→端 | 批量转发 |
| 操作 | 228 | RELAY_MERGE_MESSAGE | 云→端 | 合并转发 |
| 操作 | 229 | SEND_MULTI_MESSAGE | 云→端 | 批量发送 |
| 操作 | 230 | SEND_MERGE_MESSAGE | 云→端 | 合并发送 |
| 操作 | 231/232 | VOICE_CALL / VIDEO_CALL | 云→端 | 上游仅常量，未见分发；我方语义=自动拒接（FR-51）待 T3.x 冻结；DEC-3 落账（2026-11-14）：首发排除——用户裁定排除，非自动缩减 |
| 操作 | 233 | SCAN_QR_CODE | 云→端 | 扫一扫（传二维码图） |
| 操作 | 234 | DELETE_CONTACT | 云→端 | 删除联系人 |
| 操作 | 236 | DELETE_SINGLE_DIRECTIONAL_CONTACT | 云→端 | 删除单向联系人（W-M5 补登记；nameList 优先、兼容 friend.name，≤50/次；逐名 successList/failList 回执；服务端显式钉 L2，docs/10 规划 L2） |
| 操作 | 237 | WEWORK_CLEAN_CACHE | 云→端 | 清理企微存储空间（W-M5 补登记；无参数；破坏性清理面；服务端显式钉 L2） |
| 操作 | 238 | SEND_BATCH_TEXT_MESSAGE | 云→端 | 批量连续文本发送（W-M5 补登记；receivedContent=JSON 数组字符串 ≥2 条非空；二维矩阵逐格回执；服务端显式钉 L2，docs/10 规划 L1 待裁决——分级漂移登记见 P4 C-7） |
| 操作 | 239 | CREATE_CUSTOMER_GROUP_LIVE_QRCODE | 云→端 | 创建客户群永久入群活码（W-M5 补登记；newGroupName 必填、兼容 groupName——2026-11-14 WAVE4 AD-3·REC-D9 user-adjudicated：目录 Required/example 已统一 newGroupName 主名，groupName 降迁移期只读别名（T3.2 冒烟后撤）；select 模式 selectList≤5；成功经 504 通道回传二维码（extraText="239" 隔离留存）；REST/cron 提交门=`-enable-query-239` 默认关；服务端显式钉 L2） |
| 操作 | 240 | ADD_GROUP_BOARD_WEBPAGE | 云→端 | 添加群公告网页（W-M5 补登记；groupName+fileUrl（http(s)）必填——URL 字段名已冻结=顶层 fileUrl（2026-11-14 WAVE4 AD-3·REC-240 user-adjudicated），objectName 降级迁移期只读别名（T3.2 冒烟后撤）；仅内部群；服务端显式钉 L2） |
| 操作 | 244 | EXIT_GROUP | 云→端 | 退群（W4Q6 补登记；groupName 必填；离开群聊破坏性写面；服务端显式钉 L2，docs/10 规划 L1、端侧执行器 L1——分级漂移待裁决） |
| 日志 | 301/302 | ROBOT_LOG / ROBOT_ERROR_LOG | 端→云 | 运行日志上报（v2 须过脱敏管道 SR-06） |
| 日志 | 303 | ROBOT_CONTROLLER_TEST | 云→端 | 接口测试 |
| 日志 | 304 | ROBOT_QUEUE_CLEAR | 云→端 | 清空待执行指令队列 |
| 获取 | 501 | GET_GROUP_INFO | 端执行→云 | |
| 获取 | 502 | GET_FRIEND_INFO | 端执行→云 | |
| 获取 | 503 | GET_MY_INFO | 端执行→云 | |
| 获取 | 504 | GET_GROUP_QRCODE | 端执行→云 | 群二维码回调 |
| 获取 | 505 | GET_RECENT_LIST | 端执行→云 | 最近会话 |
| 获取 | 506 | GET_CORP_LIST | 端执行→云 | 企业列表 |
| 获取 | 507 | GET_ALL_FRIEND_INFO | 端执行→云 | 全部好友 |
| 获取 | 508 | GET_ALL_GROUP_INFO | 端执行→云 | 全部群 |
| 获取 | 509 | GET_LOCAL_FILE | 端执行→云 | 上传本地文件（2026-11-14 WAVE4 AD-3·REC-D1 user-adjudicated：filePath 可选，缺省=当前日志文件；catalog Required 已改 nil 同口径） |
| 获取 | 512 | GET_GROUP_MEMBER_INFO | 端执行→云 | 查询群成员信息（W-M6 扩展段补登记；groupName 必填；群名/群主/公告/成员列表=群详情页可见子集；结果经 socketType=2 结构化上行 → query_result 事件回调） |
| 获取 | 514 | GET_LOG_SNIPPET | 端执行→云 | 查询日志片段（W-M6 扩展段补登记；objectName=messageId 模式或 logStartTime/logEndTime 时间段模式至少其一；双模式互斥单飞；结果走 514 受控签名回执专用通道（RAW_CONFIRM 扩展）；提交门=`-enable-query-514`+`-enable-query-retention` 默认关） |
| 获取 | 515 | GET_GROUP_NAME_INFO | 端执行→云 | 查询群名/群备注（W-M6 扩展段补登记；groupName 必填；轻量查询不读成员列表（退群分支文本判定）；结果经 socketType=2 结构化上行 → query_result 事件回调） |
| 配置 | 307 | ROBOT_CONFIG_UPDATED | 云→端 | 配置更新通知（config_notification 联动，docs/10 B3；2026-11-19 生产收敛 WF1 落地：**载荷忽略——通知即全量重拉**；端侧事件，REST 提交面不收——openapi 注册表注记同 212 先例；触发源=管理台保存设备域期望值 PUT settings/device/\<id\>/runtime-window 成功后经 pipeline 尽力下发，幂等键 config-notify-\<domain\>-\<desiredVersion\>，失败仅审计不回滚保存，601 reconcile 仍为人工兜底；调度分级=plannedActionNames 已实现名单 L0（零企微 UI 副作用）。设备侧收到后经设备凭据认证 GET /api/v2/device-config 拉取期望快照（域=runtime_window 试点，形状同 601 载荷减 type：domain+version=desired+runtimeWindow 三键）→ 严格校验（域恰为试点域、version 正整数、分钟 0..1439）→ AppSettings.applyRuntimeWindowConfig 原子落盘 → 读回验证成功才回执成功（校验/落盘/读回任一失败=保持旧配置诚实失败）；301 configVersions 推进 runtime（configAck/persisted 仍由 601 回执推进——307 拉取路径零新增状态推进面）） |
| 配置 | 601 | DEVICE_RUNTIME_WINDOW | 云→端 | 设备运行时段配置下发（M3-4 设备域试点，WAVE5-T2a 2026-11-14 纯追加；6xx=WorkTool-Open 设备配置扩展段首型——上游 apifox 无 6xx 页面，段位占用核对以注册表 grep+本表/catalog/fixtures 三面一致留证替代[本项目无 apifox 实体]，留证=scratch w5-t2a/601-type-number-occupancy-evidence.txt；载荷 domain=试点域短名 runtime_window + version（期望版本，正整数）+ runtimeWindow{enabled,startMinute,endMinute}→端侧写 AppSettings 运行时段（FR-52 域）+ 落盘版本键；成功回执 metaJson 携 configAck:{domain,version}→服务端推进 config_state persisted，301 环境快照 configVersions 块（SessionRuntime 会话建立自动上报）推进 runtime，伪版本（>desired 或域未开通）拒收并审计 config_ack_rejected；主下发面=设备域 reconcile POST settings/device.\<id\>.runtime_window/reconcile[幂等键 config-\<domain\>-\<desiredVersion\> 四元组]，REST 直提面随注册表放行=L0[设备本地配置写零企微 UI 副作用]） |
| **v2 控制类** | 901 | CREDENTIAL_ROTATE | 云→端 | 凭据轮换（§5.5.1） |
| **v2 控制类** | 902 | CREDENTIAL_REVOKED | 云→端 | 撤销广播（§5.5.2） |
| **v2 控制类** | 903 | RESYNC_REQUEST | 双向 | seq 乱序/冲突后重新同步（§5.4.4） |
| **v2 控制类** | 904 | JOURNAL_REPLAY | 端→云 | 离线 journal 补报（§5.4.5） |

- 9xx 为 WorkTool-Open 扩展段：90x 无碰撞；新增控制类型必须先在本表登记。6xx 为 WorkTool-Open 设备配置扩展段（M3-4 起启用，601 首型；上游 apifox 无 6xx 页面）；新增设备配置类型同样必须先在本表登记。
- **段位事实（2026-11-12 W2-1 核对修正；2026-11-13 W4Q6 补 244 行后更新，W4Q9 头部勘误）**：W-M5/W-M6 批（上游 APK 常量实证 cmd-catalog 对账 + apifox 全量映射，openapi_registry.go）入册的 236~240/244、510~515 中，本表登记 236/237/238/239/240/244 与 512/514/515 九型（v1.3.0 八型 + W4Q6 补 244 = 九型；此前 v1.0「上游已还原类型仅 11~509」的段位自述已过期；补行依据=catalog/prevalidate/fixtures 三面真实契约，见下方必填集）。**尚无表行**：仅 510/511/513（机器契约分布于 `openapi/compat-openapi.yaml`+catalog+fixtures，P4 判定=扩展段分布事实，非欠账）。244 EXIT_GROUP 补行（W4Q6，P4 C-8 登记欠账销账）：与 236~240 同族同批、三面契约齐备（catalog Required=groupName、prevalidate 表外透传、fixtures 已由 TestCatalogExamplesFixtureInSync 锁定）。
- **首发排除裁决（DEC-3，2026-11-14 WAVE4-L2 落账）**：七项 215/216/217/231/232/241/242 经用户裁定**排除出首发**（上游无契约页实证——双侧皆无定义页，Codex 裁定转呈，用户 D-DEL-3 按建议版纳入；**用户裁定排除，非自动缩减**；241/242 无本表行，账本行见 `docs/delivery/CAPABILITY-LEDGER.json`）。同批维持裁定：243 维持 QR_NOT_RECOGNIZED 诚实失败现状；X11-P2 维持 registry/组合模式普通推送拒绝；X11-P4 维持 239 全模式 L2 审批。排除集与四层拒绝纵深（openapi 注册表/compat 路由/admin 目录/端侧 COMMAND_NOT_IMPLEMENTED）不因裁决放宽——再纳入须新裁决+契约定义先行。
- **补行十型必填集（2026-11-12 W2-1 登记，同日 W6 独审 F-4 口径澄清；2026-11-13 W4Q6 增 244；2026-11-14 WAVE4 AD-3 user-adjudicated 两值落账——239: groupName→newGroupName（REC-D9 canonical 主名统一）、240: groupName→groupName, fileUrl（REC-240 URL 必填补齐）；2026-11-14 WAVE5-T2a 增 601（M3-4 设备域试点纯追加，九型冻结基线不动）；与 `server/internal/admin/catalog.go` `Required` 逐字一致——注意该值是「提交面」（catalog Required=管理台最小可提交必填字段）口径，非端侧解析全集：端侧实际解析更宽，236=nameList|friend.name 至少其一（nameList 优先，≤50）、514=消息 ID 模式（objectName，originalContent 兼容读）或时间段模式（logStartTime/logEndTime）至少其一，其余八型两口径一致；十型均不在 `compat/prevalidate.go` 提交面必填表内=表外透传；防漂移断言=server `TestSpecSection42RequiredInSync`）**：
  - 236: friend.name
  - 237: 无
  - 238: titleList, receivedContent
  - 239: newGroupName
  - 240: groupName, fileUrl
  - 244: groupName
  - 512: groupName
  - 514: objectName
  - 515: groupName
  - 601: domain, version, runtimeWindow.enabled, runtimeWindow.startMinute, runtimeWindow.endMinute
- 图片上报旁路（上游还原，不走 WS）：`{receivedName, groupName, groupRemark, image(base64), robotId, roomType, atMe:false, textType:2}` POST 到服务端配置的回调 URL。v2 策略：回调出站仅 metadata/referenceId，不 echo 内容（docs/02 §6.1）。

### 4.3 关键子结构与错误码

- `roomType`：0=未知 1=外部群 2=外部联系人 3=内部群 4=内部联系人。
- `textType`：0=未知 1=文本 2=图片 3=语音 4=名片 5=视频 6=定位 7=小程序 8=链接 9=文件 10=警告 11=腾讯文档 12=群接龙 13=合并聊天记录 14=群收集表 15=引用回复 16=内部群机器人通知 17=视频号视频 18=视频号直播。
- `SubMessageBean{sender(0 他人/1 自己/2 系统), textType, itemMessageList[], nameList[], imageRepeat, imageSize, image}`；`ItemMessageBean{feature(0 消息头上方系统信息/2 消息内容), text}`；`Friend{phone, name, markName, markCorp, markExtra, tagList[], newFriend, leavingMsg}`。
- 203 可选本机执行限定：`errorCode=0` 表示执行结果，**不表示收件方送达**。可信发送适配器的回执可在 `metaJson` 中成对携带 `executionEvidence="LOCAL_SENT"`、`recipientDelivery="UNKNOWN"`。仅表示设备报告本机发送已确认；无字段的旧回执不得升级为该证据。
  - 服务端仅对非干跑 203、匹配的结果 type、成功且无失败目标的回执投影这两个固定枚举到 outbox/回调与 OpenAPI；不透传任意 `metaJson`。元数据必须是至多 64 KiB 的单一 JSON 对象，限定字段重复、缺失、非字符串、不支持值，或存在 `deviceDryRun` 时均不授予本机发送证据；既有 `errorCode`/终态处理保持兼容。
  - 203 设备干跑声明：匹配结果 type 的回执在 `metaJson` 中携带严格 JSON 布尔 `deviceDryRun: true` 时，服务端可另行投影同名白名单字段到 outbox、单条/历史 OpenAPI 与回调。仅接受至多 64 KiB 的单一对象，拒绝重复的顶层解转义键、畸形或尾随数据；不复制任意元数据。该字段是客户端模式声明，不证明无副作用、历史尝试情况或收件方送达，不改变服务端 `dryRun` 或命令终态。缺字段的旧记录不回填；显式 false/null/错型字段不成为声明，也不能通过删除标记降级授予 `LOCAL_SENT`。
  - 缺少或不合法的限定只表示没有该证据，不证明未发送，也不允许自动重发。管理页显示收件方送达未知；回调的 `delivered` 是回调投递状态，不是聊天消息送达。
  - 当前产品没有满足动作关联稳定消息 ID、完整历史水位及原子窗口重验契约的 Android 适配器，该可选路径默认不启用。合成测试不构成真机发送或物理断电恢复证据。
- 执行结果回执（socketType=3 载荷，schema：`schema/exec-callback.schema.json`）：`ExecCallbackBean{rawMsg, errorCode, errorReason, runTime, timeCost, successList, failList, metaJson}`；`rawMsg` 为 v1 兼容回显，v2 SHOULD 省略（泄露面收敛）。
- 502 的名单正文沿用 `rawMsg` 中的 `[{"type":502,"nameList":[...]}]`。当前设备按观察顺序保留显示名，同名行及跨页重复观察可能多次出现（显示名不是稳定身份，不做同名去重丢弃）。`errorCode=0` 表示读取流程按兼容条件结束，名单完整性仍未知。空数组表示本次未观察到名称，可能仍在加载。分页停止信号分别建模：空区域（`EMPTY_REGION`，可能仍在加载）、滚动未获接纳（`SCROLL_REJECTED`，边界信号，非末页证明）、滚动无进展（`NO_SCROLL_PROGRESS`，滚动被接纳但页面观察与上一页一致）、重复页（`REPEATED_PAGE`，页面观察与非连续先前页一致）。停止读取不等于完整名单；真实末页需要独立的页面级证据（当前未校准），任何停止信号都不构成完整性证明。达到页数上限（`PAGE_BUDGET_EXHAUSTED`）时失败并丢弃部分名单。507（全部好友=「我的客户」外部客户面）同款分页与停止语义，结构化正文仍为 `{type, nameList}` 冻结形状。
- **502/507 分页观察声明（`metaJson.queryPagination` v1，2026-11-12 增补）**：成功的 502/507 回执可在 `metaJson` 携带 `"queryPagination": {"version":1, "partial":true, "stopReason":"<上列枚举>", "observedPages":<0..10000>}`。`partial` 恒为 `true`（当前证据模型下无法证明真实末页，不得声明 false）；`observedPages` 为位置表达（完成的受限列表读取次数，含空/重复观察，非 distinct 页数）。服务端只投影这四个冻结字段的严格白名单形状到 exec_result outbox 载荷与 OpenAPI `history/results`（键缺席=未声明，不回填）；声明存在但形状非法时服务端仅审计（`query_pagination_invalid`），不改变回执终态处理。**版本兼容评审**：① 502 `rawMsg` 名单形状、507 结构化正文形状均不变，既有 101 消息通道与回执消费者不受影响；② 字段为回执 `metaJson` 增量键，旧服务端忽略（`metaJson` 既有消费均为白名单投影，未知键不透传），旧端不发送则键缺席，双向兼容；③ 与既有 `query508` manifest、`executionEvidence`/`deviceDryRun` 投影同一纪律（严格形状、重复键拒绝、失败回执不携带）。
- **508 顺序与丢页诊断（服务端读回，2026-11-12 增补）**：508 逐项 `resultItemIndex` 保持严格递增推送顺序；服务端在多正文项读回 API（管理台 `query-items`）输出 `missingIndexes`（`[0, max(已见最大序号, 声明数-1)]` 范围内无记录序号的有界前 100 个，空数组=当前证据下无缺口记录）。缺口是观察证据，不证明清单完整（`coverage=unverified` 语义不变）。该字段为读回 API 增量键，旧消费者可忽略，无 schema 迁移。
- 错误码族：`0`=成功；`10xxx`=格式/权限错误（已知 101012 单指令异常重试后仍失败）；`20xxx`=执行错误（已知 201011 建群失败、201108 文件存储异常）；`50xxx`=服务端错误（已知 501011 robotId 错、501012 robotKey 错、501013 重复登录）。已知值为上游已还原子集，完整表以 apifox 对照补齐（§9）。

### 4.4 载荷字段冻结状态

| 状态 | 字段 |
|------|------|
| 已还原（可依赖） | `type/roomType/textType/at/atList/extraText/fileUrl/fileBase64/fileType/friend/subMessageList(itemMessageList,nameList,imageRepeat,imageSize,image)` 及 §4.3 子结构 |
| 待冻结【T3.2 apifox 冒烟时确认】 | 指令正文与目标会话字段名（候选 `receivedContent`/`targetRoom`，夹具暂用候选名并在 `fixtures/README.md` 标注）；`runTime` 精确格式；successList/failList 元素结构 |

## 5. v2 安全增量（docs/02 §5 全量落地）

### 5.0 落地映射（docs/02 §5 条目 → 本文章节）

| docs/02 §5 条目 | 落地 |
|---|---|
| 配对码 6 位/TTL 10min/单次有效 | §5.1.1 + `schema/pair-request.schema.json` |
| Ed25519 签名公钥 + X25519 临时公钥分列两字段 | §5.1.2 + pair-request schema 两字段 |
| deviceToken 256-bit/服务端仅存 hash/端侧 Keystore | §5.1.3 + `schema/pair-response.schema.json` |
| 逐帧 `meta{ts,nonce,hmac}` 输入式 | §5.2（冻结） |
| payloadDigest = SHA-256(RFC 8785) | §5.2.2（冻结） |
| 时钟容差 ±30s / nonce 双向 5min | §5.2.3 |
| 30 天轮换（重协商复用签名公钥）/tokenVersion 撤销/REVOKED 广播/重连校验失败强制重配对 | §5.5 |
| seq 严格递增 + eventId 去重（同内容回执/异内容关闭） | §5.4 |
| 幂等键 `tenant+actor+operation+key`（24h，变参 409） | §5.6.1 + `state-policy.json` |
| 墓碑 ≥7 天 | §5.6.2 + `state-policy.json` |
| execution_unknown 三原则 | §5.6.3 + `state-transitions.csv` |
| encryptType=2 AES-256-GCM；会话密钥 ECDH(X25519)+HKDF-SHA256 | §5.3 |
| 心跳 v1 5s / v2 15s/45s | §3 |

### 5.1 配对与凭据

#### 5.1.1 配对码
控制台生成：6 位数字，TTL 10 分钟，**单次有效**（一次成功配对即作废；过期作废）。生成与消费均在服务端，配对码不落端侧持久存储。

#### 5.1.2 配对请求（schema：`pair-request.schema.json`）
`POST /api/v2/pair`（TLS 强制），体字段：

| 字段 | 必含 | 约束 |
|---|---|---|
| `pairingCode` | ✅ | `^[0-9]{6}$` |
| `deviceId` | ✅ | `^[A-Za-z0-9._-]{8,64}$`，首次启动生成并持久化 |
| `deviceName` | ❌ | ≤64 字符，展示用 |
| `ed25519PublicKey` | ✅ | 32 字节 hex（`^[0-9a-f]{64}$`），AndroidKeystore 生成的**签名公钥**；服务端注册 |
| `x25519EphemeralPublicKey` | ✅ | 32 字节 hex，每次配对/重协商新生成的**临时公钥**，与签名公钥**分列两字段**（docs/02 §5 冻结） |

拒绝条件：配对码无效/过期/已用（403 `PAIRING_CODE_INVALID`）、公钥格式非法（400）。重复 `deviceId` 携新配对码 = 重新绑定（覆盖注册公钥，旧 deviceToken 立即失效）。

#### 5.1.3 配对响应（schema：`pair-response.schema.json`）
| 字段 | 语义 |
|---|---|
| `deviceToken` | 随机 256-bit hex；**逐帧 HMAC 密钥即其原始字节**；服务端仅存 SHA-256 hash；端侧 Keystore 加密存储（SR-05/G5） |
| `tokenVersion` | 初始 1 |
| `sessionId` | 本次协商会话 ID，HKDF salt 输入 |
| `serverX25519PublicKey` | 服务端 X25519 临时公钥（每次配对/重协商新生成） |
| `heartbeatIntervalSeconds`=15 / `sessionTimeoutSeconds`=45 | docs/02 §5 冻结值 |
| `rotationIntervalDays` | 默认 30（≥1 可配） |
| `wsPath` | `/api/v2/device-sessions/{sessionId}` |

### 5.2 逐帧鉴权（冻结）

#### 5.2.1 meta 对象（v2 帧判别：`meta` 为对象）
```
meta = { ver:2, ts, nonce, hmac, seq, eventId, commandId, tokenVersion }
```
（完整约束见 `command-envelope.schema.json#/definitions/frameMeta`；全部字段必含，`additionalProperties:false`。）

#### 5.2.2 HMAC 输入式（冻结；2026-11-02 AUD-03 C-9 修订：seq 纳入防篡改）
```
hmac = HMAC-SHA256(key = deviceToken 原始字节,
                   msg = UTF-8( commandId "|" eventId "|" seq "|" ts "|" nonce "|" payloadDigest ) )
payloadDigest:
  encryptType=0 → hex(SHA-256( JCS(RFC 8785 规范 JSON) of `list` ))；list 缺失或空数组按空字节串计
  encryptType=2 → hex(SHA-256( UTF-8 bytes of `encryptedList` 字符串原样 ))  ← 先验签后解密
```
- **seq 纳入 HMAC 输入（C-9）**：修复明文帧（encryptType=0）seq 不受任何完整性保护的缺陷（此前仅加密帧经 GCM AAD 覆盖 seq）。篡改 seq → HMAC 失配 → 4401；真实签名的乱序/回退 seq 仍由 §5.4.2 判定（HMAC 通过后 4405+903）。**v1 兼容帧无 HMAC，不受影响。**
- 非 16 进制输出一律小写 hex（64 字符）。
- 金标准向量（含 inputString 全文与期望 hmac，正例 + 篡改 seq 必败反例）= `fixtures/hmac-vector.json`；空载荷 SHA-256 常量：`e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`。

#### 5.2.3 时钟与 nonce
- **±30s**：`|ts − 接收方now| > 30s` → 拒帧并关闭会话（关闭码 4403 `clock_skew`）。
- **nonce 双向 5 分钟去重**：每方向独立维护（发送侧生成唯一性由 128-bit 随机保证；接收侧 5 分钟窗口内重复 → 4402 `nonce_replay`）。

#### 5.2.4 校验顺序（实现必须一致，便于测试）
格式校验 → tokenVersion → ts（±30s）→ nonce（5min 窗口）→ hmac → seq/eventId →（若 encryptType=2）解密。任一步失败即拒帧；鉴权类失败关闭会话。

#### 5.2.5 WS 关闭码（v2 会话）
| 码 | 含义 |
|---|---|
| 4400 | 帧格式/schema 非法 |
| 4401 | 鉴权失败（HMAC 不符/无凭据） |
| 4402 | nonce 重放 |
| 4403 | 时钟偏差超差 |
| 4404 | tokenVersion 校验失败（→ §5.5 重协商或强制重配对） |
| 4405 | seq 乱序或 eventId 冲突（→ 903 重新同步） |

### 5.3 加密（encryptType=2）

- 算法：**AES-256-GCM**（修复上游硬编码 CBC，SR-02）。
- 会话密钥派生（冻结）：
```
shared = X25519(设备配对临时私钥, serverX25519PublicKey)
K_session = HKDF-SHA256(ikm=shared, salt=UTF-8(sessionId), info="worktool-open/v2/session", L=32)
```
- 每次配对/重协商（§5.5）产生新 X25519 对 → 新 K_session（前向隔离以协商周期为界）。
- GCM nonce（12 字节，冻结）：`bytes[0:12] of SHA-256(UTF-8(eventId))`（帧唯一、确定性、免传输）。
- GCM AAD（冻结）：`UTF-8("ver=2|seq=" + seq + "|eventId=" + eventId + "|ts=" + ts)`（seq 自 C-9 起已由 §5.2.2 HMAC 覆盖全部帧，AAD 对加密帧保留为纵深防御）。
- `encryptedList` 编码：`hex( 密文 || 16字节tag )`，承载与 v1 `list` 相同的 JSON 数组明文。
- 解密失败/验签失败 = 帧整体拒绝（不得部分接受）。

### 5.4 会话与投递语义

#### 5.4.1 建连与 hello（schema：`session-hello.schema.json`）
设备 `POST /api/v2/device-sessions`（携带 deviceId；凭据续期场景见 §5.5.1）取得 `wsPath` 后建连，**首帧 hello**：
```
{ type:"hello", deviceId, tokenVersion, lastEpoch, lastReceivedSeq,
  capabilities:{clientVersion, encryptTypeMax, commands[]},
  meta:{ ver:2, ts, nonce, hmac, seq:1, eventId, commandId:"", tokenVersion } }
```
- `lastEpoch`：端侧 journal 已应用的最小命令 epoch——服务端不得下发更小 epoch（端侧拒旧，docs/02 §5.1）。
- `lastReceivedSeq`：端侧持久确认的最高入向 seq——服务端从此值 +1 补发（不丢不重）。
- hello 为空载荷帧（payloadDigest=空串哈希）。
- 服务端应答 `hello_ack`：`{type:"hello_ack", serverTime, resumeFromSeq, heartbeatIntervalSeconds, sessionTimeoutSeconds, meta{…}}`（**T3.4 已冻结**：schema = `session-hello-ack.schema.json`，字段全集见 §5.7；以 Go 网关实际产出字节为基准三方对齐，基准夹具 `fixtures/session-hello-ack.go-actual.json`。不变式：`serverTime==meta.ts`；`resumeFromSeq==meta.seq==lastReceivedSeq+1`）。

#### 5.4.2 seq（每会话每方向严格递增，从 1 起）
- seq 已纳入 §5.2.2 HMAC 输入（C-9）：篡改 seq 在 HMAC 步失败（4401）。
- 乱序/回退 → 拒帧 + 关闭 4405 + 发起 903 重新同步（服务端自 `lastReceivedSeq+1` 重放未确认事件）。
- 重连的 seq 起点**按方向区分**（v1.2.0 澄清，修 W-M3R 暴露的三方歧义——原文"新连接 seq 重新从 1 起"仅适用设备→服务端方向）：
  - **设备→服务端**：新连接重新从 1 起（hello `meta.seq` 恒 1，schema 冻结）；
  - **服务端→设备**：跨连接**自持久确认点连续**——`hello_ack.meta.seq = resumeFromSeq = hello.lastReceivedSeq + 1`，后续帧连续 +1；端侧接收计数器重连后以 `lastReceivedSeq` 预置（期望首帧 = `lastReceivedSeq+1`）。跨进程重启时端侧计数复位为 0，由服务端自 1 补发 + 端侧 eventId/commandId 去重（§5.4.3/§5.4.5）兜底不重不丢。

#### 5.4.3 eventId 去重
- 重复 `eventId`：**同 payloadDigest**（同内容重复）→ 幂等回执原确认（不得重复副作用）；**异 payloadDigest**（同 ID 异内容）→ 冲突，关闭 4405。

#### 5.4.4 重新同步（903）
触发：seq 乱序、eventId 冲突、会话恢复后区间不连续。动作：关闭当前流 → 以持久确认点为基线重放（服务端）或重发 journal（端侧 904）。

#### 5.4.5 离线合并（docs/02 §5.2）
- 端侧已执行事件补报：`source:"local"`；服务端按 `(ruleId, eventHash)` 去重。
- 跨 session 去重：`commandId` 墓碑（§5.6.2）。
- 端侧崩溃恢复 = SQLite journal 重放 + 最小命令 epoch 拒旧（docs/02 §5.1）。

### 5.5 凭据轮换与撤销

#### 5.5.1 轮换（默认 30 天，`rotationIntervalDays`）
1. 服务端到期下发 `type=901 CREDENTIAL_ROTATE`（**必须 encryptType=2**，走当前已鉴权加密会话）：新 `deviceToken`、`tokenVersion+1`、新 X25519 公钥对（服务端新临时公钥随帧下发，设备重协商新生成临时密钥对）。
2. 设备以新凭据发首帧（`meta.tokenVersion`=新值，HMAC 用新 token）确认切换。
3. 切换确认后旧 deviceToken 立即失效；未确认前双值并验（切换窗口内接受新旧之一，但 nonce/ts 窗口各自独立）。
4. **离线错过轮换**：重连时 hello `tokenVersion` 落后 → 4404 → 设备走**重协商**：`POST /api/v2/device-sessions` 携带 `deviceId + Ed25519 签名(deviceId|ts|nonce)`（**复用配对时注册的签名公钥**，无需新配对码）；验证通过签发新凭据。

#### 5.5.2 撤销
管理员撤销：`tokenVersion+1` + 在线会话广播 `type=902 CREDENTIAL_REVOKED` 并关闭；离线设备重连时版本校验失败（4404）且**无有效重协商资格**（撤销类版本差）→ **强制重新配对**（新配对码走 §5.1）。撤销事件入审计（SR-12）。

### 5.6 投递语义（服务端侧）

#### 5.6.1 API 幂等键（docs/02 §5）
- 键构成：**`tenant + actor + operation + key`**（四元组唯一；口径以 docs/02 §5 / AUD-02 C5 为准）。
- 窗口 24h：同键同规范参数 → 返回原响应（重试安全）；同键**变参** → `409 IDEMPOTENCY_CONFLICT`。
- 范围：**全部 POST 创建类端点**（docs/06 借鉴②教训）。参数见 `state-policy.json#idempotency`。

Admin cron 创建的兼容落地例外与具体契约见 [创建意图](../docs/CRON-CREATION-INTENTS.md)：
`POST /api/v1/admin/cron-jobs` 仅显式 JSON `idempotencyKey` 进入创建回执事务；
无 key 的旧客户端保留旧行为，不宣称防重。该端点的 key 全局唯一、归属来自当前认证
凭据及其服务端租户，`actor` 只绑定参数不授予权限；24h 后创建失败关闭，最小回执永久
保留，历史创建与当前启用/停用/删除状态分离。定时 occurrence 幂等键不作创建意图。

#### 5.6.2 设备墓碑
- 保留 **≥7 天**（7d > 300s 投递 TTL + 24h 幂等窗 + 30s 时钟偏差，`state-policy.json#tombstone`）。
- 内容仅元数据（commandId/eventId/终态/时间戳），**不含消息正文**；清理前置条件：该 commandId 无 pending `execution_unknown`。

#### 5.6.3 execution_unknown 三原则（docs/02 §5.1 原文落地）
1. **只凭持久证据对账**（设备 journal / `reconcile_unstarted` 类边），**禁止超时推断成败**；
2. **非幂等指令永不自动重试**；
3. **L1/L2 危险指令存在 unknown 待核时，冻结同类新指令**（FR-53 联动）。
- 进入边：E06/E07/E08（服务端重启/会话丢失/失联）+ E17/E18（300s ACK TTL 到期且无持久传输证据，AUD-03 C-10）；离出边：E12（证据·成功）/E13（unstarted）/E14（证据·失败）/E15（人工裁决，审计留痕）。

### 5.7 控制帧与关键帧 schema 冻结（T3.4，2026-11-03）

W-M3R 真机回归暴露的三方不一致（Go 产 hello_ack / python 收 / Kotlin 按 v2 信封规则拒 → 执行层未装配，AUD-06）在本节关闭：**控制帧与关键帧的字段全集以机器件为权威**，Go/python/Kotlin 三方一致消费。

#### 5.7.1 承载形态（两种，判别规则冻结）

| 形态 | 帧 | 判别 |
|---|---|---|
| **独立控制帧**（不承载于信封，无 `socketType`/`messageId` 字段） | hello、hello_ack | 顶层 `type` 为**字符串**且携带 `meta` 对象 |
| **信封载荷单元**（`socketType=2` 信封 `list` 的一个元素，与业务指令同信封同逐帧鉴权） | 901~904 | 载荷 `type` 为整数（§4.2 全表） |

- v2 会话实现不得以 v1/v2 信封 schema（`socketType` 必含）校验独立控制帧——此即 W-M3R 拒收根因。
- 901 所在信封**必须 encryptType=2**（§5.5.1，schema 无法表达信封级约束，由实现校验）。

#### 5.7.2 字段全集（schema 权威，此处为索引）

| 帧/schema | 文件 | 关键冻结点 |
|---|---|---|
| hello | `session-hello.schema.json`（既有） | seq 恒 1、空载荷帧 |
| hello_ack | `session-hello-ack.schema.json`（**新**） | `serverTime==meta.ts`；`resumeFromSeq==meta.seq==lastReceivedSeq+1`；heartbeat=15/sessionTimeout=45 const；`meta.commandId` 空。基准夹具 = `fixtures/session-hello-ack.go-actual.json`（本地实服务采集字节） |
| 901 CREDENTIAL_ROTATE | `control-payload.schema.json#/definitions/credentialRotate`（**新**） | `{type:901, deviceToken(hex64), tokenVersion(≥2), serverX25519PublicKey(hex64)}`，additionalProperties:false |
| 902 CREDENTIAL_REVOKED | `…/credentialRevoked`（**新**） | `{type:902}`，撤销后版本由 `meta.tokenVersion` 承载 |
| 903 RESYNC_REQUEST | `…/resyncRequest`（**新**） | `{type:903}`（Go 现产形态为基准） |
| 904 JOURNAL_REPLAY 补报（端→云） | `…/journalReplay`（**新**） | `{type:904, entries:[{commandId(uuid), epoch(≥0), started(bool), outcome(词表), source(local \| durable_reliable_v1 \| server)}]}`；outcome 词表唯一事实源=`fixtures/journal-outcome-vocabulary.json`（WP-5 2026-11-17：""、success、failure、never_started、result_persisted、skipped_expired、refused_queue_full、unsupported_query_receipt、dropped_stopped、refused_connection_superseded、device_dry_run；设备明确报告的拒绝类是证据不是终态，服务端逐值留审计、不自动定性） |
| 904 JOURNAL_REPLAY 请求（云→端） | `…/journalRequest`（**新**） | `{type:904, request:"journal_replay"}`（Go 现产形态为基准） |
| 904 capture_scope_v1 请求（端→云，EX-15） | `capture-scope.schema.json#/definitions/captureScopeRequest`（**v1.3.0 新**，独立 schema 文件） | `{type:904, request:"capture_scope_v1", nonce(32 位小写 hex)}`；直达加密控制交换（§5.7.4），不入 control-payload oneOf |
| 904 capture_scope_v1 应答（云→端，EX-15） | `…/definitions/captureScopeReply`（**v1.3.0 新**） | `{type:904, request:"capture_scope_v1", nonce(回显), status, serverTime, leaseExpiresAt, scopes≤16}`；签名帧 socketType=2 直发（§5.7.4） |
| 指令下发（command） | `command-envelope.schema.json`（既有）+ 本节增量：**下发载荷单元携带 `epoch`（int ≥1）字段**（v1.2.0 冻结；载荷 additionalProperties:true 容纳，端侧 `InboundCommandGate` 拒旧水位的线缆输入；服务端 dispatch 时注入） |
| 结果回执（result/ack，socketType=3） | `exec-callback.schema.json`（既有） | 无变更（T3.2 已冻结）；`metaJson.dispatchId` 回填 commandId |

#### 5.7.3 消费一致性（三方）
- Go（产）：hello_ack/903/904-request 按本节产出（网关既有实现即基准）；dispatch 载荷注入 `epoch`。
- python（独立第三方，test/e2e）：活体帧按 schema 校验 + 全部正反例夹具过 `jsonschema`。
- Kotlin（收）：`EnvelopeCodec` 识别独立控制帧形态 → `FrameVerifier` 按 §5.2.4 顺序验 hello_ack（含 HMAC 与 `seq==resumeFromSeq==lastReceivedSeq+1`）→ 会话建立；901~904 按 §5.7.2 载荷 schema 校验。

#### 5.7.4 capture_scope_v1 直达加密控制交换（EX-15，v1.3.0 冻结）

904 载荷族除 journal 两变体（§5.7.2）外另有 `capture_scope_v1` 直达交换（D2 消息采集授权范围下发）。实现基准=Go `gateway/capture_scope.go`（`handleCaptureScopeFrame`，本节冻结时点 38~87 行）与端侧 `DeviceSessionLoop`（载荷分发入口对原始 JSON 的识别与消费）；**非指令、不入 inbox、不产生 replay 记录**（直达加密控制交换）。schema=`schema/capture-scope.schema.json`（独立文件；不并入 `control-payload.schema.json` oneOf——该文件与其 Go 镜像 `DecodeControlPayload` 均不收本变体，两 `request` 值域互斥由各 schema 分别冻结）。

- **请求（端→云）**：socketType=2 信封、encryptType=2（强制）、`meta.commandId` 空、list 恰 1 项 `{type:904, request:"capture_scope_v1", nonce}`。nonce=`^[a-f0-9]{32}$`；载荷 ≤512 字节、唯一 JSON（重复顶层键拒绝）、未知字段拒绝（`sqlite.ParseCaptureScopeRequest` 同判）。前置门：非 reliable 会话、当前在线会话、配对 owner 可信、请求保留运行时装配——任一不满足 → 帧错误拒绝（`capture scope request rejected`，关闭码 4400 `CloseFrameInvalid`）。
- **应答（云→端）**：经当前会话签名帧 socketType=2 直发（不走指令派发）：`[{type:904, request:"capture_scope_v1", nonce(回显), status, serverTime, leaseExpiresAt, scopes}]`。`status` ∈ `ok`|`disabled`|`unavailable`（ok=授权范围查询成功；disabled=采集功能关闭；unavailable=存储错误/授权校验失败，此时 scopes 恒空数组）；`leaseExpiresAt`=`serverTime+10000`ms（仅 ok），非 ok 时=`serverTime`；`scopes` ≤16 项，元素形状=`sqlite.CaptureScope`（grantId/profileId/profileHash/appVersion/title/roomType/scopeKind/allowVisibleSnapshots(恒 true)/allowSameTitleRooms(恒 true)/approvedAt/expiresAt，全部必含）。
- **端侧消费**（`DeviceSessionLoop`，bean 规范化**之前**按原始 JSON 识别）：任一顶层项 `request=="capture_scope_v1"` 即捕获 captureScopeGeneration；body 仅在「非重复确认帧 且 socketType=2 且 encryptType=2 且 meta.commandId 空 且单项」时接受，否则只记代次不带 body。

#### 5.7.5 可选的一次快照验收模式

管理员只能在 context 明确声明支持后选择 `single_snapshot_v1`。此时条目同时携带 `captureMode` 和布尔值 `budgetSpent`。布尔值只表示服务端是否已经接纳该授权唯一的新观察。连续模式省略两个字段，保留原报文。旧 App 会严格拒绝含新字段的范围响应，未知模式或字段不完整也关闭范围。

本机在通过独立校准、版本、事件和明确范围同意后，在首次取根前用持久元数据占用一次窗口快照。空结果、失败和不明状态均消耗该次机会。一次性发布凭证把冻结的授权 ID 和固定模式写入 101 的 `capture.grantId`、`capture.captureMode`。两字段成对出现，授权 ID 必须为 32 位小写十六进制。服务端仅将未标记观察匹配连续授权，将已标记观察匹配同 ID 的一次授权，再于入库的同一事务占额。标记是回执关联的一部分，不能独立证明实际本机读取、账号或目标身份。回调许可先持久占用，再最多尝试一次 HTTP。重连探针只读对账，入库回执只证明接纳。可见快照可能包含旧内容或多条入向，仍按同名的显示标题类限权。

## 6. 执行状态机

- **唯一权威边集 = `state-transitions.csv`**（种子 18 条 = T2.1 16 条 + E17/E18 ACK TTL 到期对账边【AUD-03 C-10】，表驱动；docs/02 §5.1：计划文档禁止复述边表防漂移，本文不复述）。终态判定与策略参数 = `state-policy.json`。
- 状态集：`created → queued → dispatched → acked → running → succeeded | failed | cancelled`，加 `execution_unknown`（非终态，必须被对账离出）。
- 终态：`succeeded / failed / cancelled`（无出边；再执行须新 commandId）。
- 非法迁移 = `409 ILLEGAL_TRANSITION`，迁移与 command_events/审计同事务（docs/06 借鉴①）。
- 不变量：① 每条边触发必须留痕（command_events）；② 结果/事件/审计/回调 outbox 同事务（docs/02 §5.1）；③ `transport_ack ≠ 执行许可`（E05 注）；④ 端侧执行门禁与去重持久化**先于**副作用（E09 guard）。

## 7. 夹具与测试向量（消费契约）

- 目录：`fixtures/`（正例，逐 schema ≥1）与 `fixtures/negative/`（**必须被拒绝**的反例）。清单与用途见 `fixtures/README.md`。
- **金标准向量**：`fixtures/hmac-vector.json`（TEST-ONLY 伪造 token；L1 Kotlin / L2 Go 实现须逐字节复算通过——含 inputString 原文与期望 hmac/digest；`negative[]` 为必败反例，篡改 seq 必须 HMAC 失配）。
- 消费契约：夹具文件名与字段**冻结**为测试数据接口；变更须提 AUD 并同步 L1/L2 单测。候选字段（§4.4 待冻结项）在 README 中显式标注，冻结前不得作为互通依据。
- 路径稳定：`protocol/schema/*.schema.json`、`protocol/state-transitions.csv`、`protocol/state-policy.json`、`protocol/fixtures/**`（单测以相对仓库根路径引用）。

## 8. 安全基线映射

| 基线 | 关联 | 本规格落点 |
|---|---|---|
| TLS 强制/系统校验/无明文默认 | SR-01/04/09, G9 | §3（{host} 用户显式配置，禁默认 ws:// 与裸 IP） |
| 无硬编码密钥 | SR-02, G2 | §4.1 encryptType=1 默认禁用；§5.2/5.3 每设备凭据与派生密钥 |
| 鉴权（无 token/错 HMAC/重放全拒） | SR-08, G8 | §5.2.3/5.2.4/5.2.5（4401/4402/4403/4404/4405） |
| 存储加密 | SR-05, G5 | §5.1.3 deviceToken 端侧 Keystore、服务端仅存 hash |
| 出网白名单/外链拒收 | SR-04/11, G11 | §4.2 type=218/233 fileUrl 白名单（默认拒） |
| 遥测零容忍 | SR-03, G3 | 本目录禁止出现第三方统计 SDK 字样（CI G3-lite 强制） |
| 涉密零入库 | 政策 P7, G13 | 上游密钥常量值不录入本目录（§4.1 注） |

## 9. 待确认清单（不阻塞 T2.2/T2.3 开工）

| # | 项 | 影响 | 兑现点 |
|---|---|---|---|
| Q1 | 指令正文/目标会话字段名（候选 receivedContent/targetRoom） | v1 兼容面载荷互通 | T3.2 apifox 冒烟 |
| Q2 | 错误码完整表（已知值见 §4.3） | 结果回执映射 | T3.2 |
| Q3 | hello_ack / 901~904 控制帧 schema 化 | v2 实现期校验 | ✅ 已关闭（T3.4，v1.2.0：§5.7 + `session-hello-ack.schema.json` + `control-payload.schema.json`） |
| Q4 | 231/232 我方语义（自动拒接 FR-51 vs 禁用） | FR-51 落位 | T3.1 |

## 10. 变更记录（下游车道消费点，字段级）

### 1.4.0（2026-11-13，W4Q9 版本头勘误——头部「八型」与内容九型不一致修正；W6-Q6 Low）

**背景**：W4Q6 已在 §4.2 表补 244（EXIT_GROUP）行并在段位注记与必填集同步更新（内容层面九型齐备、`TestSpecSection42RequiredInSync` 同步测试绿），但文档头部版本行仍写 1.3.0 且描述停留在「§4.2 补登记八型」，与正文形成自相矛盾（W6-Q6 独立复核 Low 项）。本版**纯登记勘误**：内容零变更，零行为变更，不新增/修改任何机器件与表行。

- **版本行更新**：1.3.0 → 1.4.0，头部描述如实改为「版本头勘误」；1.3.0 的原始描述保留于 1.3.0 变更记录条目。
- **段位注记措辞修正**：§4.2 表下段位注记原文「九型（v1.3.0 起八型，W4Q6 补 244）」存在版本归属歧义（读作「v1.3.0 已九型」与史实不符——v1.3.0 冻结时为八型，244 由 W4Q6 后补且未升版，正是本版要修的欠账）；改为「九型（v1.3.0 八型 + W4Q6 补 244 = 九型）」并标注 W4Q9 头部勘误。
- **勘误范围声明**：本版不改 §4.2 表行、必填集、schema/state 机器件、fixtures——244 的三面契约（catalog Required=groupName、prevalidate 表外透传、fixtures 锁测）在 W4Q6 已齐备，本版仅消除版本头与正文的不一致，使「头部所述版本内容 = 正文实际内容」成立。
- **一致性核验**：`TestSpecSection42RequiredInSync`（server/internal/admin）解析的必填集块与表行本版零改动，保持全绿；`TestCatalogExamplesFixtureInSync` 等既有同步测试不受影响。
- **关联**：W4Q9 迭代设计实现批（docs/17 T3.7~T3.10 定稿）四项均为服务端/管理面加法（admin REST + sqlite 迁移 v8~v11 + 本地域配置），不触线缆协议字段（spec §1 Out：admin API 不在本文范围），故本批 spec 变更仅本勘误条目。

### 1.3.0（2026-11-12，W2-1 协议车道登记补行 + EX-15 capture_scope_v1 冻结——P4 复核 C-8/EX-15 收口）

**背景**：P4 范围 90 行复核（P4-SCOPE90-VERDICTS，仓库外 deliverables/2026-11-12-zcode-full-system-execution）证实 §4.2 指令表止于 509 行，236/237/238/239/240/512/514/515 八型已入 openapi 注册表与 admin 目录（W-M5/W-M6 批）但无表行，契约散落 catalog/prevalidate/fixtures 三处；且 904 冻结面仅覆盖 journal 形态，capture_scope_v1（904 信封内服务→端子请求的直达交换）未入 schema。本版**纯登记**：内容以真实实现为准，零生产行为变更。

- **§4.2 补行八型**：236（DELETE_SINGLE_DIRECTIONAL_CONTACT）/237（WEWORK_CLEAN_CACHE）/238（SEND_BATCH_TEXT_MESSAGE）/239（CREATE_CUSTOMER_GROUP_LIVE_QRCODE）/240（ADD_GROUP_BOARD_WEBPAGE）插入 234 与 301 之间；512（GET_GROUP_MEMBER_INFO）/514（GET_LOG_SNIPPET）/515（GET_GROUP_NAME_INFO）插入 509 之后。各行为三面契约摘录：必填=catalog `Required`、消费面=IntentNormalizer、回执通道=执行器出口绑定（batch/structured/RAW_CONFIRM）。
- **§4.2 段位注记修正**：原文「上游已还原类型仅 11~509」段位自述过期；改为如实登记——八型入表；510/511/513 契约分布于 compat-openapi.yaml+catalog+fixtures（扩展段分布事实）；244（EXIT_GROUP）同族同批三面契约齐备但 P4 C-8 未列入八型，登记欠账留下一协议车道卡。
- **新增必填集机检块**：§4.2 表下新增八型必填集清单（与 catalog `Required` 逐字一致；八型均在 prevalidate 表外=透传），Go 断言 `TestSpecSection42RequiredInSync`（server/internal/admin）解析本块与 spec 表行防漂移。
- **§5.7.4 新增（EX-15）**：capture_scope_v1 直达加密控制交换冻结（请求/应答形状、信封级承载约束、状态与租约语义、端侧消费口径；实现基准=gateway/capture_scope.go + DeviceSessionLoop）。§5.7.2 表增两行索引。
- **新机器件**：`schema/capture-scope.schema.json`（request/reply 两变体，additionalProperties:false）；夹具正例 `fixtures/capture-scope.request.valid.json`、`fixtures/capture-scope.reply.valid.json`，反例 `fixtures/negative/capture-scope.request.bad-nonce.json`（值全部测试合成）。
- **消费面增量**：Go `sqlite` 新增夹具↔`ParseCaptureScopeRequest` 一致性测试；`wire` 反例扫描（TestNegativeFixturesRejected）登记 capture-scope 前缀；python e2e（test/e2e/run_cross_e2e.py）控制帧夹具清单纳入三件；Kotlin core:protocol 夹具清单（FixtureSuiteTest）同步登记（wire 形状由 jsonschema/Go 镜像校验，Kotlin 侧入清单不改校验面）。
- **一致性核验**：`TestCatalogExamplesFixtureInSync` 等既有同步测试不受影响（catalog/fixtures 零改动，保持全绿）。

### 1.2.0（2026-11-03，T3.4 控制帧 schema 冻结——修 W-M3R 暴露的三方不一致规格缺陷）

**背景**：W-M3R 真机回归（AUD-06）：Go 产出 hello_ack 为独立控制帧（无 `socketType`），Kotlin FrameVerifier 按信封 schema 拒收（4400 format）→ 会话关闭 → 后续补投帧 seq_gap 连锁 → 执行层未装配。Go 产/python 收/Kotlin 拒 = 三方不一致 → 规格缺陷（hello_ack/901~904 形态未冻结），本版修 spec 而非单侧迁就。

- **§5.7 新增**：控制帧与关键帧 schema 冻结总表。新机器件：`schema/session-hello-ack.schema.json`（hello_ack 独立控制帧，以 Go 实际产出字节为基准，基准夹具 `fixtures/session-hello-ack.go-actual.json`）、`schema/control-payload.schema.json`（901~904 载荷单元五种变体）。
- **承载形态判别冻结（§5.7.1）**：`type` 为字符串且携带 `meta` 对象 = 独立控制帧（hello/hello_ack），**不得**按信封 schema（socketType 必含）校验；901~904 = socketType=2 信封载荷单元。
- **§5.4.2 语义澄清（破坏性语义修正，消除三方歧义）**：重连 seq 起点按方向区分——设备→服务端重新从 1 起（hello seq 恒 1）；服务端→设备**跨连接自持久确认点连续**（`hello_ack.meta.seq = resumeFromSeq = lastReceivedSeq+1`；端侧接收计数器重连后以 lastReceivedSeq 预置）。原文"新连接 seq 重新从 1 起"仅适用设备→服务端方向；Go 实现与 e2e 断言（`ttl.hello_ack_resume`）即此语义。
- **指令下发载荷增量（§5.7.2）**：dispatch 载荷单元携带 `epoch`（int ≥1，服务端注入）；端侧拒旧（`InboundCommandGate`）的线缆输入。
- **夹具增量**：正例 `session-hello-ack.go-actual.json`、`control-payload.901-rotate/902-revoked/903-resync/904-replay/904-request.json`；反例 `negative/session-hello-ack.bad-frozen、session-hello-ack.envelope-wrapped、control-payload.901-bad-token、control-payload.903-extra-field、control-payload.904-empty.json`。
- **L1/L2 消费点**：L1 Kotlin 解码器须识别独立控制帧形态并按 §5.2.4 验 hello_ack（W-M4 T3.4 已落地）；L2 Go dispatch 载荷注入 epoch（已落地）；e2e 三方一致性断言扩展（已落地）。

### 1.1.0（2026-11-02，AUD-03 C-9/C-10 裁决修订）

**C-9 seq 纳入 HMAC 防篡改（破坏性字段级变更，v2 帧全线生效）**
- §5.2.2 HMAC 输入式由 `commandId|eventId|ts|nonce|payloadDigest` 改为 **`commandId|eventId|seq|ts|nonce|payloadDigest`**（seq 插在 eventId 之后）；docs/02 §5 原式同步改写。**v1 兼容帧无 HMAC，不受影响。**
- `schema/command-envelope.schema.json` `frameMeta.hmac` description 同步（仅描述文字，schema 形状不变：seq 本就必含，**无字段增删**，$id 版本不变）。
- `fixtures/hmac-vector.json` **全量再生成**：`hmacInputFormat` 更新；每向量新增 `seq` 字段、`inputString`/`hmac` 重算；新增 `negative[]`（`tamper_seq` 必败反例：篡改 seq → 重算 HMAC ≠ declaredHmac → 4401）。
- 正例夹具 `meta.hmac` 值全部更新（新输入式重算，帧字段不变）：`command-envelope.plain.json`、`command-envelope.encrypted.json`、`command-envelope.heartbeat.json`、`command-envelope.exec-result.json`、`session-hello.valid.json`。
- 行为语义：篡改 seq → 4401（HMAC 失配）；真实签名乱序/回退 seq → 4405+903（§5.4.2）；§5.2.4 校验顺序不变。
- **L1/L2 消费点**：逐帧 HMAC 计算与校验、hmac-vector 复算单测必须按新输入式实现/更新。

**C-10 ACK TTL 离出边（状态机增量，无破坏性）**
- `state-transitions.csv` 新增 **E17**（dispatched→execution_unknown，`ack_ttl_expired`：300s TTL 到期且无 transport_ack 持久证据）与 **E18**（acked→execution_unknown，`ack_ttl_expired`：TTL 后无 exec_start 持久证据）；均为**对账路径**——只登记 UNKNOWN 对账任务，**禁止以超时定性成败**（三原则①不变）。
- `state-policy.json`：`states.dispatched/acked` 增加 `on_ack_ttl_expired` 说明；`dispatch` 段新增 `ack_ttl_expiry` 策略块；version → 1.1.0。
- **L2 消费点**：scheduler TTL 扫描按 E17/E18 迁移并留痕，不得迁 succeeded/failed。

### 1.0.0（2026-11-02，T2.1 首版）
- docs/03 T2.1 / docs/02 §5 全量落地：v1 兼容信封 + v2 安全增量（配对/逐帧鉴权/加密/投递语义/状态机/夹具与金标准向量）。

## 附录 A：HMAC 工作示例（节选，全量见 fixtures/hmac-vector.json）

```
deviceToken(TEST) = <见 fixtures/hmac-vector.json，伪造值>
frame: fixtures/command-envelope.plain.json
  inputString = "c1d2e3f4-a5b6-4c7d-8e9f-0a1b2c3d4e5f|7d6e5f4a-3b2c-4d5e-8f9a-0b1c2d3e4f5a|413|1793613605000|5c1f9a7b3e2d4c6f8a0b2d4e6f8a0c2e|<payloadDigest>"
  hmac         = HMAC-SHA256(deviceToken, UTF-8(inputString))   ← 与夹具 meta.hmac 逐字节一致
（第 3 段 = seq，C-9 起纳入输入式）
```


### capture_receipt_v1: independent-review constraints (2026-11-12)

This section records current implementation constraints, not an original APK contract or live acceptance.

- The capture digest is SHA-256 of UTF-8 `incoming-text-snapshot-v1:` followed by the exact single decrypted item JSON bytes. Array brackets are excluded. Neither endpoint may re-marshal, sort keys or substitute a parsed/canonical representation.
- A server probe receipt requires the authenticated current pairing owner, current database owner and the observation's original grant owner (realm/incarnation/robot) to match. Clearing a retained body does not remove this ownership check. Unknown observations remain silent.
- The client checks receipt device and endpoint scope before any state mutation. `observed` requires a matching nonempty digest. A same-scope `revoked`/`expired` marker with no digest confirms only historical admission, not current body availability. Conflict is not a success.
- A durable PENDING record can mean a crash or failed local SENT update after the wire write. Unexpired PENDING and SENT records therefore qualify for bounded encrypted 904 metadata-only probes after hello_ack. They never authorize replay of the 101 body. Probe silence preserves uncertainty; expired records do not authorize recovery or late confirmation.
- The Android receipt journal retains metadata only. Local transport acceptance does not equal durable server admission. Test-only DDL checks do not constitute Android database migration or power-loss acceptance.
- The client and server ownership fixes are a paired candidate. Mixed-version deployment, upgrade and rollback compatibility still require explicit review and live acceptance; this document does not authorize deployment.

### Send postcondition limits after independent review (2026-11-12)

Arbitrary matching page text does not prove a new outgoing message, its recipient, or attachment delivery. Production 203 screen-only adapter injection is disabled. Its experimental action result remains UNKNOWN without trusted postcondition evidence. For 205/208/209/218, the current compatibility result is VERIFY_FAILED with an explicit unknown/no-retry reason, not a protocol-level execution_unknown state and not proof that no send occurred. Existing per-target processing is retained; no automatic resend is introduced. Reliable outgoing-message evidence and real acceptance remain release gates.


### Offline hardening delta after 5cd96d67

- The default 205/208/209/218 executors now reject in their first plan step when no trustworthy production send postcondition exists. Download, navigation, input and send have not started. This is a safety admission gate, not completed send functionality. There is no runtime bypass flag. Historical uncertain results remain uncertain; the admin preserves FAILED and prevents direct copy/resend for these non-dry-run failed send tasks. Existing dormant action tests do not certify production availability.
- Android journal schema v4 adds only nullable `last_probe_at`. A conditional UPDATE atomically reserves the fixed probe budget and time against device/endpoint, TTL and terminal state before the encrypted metadata probe is written. A refused or interrupted wire write does not refund the reservation. PENDING/SENT rows never authorize body replay.
- On v3 upgrade, already-attempted records begin a conservative cooldown at migration wall time, preserving their count/state. v1/v2 upgrades create the new table directly. Old APKs cannot simply open schema v4: any future rollback needs a reviewed matching backup and reconciliation of already-consumed work; no automatic restoration or replay is authorized.
- The 30-second cooldown is measured between persistent wall-clock reservations. Clock rollback is refused; forward clock jumps and delays between reservation and socket write mean this is not a hard monotonic wire-to-wire timing guarantee.
- SQLite's 512-row trim now retains newest receipt metadata instead of oldest; evicted metadata remains unknown and cannot be replayed. Server callback selection skips an already-cleaned observation without obtaining a send permit; other storage errors still stop processing.
- Offline host SQLite exercises exact production SQL, including migration rollback, separate-connection reservation and capacity. It does not replace Android SQLiteOpenHelper, real device reboot, or callback environment acceptance. No private-body retention or permission scope is broadened.

<!-- D-3 user-adjudicated 2026-11-14：229 行级 fileUrl 域门随后继批收编 checkFileURLDomains 到 messageList 行级（当前顶层域门 SR-11 在位） -->
