# admin-next 浏览器端到端（E2E）

用无头 Chromium 打开 **admin-next 的生产构建**（由生产服务端二进制经 `-admin-ui` 伺服），走真实用户路径：
登录门 → 总览 → 设备台账 → 提交指令（手机上的**产品版 App** 真实执行并回执）→ 审批闸（管理令牌只读、
审批令牌决议）→ 详情抽屉的 E15 人工裁决 → 全部路由渲染 → 无非预期失败请求、无占位符文案。

admin-next 没有任何单元测试，`tsc` 与 `vite build` 全绿也发现不了下面这些（全部由本 E2E 首次暴露，
2026-11-26）：页面因 CSP 整体空白、提交指令必 400、详情抽屉字段全「—」且 E15 面板不可达、错误令牌可登录、
已决议表数据源错误、队列/采集页请求缺 `target`。

本脚本覆盖的是**主链路**；队列、回调、定时任务、批次、日志导出、治理设置等二级页面的操作按钮它只「访问 +
渲染」，从未点过——那些动作用下面的 `admin-actions-e2e.mjs` 验收（2026-11-27 起）。

## 运行

前置：一台可达的服务端（生产二进制、TLS 或回环明文）、其管理令牌与审批令牌、一台**在线且未处于暂停态**的
产品版设备。脚本里的路由、接口路径、响应字段全部在运行时从 admin-next 源码与真实响应中读取，不手写。

```bash
# 1) 无头浏览器（只需做一次；缺系统库时 ldd 看缺哪个，apt-get download + dpkg -x 到本地再用 LD_LIBRARY_PATH）
npm install playwright@1.49.1 && npx playwright install chromium-headless-shell

# 1b) 设备侧指令下发/查询辅助:device_commands.py(接口路径与字段名同样运行时推导);沙箱里起生产二进制可用 sandbox-server.sh

# 2) 设备前置：确保在线且可执行（掉线则重启 App；处于暂停态则走产品的两步恢复），打印设备号
WT_ADB=<adb 命令(可含参数)> E2E_DIR=<工作目录> WT_AT=<admin token> python3 device-prelude.py   # 依赖同目录 device_commands.py

# 3) 跑 E2E（在装了 playwright 的目录执行 admin-e2e.mjs）
WT_SRC=<repo>/admin-next/src WT_OUT=<证据目录> \
WT_AT=<admin token> WT_APT=<approver token> WT_DEV=<deviceId> \
node admin-e2e.mjs
```

脚本内所有等待都用 Node 侧轮询 + `page.evaluate`。**不要用 `page.waitForFunction`**：管理台页面的 CSP
禁止 `unsafe-eval`，它会立即以 `Refused to evaluate a string as JavaScript` 报错——如果外层 `.catch` 吞掉了，
测试就会在错误的时刻继续往下走（曾因此出现一批「偶发」失败）。

## 断言分组

A 登录门（未登录进入登录门、错误令牌被拒且不持久化、有明确错误提示）；B 总览（舰队在线数反映真实设备）；
C 设备台账；D 提交（dry-run 默认勾选；取消后提交 513 → 真机执行 → succeeded → 台账显示成功）；
E/F 审批闸（未登记类型被拦下；仅管理令牌时只读；持审批令牌决议后条目离开待决表并进入已决议表）；
G 详情抽屉（E15 面板出现、字段显示真实值、界面裁决落 failed）；H 全部路由渲染、未知路由有明确提示、
采集面未启用时有说明；I 无未捕获异常、无非预期失败请求、控制台无脚本错误、无占位符文案、CSP 不含
`unsafe-eval`/通配/外联。

截图与结果 JSON 写到 `WT_OUT`（默认 `local-private/evidence/<日期>/ephemeral/`）。

## 与真实生产的差异（如实登记）

测试机的系统信任库里**临时**装入了一张一次性 CA（产品版只信系统 CA；测试后已卸载并核对恢复），服务端地址
用 `localhost`（经 adb 反向端口），服务端是沙箱里以生产默认旗标启动的生产二进制，而不是正式主机。

## 二级页面真点击 E2E（admin-actions-e2e.mjs，不依赖真机）

```bash
# 前置：admin-next/dist 已构建（npm run build）；一个目录里装了 playwright（同上第 1 步）；
#       服务端二进制从当前 HEAD 构建（见 scripts/release/build-release.sh 的 go build 配方）。
#       浏览器需要 PLAYWRIGHT_BROWSERS_PATH / LD_LIBRARY_PATH（缺的系统库）/ TMPDIR 指向有空间的盘。
bash run-admin-actions-e2e.sh <repo> <server-bin> <pw-dir> <tmpfs 工作目录> <证据目录>
```

脚本自己起回环回调接收器，经**公开配对接口**（`POST /api/v2/pair`，用界面签发的配对码）建立一台永不上线的设备，
于是设备台账有行、各页拿得到设备作用域；排队指令、批次、robot 令牌等前置数据经接口造。随后每个动作都在
界面上**真点**，再经接口读回证明服务端侧生效：设备（配对码有效期 / 暂停 / 恢复 / 解绑）、队列（行 / 插队 /
移除 / 清空 / 清队记录）、回调（新增 / 探测 / 更新 / 删除 / 探测失败路径）、定时任务（预览 / 创建 / 停用 /
启用 / 删除）、批次（提交 / 取消）、日志（边沿与迁移列 / 审计操作者列 / 带鉴权导出 jsonl 与 csv）、治理设置
（guard 往返并恢复 / 令牌轮换当场显示新令牌 / 熔断复位）、审批闸（待决表显示在批的指令 → **驳回**）、
**管理台直提型 102/301/302/305/306/307**（2026-11-28 补目录：发送面板真选中 → 预填=目录 example → 填参 → 取消 dry-run
→ 真点提交 → 服务端读回 queued/L0/载荷一致；305 为刻意未登记的 L2 → 202 待审批、不产生指令、审批页**驳回**；
305 缺 originalContent 在提交时被服务端 400 拒绝）、详情抽屉
（真实边沿名）、采集页（未启用 = 只读提示）。

不覆盖：L2 只驳回、绝不批准。采集**启用态**与通讯加密开关见下面两段（2026-11-28 补）。

等待一律用 Node 侧轮询 + `page.evaluate`（同样不要用 `page.waitForFunction`）。toast 会停留 4 秒多，脚本在每次
动作前给已有 toast 打标，只认动作之后新出现的那一条。结果 JSON、截图、导出样本与服务端日志写在证据目录；
变异验证的做法与结果见 `docs/delivery/R15-RELEASE-GATE-E2E.md` §11。

### N 段：通讯加密开关（admin-actions-e2e.mjs，2026-11-28）

它是什么：设置页「通讯加密(FR-43)」的 开启/关闭 = `PUT /settings/encryption {enabled}` → 持久化 `admin_settings`
的 `comm_encryption_enabled` + 审计 `admin_settings_encryption`（detail `encryption_required=1|0`），`GET /settings`
投影为 `encryption.{enabled,enforced}`。语义（`gateway/encryption_policy.go enforceEncryption`，逐 hello 与逐业务帧
读库）：开启后不声明 v2 AES-GCM 能力（`encryptTypeMax<2`）的会话在 hello 即被拒，业务帧必须 `encryptType=2`，否则
以 4400「encryption policy unavailable or unmet」关闭；关闭只保留能力协商；**不影响回调投递**（HTTP+HMAC/TLS，另一条路）。

验法：N0–N6 共 10 例。服务端读回（`GET /settings` + 审计）之外，脚本用 node:crypto 按 spec §5.2.2/§5.4.1 造帧
（与 `test/e2e/run_cross_e2e.py` 同式），**在同一个浏览器页面里**开真实 v2 WebSocket 会话（配对用真实 ed25519/x25519
公钥）：开关关 → `encryptTypeMax=0` 的 hello 得 `hello_ack`；真点「开启」→ 同样的 hello 被 4400 拒；`encryptTypeMax=2`
的会话 `hello_ack` 正常、随后一帧 HMAC 有效的明文业务帧被 4400 拒；真点「关闭」（确认弹窗）→ 读回 false、审计
`=0`，无能力会话再次被接受。原值是关，跑完仍是关。WebSocket 跑在页面里而不是 Node：服务端 `closeWith` 只写关闭帧、
靠对端断开（Android/OkHttp 会断），Node 自带的 WebSocket 要等服务端断 TCP 才派发 `close`，拿不到关闭码。

### F 段：SR-11 外链资源域名白名单（admin-actions-e2e.mjs，2026-11-29，R15-FILE-DOMAIN）

它是什么：设置页「外链资源域名白名单(SR-11)」块 = `GET/PUT /settings/file-domains`（`file_domains.go`）。PUT 为**整体替换**
（幂等；缺席的删、新增的以 `admin` 登记；相同不写），有变更落审计 `file_domain_allowlist`；非法域名 400
`INVALID_FILE_DOMAIN` 且零写入。调度器对含 `fileUrl` 的指令按此表放行/拒收（`guard.go checkFileURLDomains`，
默认零域全拒）——此前这张表没有任何管理面，生产上带 `fileUrl` 的指令全拒且无法放行。

验法：F0–F5 共 8 例，全部真点 + 服务端读回。填两行（含大写与首尾空白，界面 trim/小写）→ 真点「保存白名单」→
`GET` 读回恰两域名（排序、`addedBy=admin`、`addedAtMs>0`）且界面表格 2 行；审计一行（subject=`domains`，detail
`added` 两域名、`by=admin-token:…`）；删一行再保存（确认弹窗）→ 读回 1 行、审计 `removed=[被删]`；填
`https://bad.example.com/x.pdf` → 界面标出第 2 行原因并禁用保存、服务端列表不变；绕过界面直接 PUT → 服务端 400
`INVALID_FILE_DOMAIN`、列表不变、无新审计；经接口提交带已登记域 `fileUrl` 的 218 → 201 queued；清空（确认弹窗）→
读回 `[]`、界面回空态，再提交同域 → 403 `FILE_DOMAIN_NOT_ALLOWED`。白名单跑完为空（还原）。首跑 93/94 的那一例
（F1）是断言紧跟服务端读回就数界面表格行数的竞态，已改为等表格重绘；同日第二轮还抓到既有 Q1b 的作用域解析竞态
（队列页「清空队列」在作用域到达前是 disabled），同样改为等待——两轮连跑 94/94。

### 采集启用态：admin-capture-e2e.mjs（2026-11-28）

```bash
bash run-admin-capture-e2e.sh <repo> <server-bin> <pw-dir> <tmpfs 工作目录> <证据目录> [port] [cb-port] [mode]
```

单独起一个带旗标的服务端实例：`mode=capture`（默认）= `-enable-query-retention -enable-message-observations
-message-observation-policy incoming-text-snapshot-24h-v1 -enable-robot-registry -enable-combined-d2-registry`
（建授权要求设备有「当前可信归属」= 机器人绑定，再加已登记的 type-11 接收器；D2 与注册表同开必须显式
`-enable-combined-d2-registry`，即 X11 组合态——这是与管理台 86 例所用的生产默认态不同的运行时，所以分开跑）；
`mode=disabled` = 只开 `-enable-query-retention`（三个采集接口都 200 的「未启用」态）。

前置按服务端的强制顺序经接口造，每一道拒绝都读回：配对设备 → 上下文 409（无机器人归属）→ 登记并绑定机器人 →
仍 409（无 type-11 接收器）→ 把 type-11 回调绑到脚本自带的回环接收器 → 上下文 200（expectedOwner / expectedCallback
/ maxValidUntil / supportedCaptureModes）。随后在界面：模板逐键等于该上下文（含服务端 advertised 的
`captureMode=single_snapshot_v1`）、策略徽记 `approval_required` → 填 approvalRef / profileId / profileHash / appVersion /
roomType / title / 有效期（2h）→ 真点「创建授权」→ `GET /grants` 读回（grantId、字段=填写值、revoked=false、
captureMode、budgetSpent=false）、`policyState=ready`、审计 `message_observation_grant{approve-visible-snapshot,…}`；
负例：同范围重提（409）、占位串未替换（409）、多出未知字段（400），界面都显示服务端原因且授权数不变；
填 grantId 真点「撤销授权」（确认弹窗）→ revoked=true、`policyState` 回 `approval_required`、撤销审计。结果 30/30
（`mode=disabled` 5/5）。不覆盖：设备真正上报一条观测（需真机，见 `capture-acceptance` 的 11-28 真机记录）。

这一轮修掉的界面缺陷（都在 `admin-next/src/views/Capture.tsx` / `state/live.ts`）：①授权上下文等三个轮询不随设备作用域
重启——首轮只拿到 null，模板要等满 30s 周期才出现，期间「创建授权」灰掉且 tooltip 把原因说成「缺归属/接收器」；
②策略状态只埋在观测 JSON 里，且创建/撤销后只刷 grants 不刷 obs；③「未启用」只认 grants 的 503，留存开、采集旗标关
的态下各接口全 200，按钮只是灰掉、提示不出现；④创建响应被丢弃，操作者只能去列表 JSON 里找 grantId；模板缺
captureMode。变异抽查（每处必红）：服务端去掉授权审计 → 仅 G5 红；服务端 `policyState` 永不 ready → G4/G6 红；
前端去掉授权后的观测重读 → G6a 红（重读晚 4.3s = 下一个 8s 轮询）；服务端 `enforceEncryption` 不再生效 → 仅 N3/N4 红；
前端把「开启」接成关 → N2/N3/N4 红。

## 契约缺口车道 E2E（2026-12-03，同一容器工具链）

`infra/53-toolchain/admin-container.sh e2e <name>` 在 .53 的 playwright 镜像里跑同一套 `run-admin-actions-e2e.sh`，
用环境变量 `WT_E2E_SCRIPT` 选择脚本；每条车道一份脚本、一份结果文件，互不覆盖：

| 脚本 | 覆盖 | 结果文件 |
|---|---|---|
| `admin-actions-e2e.mjs` | 主链路回归（设备/队列/回调/定时/设置/采集/文件域名） | `e2e-admin-actions.json` |
| `admin-actions-e2e-settings.mjs` | 白名单、事件回调开关、熔断参数、查询留存（含 `-enable-query-retention` 第二实例与 409 冲突）、三域 reconcile | `e2e-admin-actions-settings.json` |
| `admin-actions-e2e-devices.mjs` | 机器人注册表（默认旗标 409 如实态；开启态见 RB 段）、运行时段保存/读回/601 下发/幂等重放 | `e2e-admin-actions-devices.json` |
| `admin-actions-e2e-commands.mjs` | 实时风险级、单值/多项留存读回（默认旗标 503 如实态）、观测正文入口 | `e2e-admin-actions-commands.json` |
| `admin-actions-e2e-batches.mjs` | 建批→详情→行编辑/删除（真实 409 乐观锁）、cron 编辑/对账 | `e2e-admin-actions-batches.json` |

一条命令全跑：`for s in "" settings devices commands batches; do WT_E2E_SCRIPT=admin-actions-e2e${s:+-$s}.mjs bash infra/53-toolchain/admin-container.sh e2e ${s:-regress}; done`。
