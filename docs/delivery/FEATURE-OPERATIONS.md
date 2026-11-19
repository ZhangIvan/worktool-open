# WorkTool 功能操作矩阵（用户入口 · 实际动作 · 持久结果 · 可观察失败状态）

2026-11-19 发布收尾轮建立。行状态唯一来源=`CAPABILITY-LEDGER.json`（98 行，含 91 底稿+7 并集行）；
本文件不复制状态，只回答四个操作性问题：**用户从哪里进、实际发生什么、什么被持久化、失败时用户能看到什么**。
覆盖对象=当前已接线（wired）生产面；未接线/待批准/排除项集中列 §7 缺口表，不以改名或"范围外"消除。
代码锚以 `文件:行` 或管理台页面控件原文为准（admin/index.html 冻结件，SHA 见 EVIDENCE-INDEX）。

## 1. 角色与三端入口总览

| 角色 | 端 | 入口 | 鉴权 |
|---|---|---|---|
| 管理员 | 管理台 Web | `GET /admin/`（server `-admin-ui <目录>` 外置静态目录 + `/api/v1/admin/*`） | Bearer admin token（`-issue-admin-token` 签发，仅存 hash） |
| 集成方 | OpenAPI REST | `POST /openapi/v1/robots/{robotId}/commands` 等 | Bearer robot token（scope=robot） |
| 设备主人 | Android App | cn.worktool.open 主界面（状态/指令/设置三页）+ 配对页 + 悬浮窗 | 配对凭据（Keystore 存储，轮换/撤销见 §4.1） |

## 2. 管理台操作矩阵（五区）

### 2.1 工作台（/admin/ 首页「工作台」）
| 操作 | 用户入口 | 实际动作 | 持久结果 | 可观察失败状态 |
|---|---|---|---|---|
| 总览巡检 | 工作台卡片（会话/待关注任务/设备会话概览） | GET /api/v1/admin/overview、GET devices、commands 过滤 | 无写（只读聚合） | 「尚未加载数据」/API 错误行内提示 |
| 核对回执 | 「核对回执」「查看轨迹」「详情」按钮 | GET /commands/{id}（事件边+回执状态） | 无写 | 「结果未知/需核对证据」任务态即入口 |
| 刷新核实 | 「刷新核对」 | 同上批量 | 无写 | 同上 |

### 2.2 设备区（「设备」）
| 操作 | 用户入口 | 实际动作 | 持久结果 | 可观察失败状态 |
|---|---|---|---|---|
| 添加设备（配对向导） | 「添加设备」→三步卡（准备手机/获取配对码/等待连接） | POST /api/v1/admin/pairing-codes；设备端 PairingActivity 输码→POST /api/v2/pair | pairing_codes 行（一次性，成功即作废）+devices 行+配对会话 | 「尚未收到设备连接」；配对码「有效期/使用次数」到期提示；设备端 toast（strings.xml 配对族） |
| 机器人登记与绑定 | 设备中心→「机器人登记与安全绑定」 | POST/GET /api/v1/admin/robots、POST/…/{robotId}/binding | robots 目录行+绑定关系（registry 模式归属门数据源） | 「未绑定」徽标；绑定冲突错误行 |
| 暂停/恢复任务接收 | 设备行「暂停接收任务/恢复接收任务」 | POST /api/v1/admin/devices/{id}/pause|resume | devices.status=paused/active+审计行 | paused 后新提交 409 DEVICE_PAUSED；派发侧 pause_skip_dispatch 审计（1h 去重） |
| 解绑/删除设备 | 「解绑」「删除」 | DELETE binding / device action | 关系/行删除+审计 | 拒绝条件行内错误（如有在途任务） |
| 运行时段配置 | 设置区设备域（见 2.5「设置」三态行） | PUT /api/v1/admin/settings/device/{id}/runtime-window | admin_settings KV+config_state desired+1；成功后尽力下发 307（config_notify_dispatched/failed/skipped 审计） | 三态徽标「待应用/设备未回报/收敛失败」；notify.error 字段（paused/robot 未绑定） |

### 2.3 任务区（「任务」）
| 操作 | 用户入口 | 实际动作 | 持久结果 | 可观察失败状态 |
|---|---|---|---|---|
| 创建任务 | 「创建任务」→选择目标设备→选择指令能力→配置内容→「干跑预检」→「确认并提交」 | POST /api/v1/admin/commands（四元组幂等键；L2 走审批） | commands 行（queued/awaiting_approval）+command_events+idempotency_keys | 「提交前预检」五格（设备连接/参数完整性/执行权限/目标核对/发送内容）；「待决议→查看审批页」 |
| 任务中心跟踪 | 任务列表筛选（全部/待确认/排队中/等待投递/结果未知/需核对证据/待审批/已完成/失败/已取消） | GET /api/v1/admin/commands | 无写 | 行状态本身=失败可观察面；「结果未知」进 904 对账 |
| 任务详情核对 | 「核对任务结果」「查看执行日志」 | GET /commands/{id}、GET /logs/executions | 无写 | 事件边缺失/执行日志空 |
| 队列管理 | 「去队列管理」→「清空该目标队列」「移到队首」「取消待执行」 | DELETE /api/v1/admin/queue[/{commandId}]、POST priority | 逐条 CancelQueuedWithReceipt 同事务（状态+事件+审计+墓碑+101018 回执） | 「需先确认」门槛提示；清空记录对账页（「读取清空记录对账」） |
| 审批 | 审批页「批准/拒绝」（决议令牌） | POST /api/v1/admin/approvals/{id}/decision | approvals 行决议+触发提交/取消 | 「待决议」；approver 令牌缺失即「保存决议令牌」提示 |
| 批量任务 | 批次页（草稿/行内编辑/提交所选行/取消批次） | POST/PUT/DELETE /api/v1/admin/batches* | batches+行状态（拒收/重复行合并留痕） | 「拒收」「重复行」「提交未受理行」计数徽标 |
| 定时任务 | cron 页（今日计划预览/创建即生效/编辑/启停） | /api/v1/admin/cron-jobs* | cron_jobs 行+触发审计 | 「未触发」「下次计划时间（预览）」；创建意图核对页 |

### 2.4 观测区（「观测」）
| 操作 | 用户入口 | 实际动作 | 持久结果 | 可观察失败状态 |
|---|---|---|---|---|
| 回调投递观测 | 「投递链路/事件出站/接收服务/投递详情」 | GET /api/v1/admin/callbacks/logs | outbox 行（pending/retry/终态） | 「最近错误」「尝试次数」「下次尝试」「确认结果后再决定是否重试」 |
| 消息观察（采集） | 「查看消息观察」「管理采集范围审批」 | GET /api/v1/admin/message-observations*、grants CRUD | d2_message_capture_observations/grants（撤销即抹 body） | 审批缺失/范围不符即列表空+审批页「读取条件与审批记录」 |
| 审计与执行日志 | 「对象/操作者/时间/动作」审计表+导出 | GET /logs/audit、GET /audit/export | audit_log 行（只增） | 时间范围空结果；导出空文件即如实 |
| 查询结果读取 | 任务详情「主动查看正文」「逐项群详情（508）」 | GET /commands/{id}/query-result[/{i}/body] | query retention 存储（保留策略见设置） | 「查询正文与投递（独立于执行状态）」——正文缺失=如实空 |

### 2.5 设置区（「设置」）
| 操作 | 用户入口 | 实际动作 | 持久结果 | 可观察失败状态 |
|---|---|---|---|---|
| 认证配置 | 「认证配置」访问凭证卡（创建/轮换/readonly） | /api/v1/admin/tokens*（rotate 等） | api_tokens 行（仅存 hash；签发一次显示） | 「未生成（签发后仅此一次显示）」「已到期」 |
| 访问策略/风险边界 | 「访问策略」「风险边界」（guard/白名单/分级） | PUT /settings/guard、/whitelist、GET /risk/{type} | admin_settings KV+config_state 三态 | 白名单未配置=L1 默认放行提示；L2 提示「L2」徽标 |
| 查询保留策略 | 「查询结果保留策略」 | GET/PUT /settings/query-retention | 保留模式持久 | 409 冲突（在途查询）行内提示 |
| 三态配置核对 | 设备域/本地域行「已生效/待应用/收敛失败/设备未回报」+「重启后已从持久化恢复」 | GET /settings；POST /settings/{domain}/reconcile | config_state desired/persisted/runtime | 「收敛失败」「设备未回报」徽标；pending/unreportable 原文 |
| 熔断 | 「保存熔断参数」「重新读取」 | PUT /settings/breaker、POST /breaker/reset | 进程内+审计 | SETTINGS_UNCERTAIN 503（配置持久化状态待核对） |

## 3. OpenAPI 集成方操作矩阵（REST 面，robot token）
| 操作 | 入口 | 实际动作 | 持久结果 | 可观察失败状态 |
|---|---|---|---|---|
| 提交指令 | POST /openapi/v1/robots/{id}/commands | 四元组幂等+风险分级+归属门→入队 | commands 行+事件 | 409 幂等冲突 101007/101014；DEVICE_PAUSED；归属门 OPENAPI_FORWARD_UNAVAILABLE |
| 查询结果 | GET …/commands/{commandId} | 读终态/中间态 | 无写 | 未终态即状态原文（不虚报成功） |
| 队列/历史/回调/群/日志族 | GET …/queue、/history/*、/callbacks、/groups、/logs | 只读投影 | 无写 | 404/参数错误原文 |
| 文件上行 | POST /fileUpload/upload、/robot/clientLog/upload（510） | 设备/robot 双鉴权落盘 | files/clientlog_uploads 行 | 101001 鉴权/限流/超限错误码 |
| 兼容面 | /wework/sendRawMessage 等（compat） | K 面适配 | 同提交语义 | compat 错误码族（同源映射） |

## 4. Android App 操作矩阵（设备主人）
### 4.1 一次性/低频
| 操作 | 入口 | 实际动作 | 持久结果 | 可观察失败状态 |
|---|---|---|---|---|
| 配对 | 管理台生成码→App 配对页输码 | POST /api/v2/pair→凭据入 Keystore | devices 行+本地凭据（不落明文） | 配对失败 toast；「服务端已撤销本设备凭据，请重新配对」（main_credential_revoked） |
| 无障碍/悬浮窗/通知权限 | 主界面「检查无障碍服务」+系统设置 | 权限申请；a11y 三态探测 | 系统权限态（App 只读） | 「无障碍服务尚未开启…」「开关已开启但服务尚未连接（MIUI 延迟）」两段提示 |
| 暂停/恢复（本机） | 主界面「暂停机器人/发起恢复/确认恢复/撤回恢复」 | 本机暂停门（在线指令只入队不执行） | 进程内+服务端可见状态 | 恢复两步确认 UI；暂停期指令经 onDeferred 入待执行队列 |
| 干跑开关 | 设置页「干跑」 | FR-54 端侧门：构建计划零副作用回执 | 回执 metaJson.deviceDryRun=true（DeviceSessionLoop） | 设置页原文「后台结果会标记为预览」；管理台任务行「干跑完成/仅模拟执行」 |
### 4.2 常驻
| 观察 | 入口 | 实际动作 | 持久结果 | 可观察失败状态 |
|---|---|---|---|---|
| 会话状态 | 状态页（在线/离线/未启动/启动中/握手中/重连中(n)） | v2 WS 会话+心跳+301 环境快照 | 会话行+config_state runtime 推进 | 「前台服务启动失败」「凭据缺失」「服务器地址不可用…不会自动重新配对」 |
| 指令列表 | 指令页（能力目录+「上次：」状态） | 目录来自服务端 catalog；上次执行状态=onExecResult | 进程内状态机 | 逐指令「上次」行内错误摘要 |
| 事件日志 | 「本进程最近事件（最多200条…非持久历史）」 | 进程内环形缓冲 | 无持久（如实标注） | 空列表=本进程无事件 |
| 悬浮窗 | 悬浮控制（暂停/恢复两钮） | FloatControlService | 同 4.1 暂停门 | 悬浮窗权限未授予即不显示（设置开关态） |

## 5. 指令能力矩阵（按族；行号=台账 CMD-*）
| 族 | 用户入口 | 实际动作（端侧） | 持久结果 | 可观察失败状态 | 行 |
|---|---|---|---|---|---|
| 会话控制 | 任务创建选 201/202/303/304/305/306 | 停止回首页/主循环开关/自检/清空端侧 deferred 队列/队列查询 | 终态回执+successList | VERIFY_FAILED/STEP_TIMEOUT 逐回执 | 201,202,303,304,305,306 |
| 消息发送 | 同上选 203-类（**203 现关闭**，见 §7） | UI 自动化（校准选择器族） | 回执+结构化推送 | NODE_NOT_FOUND/校准缺失诚实失败 | 204,224,226-230,238 |
| 联系人/群管理 | 同上 206/207/213/220/212/219/234/236/237/239/240/244 | 导航流+分批回执 | 同上 | L2 待审批；212/236 终验锚点缺失=VERIFY_FAILED（§7） | 各行 |
| 查询族 | 任务创建选 501-515 | 只读导航+socketType=2 结构化上行→query_result 回调/留存 | 查询结果留存+回调 outbox | 空结果/拒发（受限门 -enable-query-*） | 501-515 |
| 运维上报 | 509/510/513/514/301/302/283/102/235 | 本地采集/上传（脱敏 SR-06） | 服务端文件/日志/资源行 | 上传失败=任务失败态；303=自检回执 | 各行 |
| 设备配置 | 601（管理台设置区）/307（通知） | 601=三键+版本同 commit 落盘；307=全量重拉（§6） | config_state persisted（601 configAck）/runtime（301） | 「收敛失败/设备未回报」徽标；伪版本拒收审计 | 601,307 |

## 6. 307 配置更新：双路径分列（不得混称）
| 路径 | 前提 | 可验证内容 | 不可宣称 |
|---|---|---|---|
| A 未绑定设备认证只读拉取 | 仅设备已配对+凭据有效（**无需 robot 绑定**） | GET /api/v2/device-config 快照（desired+期望值）→端侧校验/原子落盘/读回→301 runtime 推进（下次会话建立时） | 不等于后台 persisted 确认；不等于收到过 307 通知 |
| B 真实 307 自动通知 | 设备**已绑定 robot** 且**未暂停**（notifyDeviceConfigUpdated：paused→config_notify_skipped；robot 未绑→跳过审计） | PUT 保存后 commands 表 307 行+config_notify_dispatched 审计→设备收 307→走路径 A 拉取 | 人工 601 reconcile 不等价 307 通知实证；local apply/readback 成功≠persisted/runtime 双确认（persisted 仍由 601 configAck 推进，契约不变） |

## 7. 必需功能缺口表（用户当前不能完成什么、为什么、缺什么）
| 功能 | 用户现状 | 阻断原因（不可改名消除） | 关闭条件 |
|---|---|---|---|
| 发送文本消息 203 | 入口存在（任务创建/REST）但执行关闭 | 用户裁决关闭（本轮维持）；端侧安全门 A2-SAFE/授权链 | 用户显式重开授权 |
| 转发/微盘推送/文件推送 205/208/209/218 | 无提交入口 | 未实现+待批准（台账 未实现/待批准） | 实现+批准+实机 |
| 通过全部好友请求 212 / 删除单向 236 | 入口存在，命令级成功不可达 | 终验缺已校准「清空页」锚点（fail-closed 两分支 Failure，不猜选择器） | 实机 dump 校准锚点 |
| 扫一扫 233 / 二维码入群 243 | 入口存在，守卫步整单失败 | require-bound-qr-evidence 绑定证据缺失 / FR-56 WeChat 规则包未交付 | 校准绑定证据 / FR-56 |
| 防骚扰 215-217、音视频 231/232、241/242 | 无入口 | 用户裁决排除集（上游无契约页，双侧皆无定义） | 新裁决+契约定义先行（见 SEVEN-CONTRACT-DECISIONS） |
| 持续消息采集 live | 管理台观察页可见存量；新采集校准未验 | chained DEC-2 live 校准+生产 profile 审批空 | G4-CALIBRATION 授权+真机 |
| 通知监听/附件采集 | 不存在 | 无契约面（NotificationListenerService 零实现）——非缺口收口而是新能力 | 新契约+权限裁决 |
| App/企微版本四键上报 | 设备列表「设备型号 未上报」等 | 四键消费方待用户定义（CAP-VERSION） | 用户定义+实机 |
| 冷启动/ANR 验收 | 结构性改动在树 | 需物理冷启动/真实 ANR（实机） | 实机批 |
| 受控恢复生产启用 | 恢复历史只读入口 | 设计门默认 OFF（Android 验收+显式访问授权） | 用户裁决+实机 |
| Linux 备份演练/真机升级链 | 备份/回滚方案在案 | 部署授权/B1 签名谱系未决 | 见 UPGRADE-ROLLBACK 与 SIGNING-B1 |

## 8. 失败状态观察汇总（速查）
- 任务态机（管理台/REST 同源）：queued→dispatched→acked→succeeded/failed；衍生 awaiting_approval、execution_unknown（结果未知→904 对账）、cancelled(101018)、过期 SKIPPED。
- 错误码族：101001 鉴权/101007 幂等冲突/101014 重复/101016-101017 网络·客户端/101018 取代/201xxx 业务（201113 二维码失效——端侧上游映射 ExecutorErrors.kt:59；server openapiCodeNames 止于 201109，扩展码并入 protocol 留 FR-34）。
- 审计事件族：config_notify_dispatched|failed|skipped、config_ack_rejected、pause_skip_dispatch、config_reconcile_failed、admin_settings_*。
- 三态徽标：已生效（desired=persisted=runtime）/待应用（desired>persisted）/设备未回报（unreportable）/收敛失败/重启后已从持久化恢复。
- App 状态串：见 strings.xml（main_status_*、main_start_*、配对族、a11y 三态、credential_revoked）。

## 9. 维护纪律
新增能力须同时补：本矩阵行（入口/动作/持久结果/失败态）+台账行+spec §4.2；删除入口不等于删除能力行——缺口按 §7 登记。
