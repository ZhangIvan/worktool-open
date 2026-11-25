# R15 发布门评审与生产等效 E2E（2026-11-26）

> 目标：回答「三端（服务端 / 管理台 / 客户端 App）距离生产发布还差多少」，并以**生产形态的工件**做端到端
> 验收。方法：按仓库自己的 CI 定义逐项在本地复跑；对三端做占位符排查；用生产工件做 E2E。所有结论带证据，
> 没跑完或没覆盖的明确写出。

## 1. 结论

| 端 | 现在能不能发 | 还差什么 |
|----|--------------|----------|
| 服务端 | **代码可以**（CI 全绿；Linux/Windows 双产物已出） | 只有部署材料与运维交付：正式 TLS 证书、生产主机、flags 冻结、服务管理/开机恢复（§5 B2/B3/B4/B9） |
| 管理台 admin-next | **代码可以**（浏览器 E2E 37/37）；但**此前在生产上是打不开的**（见 §3.2） | 并入 CI（已补 job）；发布评审确认只发 admin-next 还是带上旧版单文件 |
| 客户端 App（产品版） | **不能发**：release 包是未签名的，CI 有一道门禁是红的 | ① 正式签名材料；② 协议分支覆盖率 73.6% < 80%；③ 生产设备/企微版本域未冻结（§5 B1/B7 + §2.3） |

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
| B1 | 正式签名材料 | **未解决** | 需要用户提供或明示指定；release 包目前未签名 |
| B2 | 生产 TLS 证书 | **未解决** | 需要正式 CA 签发；E2E 用一次性 CA（已撤销） |
| B3 | 生产环境身份 | **未解决** | .53 明示不得当正式环境；E2E 用沙箱 |
| B4 | feature flags 冻结 | **未解决** | E2E 按生产默认（实验旗标全关）；503 的全局设备白名单是 Lab 专用 |
| B5 | 诊断/lab 代码归位 | 已闭合（11-14） | 入口按钮产品变体恒隐藏；release 包零 lab 泄漏 |
| B6 | minify/shrink 未启用 | 登记 | — |
| B7 | 设备 / 企微版本域 | **未冻结** | 仅 D1（Redmi K30 / Android 12 / 企微 5.0.13） |
| B8 | 升级/回滚链 | 空实现 | — |
| B9 | 生产部署面 | **未交付** | 服务管理/开机恢复/告警；`infra/ephemeral` 的容器导入路径可用于临时环境，不是正式部署件 |
| B10 | 实机验收 | **部分闭合** | 产品版在 D1 上完成引导→配对→执行（§3.3）；签名与 TLS 为一次性材料 |
| 新 | 协议分支覆盖率 < 80% | **红** | CI 硬门禁；差 ≥245 分支（§2.2） |
| 新 | 管理台只发 admin-next 还是带旧版单文件 | 待评审 | admin-next 的 E15/审批等新功能只在 admin-next |

## 6. E2E 中看到、尚未处理的事项

- 未登记类型（如 999）可以通过审批下发到设备，设备回「未注册执行器」。更稳妥的做法是服务端按设备
  `hello.capabilities` 里声明的指令集拒派未声明类型（产品决策）。
- 服务端目录里没有 283 等类型，台账把它们显示为「未知指令」。
- 产品 App 内置目录把 203「发送消息」标为 L0，而服务端对发消息是独立的高风险闸——需要核对口径。
- 可靠面未开启时，E15 路由会在日志里留一条「可靠收件箱核查跳过（no such table）」，功能无碍，日志措辞可收敛。
