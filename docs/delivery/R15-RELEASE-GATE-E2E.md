# R15 发布门评审与生产等效 E2E（2026-11-26）

> 目标：回答「三端（服务端 / 管理台 / 客户端 App）距离生产发布还差多少」，并以**生产形态的工件**做端到端
> 验收。方法：按仓库自己的 CI 定义逐项在本地复跑；对三端做占位符排查；用生产工件做 E2E。所有结论带证据，
> 没跑完或没覆盖的明确写出。

## 1. 结论

> **2026-11-26 续（§7、§8）后的最新结论**：协议分支覆盖率门禁已消红（73.6% → **82.1%**），Android 端风险分级已按服务端
> 对齐，CI 的全部 job 在「与 CI 等价的浅克隆」上复核通过。下表已按最新状态更新；§2~§6 是当天早些时候首轮评审的
> 原始记录，保留不改，被后续结论取代之处在 §7 注明。

| 端 | 现在能不能发 | 还差什么 |
|----|--------------|----------|
| 服务端 | **可以发**：代码 + 部署包都已就绪并自测（候选件见 §7.3、§8.2） | 上线只差资源：**一台云主机 + 一个域名**。拿到后我来部署并做真机验收（§8.2） |
| 管理台 admin-next | **代码可以**（浏览器 E2E 37/37）；但**此前在生产上是打不开的**（见 §3.2） | 随服务端部署包一起发布（管理台前端在包里）。按 11-20 的裁决（管理端推翻重做、新功能只进 admin-next），**部署包只带 admin-next**；旧版单文件留在仓库作对照，不再随包分发 |
| 客户端 App（产品版） | **候选包已用正式密钥签出**（v2+v3，证书指纹与入库指纹一致，§8.1） | 发布前只剩两件只有你能做的事：①把密钥**离线备份并登记**（丢了，已装用户就无法升级安装）；②把四个签名 secret 填进 GitHub Actions（一条命令，§8.1）。版本域：发布说明声明「企微 5.0.13（84802）实测」；503 的页面导航对未校准版本直接不出结果，更高版本 App 会标红提示（是提示，不是拦截） |

修CI 之前 HEAD 上有 **5 处确定性失败**（都不是偶发），本次全部修复并验证：服务端 2 处、Android 2 处、仓库级
门禁 1 处；另有 1 处（协议覆盖率）是真实的测试欠账，未修。此外 E2E 新发现并修复 **7 个缺陷**（服务端 2、
管理台 5），其中 3 个属发布级（§3）。

## 2. 按 CI 定义复跑（2026-11-26，本地沙箱）

### 2.1 服务端（`.github/workflows/server.yml`：`go mod verify` / `go vet` / `go test -race ./...`）

21 个包全部通过（`-race`，与 CI 同命令）。分组计数：13 个小包 553 例；scheduler+admin 812 例；api+wire 与
gateway 983 + 584 例；store/sqlite 531 例。gateway 连跑 3 次 0 失败。

修复前（HEAD b5a6765）的确定性失败：
- `internal/gateway` 7 例 `race detected`——栈帧全在测试夹具：`testLogger` 在测试收尾后仍转发服务端日志到
  `t.Logf`；测试直接给 `hub.Now` 赋值，与读循环竞争。修：日志器收尾后丢弃且互斥；Hub 时钟改 `Now()/SetNow()`
  （生产装配后从不替换，行为等价）。akjkkvomit 5462836。
- `internal/store/sqlite` 一子用例必败：子测试名直接用整条 SQL，`t.TempDir()` 以测试名作目录名超过文件系统
  255 字节上限。此前被记为「Linux 下不稳定」，实为确定性缺陷。同上提交。

### 2.2 Android（`.github/workflows/android.yml`：`assembleDebug test` + 协议分支覆盖率 + `assembleRelease`）

- `gradle assembleDebug test`：**BUILD SUCCESSFUL**，5071 次用例执行、0 失败、55 跳过（app 三个变体 +
  core/protocol、protocol-android、task-engine、feature/executor；core/accessibility 的结果为更早的同日通过记录，
  本轮 UP-TO-DATE 未重跑）。
- `gradle :app:assembleRelease`（含 `lintVitalRelease`）：**BUILD SUCCESSFUL**。产物
  `app-release-unsigned.apk`，2,229,247 字节，sha256 `91d8cb49…`；包名 `cn.worktool.open`、versionName 0.1.0、
  minSdk 26 / targetSdk 34；`apksigner verify` = DOES NOT VERIFY（确实未签名）；包内不含任何 lab 专属内容
  （`ca_lab.crt`、`LabPairingActivity`、`LabApp`、`NodeTreeDebugActivity` 均为 0）。
- **协议分支覆盖率门禁：FAIL——73.6% < 80%**（指令覆盖 86.7%、行 91.6%）。还差至少 245 个分支；集中在
  `ProtocolClient$V2Session`（222 个未覆盖）、`OrdinarySendAuthorityV1`（78 未覆盖 / 2 覆盖）、
  `RecoveryPairingClient`（48 未覆盖 / 0 覆盖）。**未修**：这是真实的测试欠账，不应该动阈值。

修复前的确定性失败：
- `:app` 产品变体 `StopHomeActiveWindowTest` / `StopHomeSharedPauseTest` 9 例回归（11-25 改 201 引入，当时只跑了
  lab 变体与 feature 模块）。修：到家证据按是否有 5.0.13 校准 ID 分两级；守卫复测只容忍「暂无前台窗口」，
  外来应用在前台立即停（保留既有契约「lost ownership is held, not retried」）。akjkkvomit f667cc9。
- `core:protocol-android`：JUnit3 夹具类被 Gradle 当成真测试执行，必然失败。加 `@Ignore`。akjkkvomit e3a91e3。

### 2.3 仓库级门禁（`.github/workflows/ci.yml`）与旧版管理台

- G1 必备文件、G3 专有 SDK/厂商域名、G13 涉密路径零入库：通过。
- G12 产品零 hook：`test_g12_markers.py` 通过；`check_g12_markers.py` 对入库内容通过，本地因未入库草稿
  `server/.zcode/workflow-drafts/*.dwf.ts` 报 3 处标记（xposed / DexClassLoader / 厂商名）——该目录从未入库，
  CI 检出里不存在；已随下一条加入 `.gitignore`，防止 `git add -A` 带进公开仓。
- **G2 已知硬编码密钥门禁：修复前在 HEAD 上恒红**——命中的 8 个入库文件全是测试向量与金标准夹具里的假哈希。
  改为只扫随产物发布的源码；按 CI 的递归语义在入库文件上模拟，538 个非测试源码文件 0 命中，人为植入一处
  命中门禁仍触发。akjkkvomit 4174b8a。`.zcode/`、`.mimosa/` 加入 `.gitignore`（本地草稿含工具厂商名与
  hook 字样，此前未被忽略）。
- 旧版管理台 `admin/index.html` 回归：25 个套件全部通过。
- **admin-next 此前没有任何 CI**：已补 `npm ci` + `typecheck` + 生产构建。

## 3. E2E 发现并修复的缺陷

### 3.1 服务端

| 缺陷 | 现象 | 证据 | 修复 |
|------|------|------|------|
| 越界类型的执行回执被丢弃 | 未登记类型（手误的 999）经两阶段审批下发后，设备如实回 `COMMAND_UNSUPPORTED`，但帧内 `type=999` 不在 `wire.IsExecResult` 范围内，被当「未消费载荷」丢弃 → 指令 `execution_unknown`，L2 还会冻结该风险级的后续提交 | 产品版真机 + 生产二进制；`TestV2OutOfRangeTypeResultIsConsumed`（含「类型不符不得消费」反例） | akjkkvomits bfc5b57；修后同一 999 在真机上走完 提交→待审批→管理令牌被拒(403)→审批令牌通过→设备 `failed ec=101002`，五条边齐全 |
| **管理台 CSP 拒绝加载 admin-next** | CSP `script-src 'unsafe-inline'` 没有 `'self'`，浏览器拒绝加载 admin-next 的外链 JS/CSS → **用服务端伺服 admin-next 时页面整体空白**（构建、类型检查都是绿的；旧版单文件是内联的所以从未暴露） | 无头浏览器控制台 `Refused to load the script … violates CSP`；`TestAdminUIBundleIsLoadableUnderCSP`、`TestAdminNextDistReferencesOnlySameOrigin` | akjkkvomit f7de4ed：`'unsafe-inline' 'self'`，外联仍全禁 |

### 3.2 管理台 admin-next（发布级 3 个）

| 缺陷 | 严重度 | 修复（akjkkvomit aa2cc04） |
|------|--------|------|
| **提交任何带示例的指令必 400**：服务端目录的 `example` 是 JSON 文本，界面又 `JSON.stringify` 一层，提交体 `params` 成了字符串 | 发布级 | 归一化示例 + 提交前必须是 JSON 对象。修后界面提交 513 → 真机执行 → 成功 → 台账显示 |
| **详情抽屉目标/创建/终态/类型全显示「—」，E15 人工裁决面板永不出现**：`getCommandDetail` 把嵌套响应当扁平对象返回 | 发布级（11-24 提交的 E15 界面实际不可用） | 请求层拍平。修后面板出现、字段真实、界面裁决落 failed |
| 错误令牌也能离开登录门并被写入 localStorage | 应修 | 先核验后落盘 |
| 「决议历史」表数据源不带状态，服务端默认返回待决列表，已决议表永远只重复待决项 | 应修 | approved ∪ rejected ∪ consumed |
| 队列页 `/queue/clears`、采集页两个接口缺服务端必填的 `?target=`，每次进页面都 400 | 应修 | `useTarget()`；采集面未启用时给出明确说明 |

### 3.3 客户端 App（产品版首次上真机）

产品版此前从未在任何设备上运行过（发布准备文档 B10）。本次：release 包用一次性密钥签名后装入 D1，
按产品引导走完 无障碍 → 电池优化豁免 → MIUI 自启动 → 服务端地址（三层探针：TCP / TLS 握手 / healthz 全通）
→ 6 位配对码 → 配对成功 → 两步恢复。执行结果（生产二进制，生产默认旗标）：

| 指令 | 结果 | 说明 |
|------|------|------|
| 102 / 513 / 505 / 506 / 201 / 501 / 502 | **succeeded**，E05/E09/E10 | 真实执行回执；界面「上次：成功」同步 |
| 303 | failed 101020 | 产品默认关闭设备日志开关（R12 修复的预期行为） |
| 283 | failed 101005 | 默认 fail-closed 门控生效（未达标，挂起） |
| 223 | failed 101001 / 201010 | 缺 `objectName` 时被参数校验拒绝；参数正确那次因当时企微不在前台而 201010（测试手段造成，见 §4 说明） |
| 999（未登记） | 两阶段审批后 failed 101002 | 管理令牌决议 403、审批令牌 200；§3.1 修复后闭环 |

## 4. 管理台浏览器 E2E

`test/e2e/admin-next/admin-e2e.mjs`（说明见同目录 README）：**37/37 通过**。覆盖登录门、总览、设备台账、
提交→真机执行→台账、审批闸（只读 / 决议）、详情抽屉 E15 裁决、全部 11 条路由、未知路由、无非预期失败
请求、无脚本错误、无占位符文案、CSP 不含 `unsafe-eval`/通配/外联。结果 JSON 与截图在
`local-private/evidence/2026-11-25/ephemeral/`。

**两条测试侧的教训**（都曾造成「偶发失败」的假象，已在脚本与 README 里固化）：对产品版 App 做 E2E 不能用
`uiautomator dump`——它会临时接管无障碍连接，产品 App 检测到连接丢失后把主界面拉回前台提醒用户，随后指令
就会以「企微不在前台」如实失败；只能用 `dumpsys` 判断前台、用坐标点击。页面的 CSP 禁止 `unsafe-eval`，
Playwright 的 `waitForFunction` 会被它拦下并立即报错。

**与真实生产不等价的地方**：测试机系统信任库里临时装入了一张一次性 CA（产品版只信系统 CA），地址用
`localhost` 经 adb 反向端口，服务端是沙箱里以生产默认旗标启动的生产二进制而非正式主机，App 用一次性密钥
签名。因此「正式 CA 签发的证书」「真实网络路径」「正式签名后的安装升级」三项未被覆盖。

**清理**：测试机的一次性 CA 挂载已卸载（系统证书数回到 129、无残留挂载）、输入法恢复、无障碍绑定还原、
产品包卸载、反向端口撤销；沙箱内的令牌/证书/密钥/数据库已删除。

## 5. 发布阻断清单（对照 WAVE3-R6-RELEASE-PREP §3.4）

| # | 项目 | 状态 | 说明 |
|---|------|------|------|
| B1 | 正式签名材料 | **候选包已签名**（§8.1） | 密钥早已存在（11-02 生成，此前误记为「需要用户提供」）。剩：离线备份登记、GitHub Actions 四个 secret |
| B2 | 生产 TLS 证书 | **方案已定**（§8.2） | 公信证书（ACME 自动续期），由服务端自己终结 TLS；需要真实主机 + 域名才能签发 |
| B3 | 生产环境身份 | **等资源**（§8.2） | 建议香港/新加坡地域最小云主机（免备案）；.53、.4 均为共享测试机，不当正式环境 |
| B4 | feature flags 冻结 | **已冻结** | `infra/prod/server.env.example` 即清单：实验旗标全关，外网回调默认不放行、按需显式打开 |
| B5 | 诊断/lab 代码归位 | 已闭合（11-14） | 入口按钮产品变体恒隐藏；release 包零 lab 泄漏 |
| B6 | minify/shrink 未启用 | 登记 | — |
| B7 | 设备 / 企微版本域 | **可发布（带声明）** | 支持矩阵写进发布说明：Android 12 实测、企微 5.0.13（84802）实测。现状三件事要分清：①503 的页面导航只认这个确切版本，其它版本直接不出结果（fail-closed）；②其余指令的界面选择器按 5.0.13 校准；③兼容检测对高于 5.0.13 只是标红**提示**，不拦截。后续建议把「红」升级为拦截，与 503 的做法一致 |
| B8 | 升级/回滚链 | **服务端已交付** | `install.sh upgrade`：换版本 → 健康检查 → 不过自动回滚（自测覆盖，§8.2）。App 侧靠同签名覆盖安装，不做应用内升级 |
| B9 | 生产部署面 | **已交付**（`infra/prod`） | systemd 单元 + 开机自启 + 每日备份 + 部署后验收 + 升级回滚；33 项自测通过。systemd 实启与 ACME 签发需真实主机确认（§8.2） |
| B10 | 实机验收 | **部分闭合** | 产品版在 D1 上完成引导→配对→执行（§3.3）；签名与 TLS 为一次性材料 |
| 新 | 协议分支覆盖率 < 80% | **已消红（§7.1）** | 82.1%；阈值未动 |
| 新 | 管理台只发 admin-next 还是带旧版单文件 | 待评审 | admin-next 的 E15/审批等新功能只在 admin-next |
| 新 | `admin-regressions` job 在全新检出上必红 | **已修（§7.4）** | 一个套件依赖 git 历史；CI 浅克隆没有 |
| 新 | 官方镜像无法携带版本号 | **已补入口（§7.5）** | `/server-version` 的 `version` 此前恒为 unknown |

## 6. E2E 中看到、尚未处理的事项

- 未登记类型（如 999）可以通过审批下发到设备，设备回「未注册执行器」。更稳妥的做法是服务端按设备
  `hello.capabilities` 里声明的指令集拒派未声明类型（产品决策）。
- 服务端目录里没有 283 等类型，台账把它们显示为「未知指令」。
- ~~产品 App 内置目录把 203「发送消息」标为 L0，而服务端对发消息是独立的高风险闸——需要核对口径。~~
  **此条判断有误，已更正（§7.2）**：服务端 FR-53 对 203 同样是 L0（发消息受的是独立的「可信发送授权」闸），
  两端在 203 上本来一致。真正不一致的是 Android 端风险分级表整体滞后，已对齐。
- 可靠面未开启时，E15 路由会在日志里留一条「可靠收件箱核查跳过（no such table）」，功能无碍，日志措辞可收敛。
- ~~产品 App 的显示名是 `zcode WorkTool`，发布前请确认~~ → **已决定：暂时沿用，正式发布时再定**（§8.4）。

## 7. 续：覆盖率消红、风险分级对齐、审计复核（2026-11-26，HEAD `e6c9ac1`）

本节对应提交：`97974c0`（覆盖率）、`55921e2`（分级对齐）、`e174652`（readyz 测试）、`3f225d2`（admin 回归）、`524cc4a`
（版本号入口）、`b90499e` + `e6c9ac1`（变异抽查补测与夹具归位）。

### 7.1 协议分支覆盖率：73.6% → 82.1%（阈值 80% 未动）

BRANCH 2620 / 3193 = **82.1%**（原 2350 / 3193）。`core:protocol` 用例 351 → 436，新增 85 个，每个对应源码里一条独立的
校验规则，不以数字为目标堆量：`OrdinarySendAuthorityV1`（78 个未覆盖分支 → 全覆盖）、`RecoveryGrantDecoder` /
`RecoveryPairingClient` 不经网络的分支、`TerminalDetailsProjection`、`ReliablePayload` / `ReliableJson` / `LogicalEvent`、
`Jcs`、`SessionCrypto.decryptList`、`EnvelopeCodec`、`ConnectionProbe.parse`、`MessageTypes`。剩余未覆盖主要是
`ProtocolClient$V2Session`（需真实会话网络路径）与 `RecoveryPairingClient` 的 HTTPS 执行路径。

**变异抽查（验证新测试是否真的有效）**：在生产代码里故意关掉一条校验，看测试会不会红。四处变异中三处被抓到
（载荷摘要不比对、单元格数量不校验、JSON 深度上限放宽）；**一处漏网**——「续期凭据版本必须恰为前序 +1」。
原因：我原先写的跳号用例带着绑定，实际是被另一条「断言连续性」校验拦下的，凭据层这条校验没有真实覆盖。
已补 3 个与断言无关的跳号用例和 1 个正例，重放同一变异确认会红（`b90499e`）。

### 7.2 Android 端风险分级以服务端为准对齐（FR-53）

**先更正 §6 里我的一条错误判断**：203「发送消息」在服务端 FR-53 同样是 L0——它受的是独立的「可信发送授权」闸
（载荷里带账号与会话证据），不是风险分级。产品目录把 203 标 L0 是对的，两端并无分歧。

**真正的不一致**（逐型比对 `scheduler/guard.go` 的 `ClassifyRisk`、端侧 `RiskLevels.of`、各执行器自报级别后得出）：

| 位置 | 问题 | 处置 |
|------|------|------|
| 端侧静态兜底表 `RiskLevels.of` | 只显式登记 11 个 L0 类型，其余 31 个已实现类型落到「未登记 → L2」；产品 App 目录据此把 201 等显示成 L2 | 全量对齐：L0 42 / L1 8 / L2 9 |
| 执行器自报级别 | 14 处与服务端不同级 | 见下 |

执行器 14 处，分两类：

- **端侧比服务端更松（已收紧）**：238 批量发文本、239 客户群活码、240 群公告网页、244 退群 由 L1 → L2；235 点击推荐项、
  243 扫码进群（服务端未登记）L1 → L2；通用「未实现」执行器（服务 215~217/231/232）L1 → L2；305 移除队列指令 L0 → L2
  （REV-SRV-05：305 同 304 的 L2 门）。
- **端侧比服务端更严（仅标签对齐）**：205 转发、208/209 微盘图片/文件、214 读群信息、223 切换企业、226 撤回，L1 → L0。
- 207 的载荷级动态分级（含拉人 L1 / 仅公告 L0）按规范保留，以执行器为单一事实源。

**安全性核对**：端侧风险级只影响两处——产品目录的标签，以及「失败后整单重试」的 L0 前提。重试另受
`WholeCommandRetryPolicy` 约束（只放行 513 的本地快照失败），所以把发送类执行器改成 L0 **不会**让它们变得可重试，
不存在重复发送风险。

**防再漂移**：`protocol/risk-levels.json` 作为唯一事实源（59 个已登记类型），三处对照测试——Go
`TestRiskLevelsFixtureParity`、Kotlin `RiskLevelsFixtureTest`、`ExecutorRiskLevelFixtureTest`；夹具必须恰好覆盖服务端
已登记全集，夹具外的类型两端一律 L2。对照测试当场抓到我自己的两处错（夹具漏 224；旧锚点把 201 当未登记 L2）。

### 7.3 按 CI 定义在最终 HEAD 上复核

- **服务端**（`go mod verify` / `go vet ./...` / `go test -race ./...`）：21 个包全部通过。重包按测试名单分片执行，每片
  仍带竞态检测：`internal/api` 206、`store/sqlite` 247、`gateway` 143、`scheduler` 115（顶层用例数），其余包与 `cmd/*`
  整包通过。沙箱单次命令有 10 分钟上限且宿主争抢 CPU，整包跑不完才分片——这是执行方式的差别，不是测试内容的差别。
- **Android**（`android.yml` 三步）：全部 11 个测试任务以 `--rerun` **强制实际执行**，合计 5383 次用例、0 失败
  （protocol 436、task-engine 170、executor 971×2、app 794 / 845 / 792、accessibility 159×2、protocol-android 93×2）；
  随后 `assembleDebug test`、`assembleRelease`、`:core:protocol:jacocoTestReport` + ≥80% 断言均 BUILD SUCCESSFUL。
- **`ci.yml` 三个 job**：在 **`git clone --depth 1` 的浅克隆**（与 `actions/checkout` 默认行为一致）上逐步执行原样命令，
  sanity 5 道门禁、admin 回归 25 个套件、admin-next（`npm ci` / `typecheck` / `build`）全部通过。
- **浏览器 E2E**：37/37 是在 `571dd74` 的构建上跑的。自那以后 `admin-next/` **零文件变更**，服务端生产代码只多了一行
  注释（`git diff --stat 571dd74..HEAD` 可查），所以结果对当前 HEAD 直接适用。**设备这一段没有重跑**——重跑需要重新给
  测试机装临时 CA 并重新配对，而端侧本轮只改了风险级标签，不影响服务端与管理台的断言。

**发布件**（均对应 HEAD `e6c9ac1`，未打标签，故版本号如实为 unknown）：

| 件 | sha256 | 说明 |
|----|--------|------|
| `wtos-linux-amd64-e6c9ac1` | `3e9231368476744311b4f47f1eb9922df0ef74d3eedc5c32a8e2034ec4c63e71` | 免 CGO、`-trimpath`；冒烟：`/healthz`、`/readyz`、`/admin/` 均 200 |
| `wtos-windows-amd64-e6c9ac1.exe` | `19179456cdf0b5528738725ba72acd1dbd93412c4ea98802f6da9fe4945b324f` | 同配方 |
| `app-release-unsigned-e6c9ac1.apk` | `129e1dea7b97494fb2a8eb2b7c0c6f42f43936a1e1488b2dc8f0ad81c4c2b4e0` | 2,229,363 字节；`cn.worktool.open` 0.1.0；未签名（`apksigner` = DOES NOT VERIFY）；lab 专属内容 0 |

### 7.4 复核中新发现并修掉的问题

| 问题 | 怎么发现的 | 修复 |
|------|-----------|------|
| `admin-regressions` job 在 CI 全新检出上**必红**：一个套件用 `git show 529d0aa:…` 取历史版本当基线，而 CI 是浅克隆 | 在浅克隆上复跑 `ci.yml` 才暴露；本地带完整历史的仓库里它是绿的，所以一直没被发现 | 基线区段入库为夹具；有历史时仍校验夹具与历史逐字节一致（`3f225d2`） |
| `TestReadyzLoopLiveness` 等：启动的三个循环不等退出就返回，`t.TempDir` 清理与仍在写库的循环竞争 | 分片跑 `internal/api` 时出现一次 | `startProbedLoops`：取消并等三个循环退出（`e174652`） |
| 官方镜像没有版本号入口，`/server-version` 的 `version` 恒为 unknown | 冒烟时看到 `"version":"unknown"`，追到 Dockerfile 只注入两个变量 | 补 `WT_BUILD_VERSION`（Dockerfile / compose / 构建文档），本地代入参数执行同一条 RUN 验证（`524cc4a`） |

**排查中确认的环境现象（不是产品缺陷，记下来免得再走弯路）**：把 `TMPDIR` 指到 FUSE 挂载盘时，被删除但仍被打开的
文件会变成 `.fuse_hidden*` 残留，SQLite 关连接时依次删 `-wal`/`-shm` 正好触发，Go 的 `RemoveAll` 末步 `rmdir` 便报
「目录非空」。CI 的普通磁盘没有这个现象。本机跑 Go 测试请把 `TMPDIR` 放到 tmpfs（`/dev/shm`）。

### 7.5 这一轮我自己犯的错（如实登记）

1. **误判 203 的分级口径**（§6 原文），见 §7.2 的更正。
2. **把分级夹具放进了冻结目录** `protocol/fixtures/`，触发 `FixtureSuiteTest` 必败；更糟的是之后那次
   「`assembleDebug test` BUILD SUCCESSFUL」是**假绿**——该测试读的是模块外文件，Gradle 看不见这类输入，把任务判为
   UP-TO-DATE 直接跳过。提交 `b90499e` 的说明里写的「core:protocol 全量通过」在当时的树上不成立。已把文件移到
   `protocol/risk-levels.json`（与 `state-policy.json` 同级），并改为全部测试任务强制重跑后再下结论（`e6c9ac1`）。
3. 一度带着一个失败测试提交了（提交链里用旧报告做了覆盖率断言）。所幸未推送；同一轮内发现并修正。
4. 补测里有 4 处是**我自己的错误假设**（未知响应字段并不被解码器拒绝、`origin` 不做来源交叉比对、`https://localhost`
   是合法源、`attach` 的 203 不附带）——都按实际行为登记，没有为了让测试通过而改产品代码。

## 8. 挂起事项：建议与落地（2026-11-26）

> 这些项此前被我原样列回给你（「需要你定」），没有给出建议——这是我的问题。本节每一项都给结论、依据、
> 已经落地的部分，以及**只剩你能做的那一件事**。落地提交：`9c29bcf`、`8f218d5`、`1e60885` 及其后。

### 8.1 签名 —— 密钥早就有，候选包已签好

**结论**：不需要你再提供任何签名材料。`secrets/worktool-open.jks` 在 11-02 就已生成（`docs/ops/SIGNING.md`），
证书指纹与入库的 `CERT-FINGERPRINT.txt` 一致（`8d3aab9f…13ab`），有效期到 2056。我此前把它记成「需要用户
提供」，是没有读文档就下了结论，已更正（§5 B1）。

**已落地**

- 用这把密钥签出候选包 `app-release-signed-e59667d.apk`（sha256 `2644f578…`，见 §8.5）：`apksigner verify` = Verifies，
  v2 + v3，证书指纹一致，零 lab 内容。口令只从文件读入环境，未回显、未进构建日志；密钥没有离开 `secrets/`。
- 签名方案改为显式 v2 + v3（AGP 默认只出 v2；文档原写「v2/v3 默认启用」不实）。v3 保留日后「密钥轮换、
  老用户免重装」的通道，首次发布前开启零成本。
- `scripts/release/set-signing-secrets.ps1`：一条命令把四个 secret 填进 GitHub Actions。值只经管道传给 `gh`，
  不上命令行、不落临时文件、不打印。自测 21 项通过（`selftest-set-signing-secrets.sh`）。

**只剩你能做的两件事**（按顺序）

1. **离线备份密钥并登记。** 把 `secrets/`（keystore + 口令文件）复制两份到离线介质或密码管理器，在
   `docs/ops/SIGNING.md` §5 登记位置代号。必须排在**对外发布任何签名包之前**——密钥丢了，已安装的用户
   就无法升级，只能卸载重装。
2. **填 secrets**（装了 GitHub CLI 并 `gh auth login` 之后）：
   `powershell -ExecutionPolicy Bypass -File scripts\release\set-signing-secrets.ps1`
   没有 gh 就在仓库 Settings → Secrets and variables → Actions 手工加四项（名字与取值办法见 SIGNING.md §2）。
   填好后 CI 会自动构建并上传已签名的 release APK。注意：此前 CI 在缺 secrets 时是**静默跳过**签名构建的，
   job 照样显示成功。

### 8.2 TLS / 主机 / flags —— 部署包已做好，等一台机器

**结论**：一台最小的 Linux 云主机 + 一个域名；服务端自己终结 TLS、直接对公网提供服务，前面不挂反向代理。

- **主机**：香港或新加坡地域的轻量云主机（免备案；设备在中国大陆时延迟可接受），**1 核 2G 即可**。
  公司已有备案域名和云账号的话，直接用现有的。
- **域名**：任意一个，A 记录指向主机。必须是域名而不是 IP——产品版 App 只信系统信任库里的 CA，并拒绝裸 IP。
- **证书**：Let's Encrypt，acme.sh 自动续期，续期后自动重启服务端。
- **为什么不挂反向代理**：按 IP 的限流与配对防爆破以直连对端地址计数，服务端明确不信任转发头
  （`internal/api/compat/iplimit.go`）；挂了 Caddy/nginx，所有设备都会被算成 `127.0.0.1`。项目 ADR 同此口径。
- **不推荐当生产通道**：Cloudflare Tunnel（消息内容与设备凭据经第三方）、Tailscale（每台设备都要装客户端）。
  两者都可作为零成本试用。

**flags**：`infra/prod/server.env.example` 就是冻结清单——实验旗标全部保持关闭（v1 兼容面、robot 注册表、
查询保留、可靠面、514/508/239、消息采集）；外网回调默认不放行，业务系统不在本机时显式打开。

**已落地**：`infra/prod/`（systemd 单元、安装 / 升级回滚 / 令牌 / 部署后验收 / 每日备份脚本、自测）与
`scripts/release/build-release.sh`（出包，出包前自动跑自测）。自测 33 项全过，包括「换上一个起不来的版本 →
升级失败 → 自动回滚 → 服务恢复 → 验收通过」。

做这套东西时顺手修掉一个真实缺陷：`-allow-nonloopback-callback` 此前只接给了投递器，管理台「按机器人绑定
回调」拿不到开关——生产上各机器人绑自己业务系统的外网回调会被 403 拒绝（`9c29bcf`，带回归测试，去掉修复即红）。

**只剩你能做的一件事**：买好主机和域名，把 SSH 给我（像之前 .4 那样）。我来部署、签证书、跑验收，再用真机
走一遍公网配对与执行。想自己动手的话，`infra/prod/README.md` §3 是四步。

**没有在沙箱验证、需要在真实主机确认的**：ACME 签发、systemd 实际启动与加固效果、防火墙/安全组、真机经公网
端到端。

### 8.3 283 —— 不纳入 v0.1.0；更要紧的是它背后的那件事

**结论**：283「触发接收新消息」不纳入 v0.1.0，发布说明如实写明未提供；执行器保持现在的诚实门控。

**依据**

1. 协议已淘汰它原来那条线（列表预览当正文、经普通 101 上报），端侧与服务端两头都拒收。
2. 消息正文只走 capture-v1 授权通道，而**这条通道的「持续采集」本身还没过真机校准**。283 是建在它上面的
   入口，地基没验收不该先盖入口。
3. 开源母体和闭源反编译里都没找到 283 的处理分支，上游确切行为未核实——现在实现等于发明。

**比 283 更要紧的结论**：v0.1.0 的产品能力是「可控下发指令 + 查询 + 结果回调」，**不含消息正文接收**。
对一个机器人来说这是核心能力，是发布后的第一优先级。

**v0.1.x 的顺序**：① capture-v1 持续采集真机验收；② 在同一条授权通道上做 283——只对带未读标记的会话补拉，
回执不带正文。

**只剩你能做的一件事**：给第 ① 步一次明确授权——在测试机上、用一个**专用测试群**、只发合成消息。你说可以，我来跑。

### 8.4 已记录的决定

- **App 显示名**沿用 `zcode WorkTool`，正式发布时再定（用户 2026-11-26）。要改只需
  `android/app/src/main/res/values/strings.xml` 的 `app_name`，不涉及代码。
- **管理台只发 admin-next**（依据 11-20 裁决：管理端推翻重做、新功能只进 admin-next）；旧版单文件留在仓库作对照。
- **514 / 510 不纳入 v0.1.0**（依赖的注册表开关与管理台提交有组合冲突，产品层未解耦）。
- **v0.1.0 不带 283**（§8.3）。

### 8.5 候选发布件（构建自最终 HEAD `e59667d`，其后只有文档提交）

| 件（`local-private/build/`） | sha256 | 说明 |
|------------------------------|--------|------|
| `release/worktool-open-server-e59667d-linux-amd64.tar.gz` | `4f49707a…2aa91` | Linux 部署包：服务端 + `wt-backup` + 管理台前端 + 部署脚本。由 `scripts/release/build-release.sh` 在**干净检出**上产出，出包前自动跑部署包自测（通过） |
| `release/wtos-windows-amd64-e59667d.exe` | `cda90fc8…2dac16` | Windows 单文件（同配方） |
| `app-release-signed-e59667d.apk` | `2644f578…c6716c` | 正式密钥签名，v2 + v3，证书指纹 `8d3aab9f…13ab`。同样的 Android 输入两次构建哈希相同（可复现） |

三件都**没有注入版本号**（尚未打标签，`/server-version` 如实上报 `unknown`）。打 `v0.1.0` 标签时用
`scripts/release/build-release.sh --version v0.1.0` 重新出服务端包；APK 的版本号是 `versionName 0.1.0`，已在这份包里。

本轮最终复核（浅克隆 `17fdcb0`，其后一提交只动了 `.gitignore` 与一个构建缓存文件的跟踪状态）：
`ci.yml` 三个 job 原样执行全过；`go vet ./...` 通过；`cmd/server` `-race` 通过。Android 侧本轮只改了
release 签名配置（`assembleDebug test` 不经过它），签名路径以正式密钥实跑验证；其余 Android 测试结果沿用 §7.3。
