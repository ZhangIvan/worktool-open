# WAVE3-R6：P2 生产配置差异表 + P3 release 预备（unsigned 预备件·SBOM·诊断排除·升级链核对）

- 文档版本：v1.1（2026-11-13 W6 独审 PASS 后处置修正：F-B 补 E15 归位账、F-A lintVital 首跑日志口径注记、F-C 分类计数按审计实测更正——处置记录见 §8；审计报告 `2026-11-13-production-delivery-v2\W6-AUDIT-W3R6-RELEASEPREP.txt`）
- 日期：2026-11-13；车道：R6（P2/P3 发布准备），WAVE3-MASTER-PLAN.md v1.2 R6 卡 + F 增补（SBOM/依赖许可清单面 + 诊断入口生产排除清单）
- 车道树：`C:\Users\ivans\Documents\Codex\2026-11-05\task\zcode-full-w3-r6-20261113`，分支 `codex/full-w3-r6-20261113`，基线 `e1b98146a530e039187e9953b931b225e7b3c6bf`（G3 冻结）+ 1 个 release 预备最小修复 `d49b5bc`（见 §3.2）
- 证据目录：`C:\Users\ivans\AI-Workspace\zcode-WorkTool\deliverables\2026-11-13-wave3-r6-release-prep\artifacts\`（全部哈希/日志/导出留档）
- 边界遵守：未 push、无 live/部署/真实任务、未新建签名身份、未公开私钥、未删任何文件、未触碰 admin/index.html 与业务代码；APK 构建带 `-PworktoolLabHost=192.168.5.53`（经核实仅 labDebug 变体消费，release 任务图不读，见 §3.1）

---

## 1. P2 生产配置差异表（V2 §十三.P2 全项：Lab vs 生产逐项）

> 配置事实来源：`android/app/build.gradle.kts`（:24-29 签名注入、:39-49 defaultConfig、:74-94 buildTypes、:104-113 lab 源集）、`android/app/src/main/AndroidManifest.xml`、`android/app/src/labDebug/AndroidManifest.xml`、`server/internal/config/config.go`、`server/cmd/server/main.go`、`docs/05-SUPPORT-MATRIX.md`、`docs/ops/SIGNING.md`、`docs/ops/BACKUP-RESTORE.md`、unsigned APK badging 实测（`artifacts/release-unsigned-badging.log`）。生产列 = 当前代码可支撑的形态 + 【待冻结】标注（值须在 P4 授权包/P6 发布评审冻结，本表不替用户决策）。

| # | P2 条目 | Lab（现状实测） | 生产（目标形态） | 差异处置 |
|---|---------|----------------|----------------|---------|
| 1 | 包名/applicationId | `cn.worktool.open.lab`（labDebug `applicationIdSuffix=".lab"`，与产品包共存安装） | `cn.worktool.open`（badging 实测） | 已隔离：lab 后缀仅 labDebug 构型；两包不同 applicationId → **lab→生产是跨包新装，不是原位升级**（见 §5 升级链） |
| 2 | 签名 | labDebug `initWith(debug)` → **debug 签名** | 正式 release 签名（`WORKTOOL_STORE_FILE/STORE_PASSWORD/KEY_ALIAS/KEY_PASSWORD` 四项环境变量注入，build.gradle.kts:24-29/51-72）；缺四项自然产 unsigned | 【阻断 B1】正式签名身份未获用户指定（DEC-4 建议已采纳：unsigned 预备件先行）。现有 `secrets/worktool-open.jks`（RSA2048/30y，指纹 `8D:3A:AB:...:5C:0D:13:AB`，docs/ops/CERT-FINGERPRINT.txt）为 2026-11-02 本地生成候选，**未获指定为正式身份，不得用于冒充正式 APK**；生产包不得依赖 debug 签名（P2 原文）——release 变体结构上不可能回落 debug 签名（无 signingConfig 即 unsigned） |
| 3 | 目标 Android（SDK） | minSdk 26 / targetSdk 34 / compileSdk 34；实测设备 D1=Android 12（API 31，picasso，root，RIG 通道） | 同左（构建面无差异）；生产目标设备集未冻结 | 【待冻结 B8】生产设备清单/Android 版本域须在 P4 操作账绑定；Android 15 dataSync 前瞻风险在案（FEATURE-SPECS CAP-COLDSTART adversarial） |
| 4 | 目标企微 | 支持矩阵基线 4.1.8~4.1.39 + 5.0.0~5.0.10（APK 内置声明扩界 4.0.2~5.0.12）；D1 实测 5.0.13（versionCode 84802，assets/wework-profile/wecom-5_0_13-84802.json） | 支持矩阵同左为代码事实；**生产启用版本域未冻结** | 【待冻结 B8】生产企微版本域 + 选择器校准资产（RuleConfig 外置下发）须逐版本绑定 |
| 5 | CPU/ABI | APK **无 native 代码**（badging 无 native-code 行；纯 Kotlin/ART 字节码，架构无关）；server Lab=Windows 宿主 | APK 同左（一次构建全 ABI 通用）；server 生产可选 windows/linux **amd64**（CGO_ENABLED=0 交叉编译，既有双产物 e1b98146 留档） | 无 APK 侧差异；【待冻结 B3/B9】生产服务器 OS 选型（linux amd64 为 BACKUP-RESTORE 手册主形态）与部署面（服务管理/开机恢复）未交付 |
| 6 | 构建 variant | `:app:assembleLabDebug`（debuggable=true，`-lab[-<rev>]` versionName 后缀，lab 专属源集 src/labDebug） | `:app:assembleRelease`（`isMinifyEnabled=false`，lintVitalRelease 门禁生效，产物 `app-release-unsigned.apk`） | 已隔离：lab 专属内容**除 LabPairingSigningIdentity.kt 一处例外**（main 源集 lab 配对 helper，§2 E15 立账、随 B5 归位——W6 F-B）外全部在 labDebug buildType/源集；生产命令面见 §3.1 |
| 7 | 服务器 OS/架构 | 192.168.5.53 测试服务（Windows 宿主，P7 明示**不得把 5.53 当正式环境**） | 【待冻结 B3】生产环境身份未确认；二进制面 windows/linux amd64 双产物命令清单见 §4.1 |
| 8 | 地址 | lab 配对面写入 `https?://192.168.5.53`（`-PworktoolLabHost=192.168.5.53` 构建期注入 labDebug 网络安全配置，默认合成段 192.0.2.10） | 默认 `127.0.0.1:8080`；生产经 `WT_LISTEN`/`-listen` 指定；**SR-09：非 loopback 且未启用 TLS → 启动即拒绝**（config.go Validate） | Lab 例外仅 labDebug 变体（network_security_config 只信 lab 主机，`cleartextTrafficPermitted=false`）；产品变体零网络安全配置叠加、targetSdk 28+ 默认禁明文 |
| 9 | 证书 | lab CA（`res/raw/ca_lab.crt`，labDebug 源集独有；对应私钥仅存 local-private/，不入库不入产物） | 生产 CA 签发 PEM：`WT_TLS_CERT`/`WT_TLS_KEY`（同时非空即启用 TLS） | 【阻断 B2】生产 TLS 证书/私钥材料未提供；lab CA 信任域仅 lab 主机，构建期排除出生产（生产清单无 ca_lab.crt） |
| 10 | DB 路径 | `worktool.db`（默认，相对 cwd）；synthetic 验收强制 `-db=:memory:` | 默认同名；生产路径/成套件（含 `-wal`/`-shm` 语义）按 `docs/ops/BACKUP-RESTORE.md` §1 部署描述符文件化 | 无构建面差异；生产路径值【待冻结 B9】随部署描述符定 |
| 11 | tenant | OpenAPI 令牌可选 `tenant` 标签（admin.go:867-884，空体回落 `default`）；服务端无租户隔离维度（单部署单库） | 同左（代码事实）；生产运营策略建议显式 tenant 命名 | 无构建面差异；【建议】生产签发令牌显式 tenant，不用 `default`（运营规范项，非阻断） |
| 12 | callbacks | Lab：回调默认禁用或 loopback 接收器（`WT_ALLOW_NONLOOPBACK_CALLBACK` 默认 false） | 生产：`WT_CALLBACK_URL`+`WT_CALLBACK_SECRET`（HMAC-SHA256）显式配置；非 loopback 接收器须显式放行且部署侧 TLS | 【待冻结 B4→P4】生产回调地址/secret 属授权包内容；secret 只存部署侧（不落库，BACKUP-RESTORE §1） |
| 13 | feature flags | Lab 实验启用集：`-enable-query-retention/-enable-query-239/-enable-query-508/-enable-query-514/-enable-message-observations`（+policy `incoming-text-snapshot-24h-v1`）/`-enable-robot-registry`/`-enable-combined-d2-registry`（X11）/`-query-503-global-device <Lab设备>`/`-controlled-query-retention-synthetic`（仅隔离验收） | **全部默认 false/空（fail-closed）**；生产启用集未冻结 | 【阻断 B4】生产 flags 值须逐项冻结（哪些查询面/采集面进首发）；Lab 专用项排除措施见 §2（synthetic/503-global-device 绝不进生产启动行） |
| 14 | 权限 | Android 7 项：INTERNET、FOREGROUND_SERVICE、FOREGROUND_SERVICE_DATA_SYNC、RECEIVE_BOOT_COMPLETED、POST_NOTIFICATIONS、REQUEST_IGNORE_BATTERY_OPTIMIZATIONS、SYSTEM_ALERT_WINDOW（badging 实测=7，与 main manifest 一致；全部 normal/special 级，无存储/位置/相机）；`<queries>` 仅 com.tencent.wework；allowBackup=false | 同左（main 源集唯一权限面，Lab/产品共享——lab 叠加层不加权限） | 无差异；生产不得新增敏感权限（P6 评审项）；服务端"权限"=令牌分持（admin/approver 启动打印通道 + OpenAPI token scope robot/readonly，180d 封顶） |

**P2 条目覆盖核对**：包名/applicationId①、签名②、目标 Android③、企微④、CPU⑤、构建 variant⑥、服务器 OS/架构⑦、地址⑧、证书⑨、DB 路径⑩、tenant⑪、callbacks⑫、feature flags⑬、权限⑭ —— V2 §十三.P2 列举项 14/14 全覆盖。

---

## 2. Lab 白名单/调试菜单/测试凭据 → 生产排除措施（逐项）

> 分类口径：**已隔离**=构建变体/独立命令结构上不进生产产物或生产启动行；**需移除**=当前在生产 main 源集/生产 UI 内、正式发布前须移除或门控（本车道不删业务代码，只立账）；**构建期排除**=存在于构建调用面/仓库工具，生产构建命令不得携带。
>
> **分类计数（W6 审计 F-C 实测口径更正）**：v1.0 原 14 项 = 已隔离 6（E1/E2/E3/E4/E5/E14；E4 双标"已隔离+构建期排除"计入已隔离）+ 构建期排除 5（E6/E9/E10/E11/E12）+ 无需移除 1（E7）+ 需移除 1（E8）+ 需裁决 1（E13）。v1.1 按 F-B 补入 E15（需移除/归位）后**现账 15 项 = 已隔离 6 + 构建期排除 5 + 无需移除 1 + 需移除 2（E8/E15）+ 需裁决 1**。

| # | 项 | 位置 | 分类与措施 |
|---|----|------|-----------|
| E1 | LabPairingActivity（lab 一页式配对，exported=true 无 intent-filter） | `android/app/src/labDebug/` | 已隔离：labDebug buildType 独有源集，release 构建零编译 |
| E2 | LabRecoveryHistoryActivity / LabApp（lab 裸 IP 例外恢复） | `android/app/src/labDebug/` | 已隔离：同上 |
| E3 | LabStructureSnapshotReceiver（结构快照诊断广播，exported=true + `android.permission.DUMP` 持有者限定） | `android/app/src/labDebug/` | 已隔离：同上 |
| E4 | lab CA 信任 + 主机注入（ca_lab.crt、生成式 network_security_config.xml、`-PworktoolLabHost`） | labDebug 源集 + `wtGenerateLabNetworkConfig` 任务（仅挂 labDebug variant，build.gradle.kts:192-199） | 已隔离 + 构建期排除：生产构建虽传该参数（车道纪律），release 任务图不消费，`ca_lab.crt` 不进生产 APK（本次 unsigned APK badging 无 lab 面即为实证） |
| E5 | lab Ed25519 一次性密钥对注入（`lab_ed25519_key.json` 生成资产；注入 JSON 含私钥仅存 local-private/） | `wtGenerateLabEd25519Asset` → mergeLabDebugAssets（build.gradle.kts:126-150） | 已隔离：任务仅挂 labDebug 资产合并；端侧只消费公钥单字段（CR-R2）；私钥绝不入任何 APK 产物 |
| E6 | Lab 白名单任务图门禁：`lab-fail-only.init.gradle`（阻断一切含 `release` 字样任务图）+ `lab-reviewed-task-allowlist.json`（审核任务白名单）+ `-Dlab.allowed/-Dlab.graph/-Dlab.expected` | 构建调用面（树外证据目录），不入库 | 构建期排除：**生产构建命令禁止携带该 init-script 与 -Dlab.* 系统属性**（本次 release 构建命令已实证不含，`artifacts/release-unsigned-command.json`） |
| E7 | 测试凭据（App/admin） | 全仓核查：admin/index.html 无硬编码凭据（令牌用户输入、localStorage 本机暂存、服务端仅存 SHA-256 hash）；App 配对用一次性配对码，无预置测试账号 | 无需移除：不存在入库测试凭据；生产签发令牌走启动打印通道（一次性）或 admin 面，均仅存 hash |
| E8 | **NodeTreeDebugActivity 节点树调试页 + MainActivity 入口按钮（`main_btn_open_debug`）** | `android/app/src/main/`（**生产源集内**，MainActivity.kt:775-777；exported=false、数据不出设备 SR-03） | **需移除（阻断 B5）**：V2 §十三.P3"移除测试诊断与任意点击入口"——正式发布前须移出 main 源集（移入 labDebug 或构建 flag 门控）。本轮不删业务代码（车道边界），立账移交；现状风险评估=仅本机渲染无上报通道、exported=false 不可外部唤起 |
| E9 | 服务端 synthetic/隔离验收开关：`-controlled-query-retention-synthetic`（要求 `-db=:memory:`+数字 loopback，激活即丢弃全部环境变量，config.go:122-141） | server 启动行 | 构建期排除：生产启动行绝不携带；代码自带 fail-closed（内存库+loopback 强制，"ephemeral acceptance only, never production"注释在案） |
| E10 | `-query-503-global-device <设备ID>`（Lab 设备向全局可信回调投递新 503 的白名单） | server 启动行 | 构建期排除：生产启动行不携带即失效（默认空） |
| E11 | 一次性运维令牌打印：`-issue-admin-token`/`-issue-approver-token`（打印原始值后退出） | server 启动行 | 构建期排除：生产日常启动不携带；确需签发时按运维手册单次执行（仅存 hash） |
| E12 | `-enable-v1-compat`（v1 弱鉴权 WS 面，H-2） | server 启动行 | 构建期排除：默认不挂载；仅迁移期经显式裁决开启，生产首发不携带 |
| E13 | admin「测试回调地址」面（POST /api/v1/admin/callbacks/test，合成探测不落库） | admin/index.html:5175 + console.go:1250（生产 admin UI 内） | 需裁决（非阻断）：探测为运维诊断工具、合成不落库、需 admin 令牌；建议生产保留（P6 发布评审确认）或按最小面原则移除——呈报主线程随 P6 裁决 |
| E14 | 树内离线工具命令：`cmd/controlled-bootstrap`、`cmd/registry-init`、`cmd/x11-seed`、`cmd/reliable-loopback-test`（不监听不联网的种子/自测工具）；`cmd/wt-backup`（运维备份 CLI，保留） | server/cmd/* | 已隔离：独立小命令不编译进 server 主二进制（`go build ./cmd/server` 只含 server）；部署清单只含 server + wt-backup |
| E15 | **LabPairingSigningIdentity.kt（lab 配对专用签名身份归位 helper）**——Ed25519 seed 双 store 一致性写入纯函数（`prepareLabPairingSigningIdentity`，LabPairingSigningIdentity.kt:6）；**物理在 main 源集 → 会编进 release APK**（main 全变体编译），release 运行时零调用（唯一非测试调用 = labDebug LabPairingActivity.kt:132；测试 src/test/LabPairingSigningIdentityTest.kt） | `android/app/src/main/java/cn/worktool/open/app/LabPairingSigningIdentity.kt` | **需移除（归位，B5 组；W6 F-B 补账）**。处置方案：首选**移入 labDebug 源集**（调用方即 lab 包，归位后 release 不再编译；`LabPairingSigningIdentityTest.kt` 须同步迁移/挂 labDebug 测试变体，不删测试不降断言）；备选构建期排除（release 源集剔除）。阻断级：与 E8 同挂 B5（正式发布前闭合）；现状风险评估=W6 实测口径"风险低"：纯函数、无 lab 网络/UI/CA/凭据、无独立入口、exported 面 null，属排除清单完备性归位而非生产安全暴露 |

---

## 3. P3 release 预备（unsigned APK + 阻断清单）

### 3.1 unsigned assembleRelease 预备件（构建 PASS）

- 命令留档：`artifacts/release-unsigned-command.json`；日志：`artifacts/release-unsigned-build.log`
- 调用要点：Gradle 8.7（`C:\Users\ivans\wt-build\unpack\gradle\gradle-8.7`）、`--offline --no-daemon --max-workers=1`（单 Gradle 串行纪律）、JDK 17（Microsoft OpenJDK 17.0.19.10）、环境剥离 `WORKTOOL_*`/`WT_*`/`ORG_GRADLE_PROJECT_WORKTOOL*`（保证无签名注入）、**不携带 lab init-script**（其任务图门禁显式阻断 `*release*`）、带 `-PworktoolLabHost=192.168.5.53`（车道纪律；经核实该参数仅被 `wtGenerateLabNetworkConfig` 消费、后者仅挂 labDebug variant——release 产物字节不受影响）与 `-PworktoolCandidateRevision=<full-commit>`（仅 lab versionName 后缀消费，release 不改字节，构建脚本注释明示）
- 产物：`artifacts\worktool-release-unsigned-d49b5bc7.apk`
  - **sha256 = `3db643b271ff325628d6785b89d121862ba1dd3c6245023aea2c5dc75111081e`**，2,128,802 字节
  - 构建提交：`d49b5bc7969ee9ce1f09da14e36ddf62b8c77bdd`（= 基线 e1b98146 + §3.2 一行资源修复；树干净构建，manifest 见 `artifacts/RELEASE-UNSIGNED-BUILD-RESULT.json`）
- **unsigned 实证**：`apksigner verify --verbose --print-certs` 退出码 1，`DOES NOT VERIFY / ERROR: Missing META-INF/MANIFEST.MF`（`artifacts/release-unsigned-apksigner.log`）——无任何签名块，不冒充正式 APK
- 包面实证（`artifacts/release-unsigned-badging.log`）：`package: name='cn.worktool.open' versionCode='1' versionName='0.1.0'`、sdkVersion 26 / targetSdkVersion 34、7 项权限与 main manifest 逐项一致、launchable=MainActivity、**无 native-code 行**、provides-component 含 accessibility
- 与 Lab 候补（e1b98146 labDebug APK sha256 `c5967fcf…`，2,991,622 字节，debug 签名）构成双态对照：release 尺寸更小（无 lab 源集/资产/调试开销），包名/版本号体系分离

### 3.2 release 预备最小修复（基线上唯一代码改动）

`d49b5bc` `fix(res): correct xmlns URI in item_catalog_section (lintVitalRelease fatal for assembleRelease)`——`android/app/src/main/res/layout/item_catalog_section.xml:3` 的 xmlns URI 缺 `/android` 后缀（`…/apk/res` → `…/apk/res/android`）。**lintVitalRelease 首跑即拦下该 fatal（1 error）**，证明 release 变体质量门禁真实生效；修复为资源命名空间一行对齐，非业务逻辑改动（该布局仅 MainActivity.kt:747 指令 tab 分组标题 inflate 消费；全仓 grep 该拼写错误仅此一处）。此为「release variant 预备若需最小改动」授权范围内改动；未动 gradle 配置 → `:app:testLabDebugUnitTest` 不构成必跑项（如需可补跑）。

> **证据口径注记（W6 F-A，v1.1 补）**：lintVitalRelease **首跑 fatal 的运行时证据（首跑失败日志/lint fatal 报告）未独立留档**——首跑与修复后复跑共用同一日志文件名 `release-unsigned-build.log`，成功跑覆盖了失败跑输出（artifacts 9 件中无首跑拦截记录）。"首跑即拦下"的申诉链由两件间接证据支撑：①基线拼写错误事实可独立复现（`git show e1b98146:android/app/src/main/res/layout/item_catalog_section.xml` 第 3 行实证错误 URI）；②修复后同门禁 PASS（留档日志含 `:app:lintVitalAnalyzeRelease`/`:app:lintVitalRelease` 任务执行 + BUILD SUCCESSFUL，树内 `build/intermediates/…/lint-results-release.txt` = "No issues found."）。结论可信但非直接留档，如实登记。**硬边界重申：后续任何门禁首跑失败（构建/lint/测试/探针）一律以独立命名文件原样留档，不得被后续成功运行覆盖。**

### 3.3 release 压缩/混淆（登记）

`buildTypes.release { isMinifyEnabled = false }`（build.gradle.kts:76），无 shrinkResources/proguard 配置 → **未启用**。登记：后续启用 R8/minify 时**必须验证**生产注册（accessibility service/BootCompletedReceiver 清单保持）、kotlinx-serialization 序列化（OkHttp/协议帧模型 serializer 反射保持）、Ed25519 回退库（eddsa 类反射面）与资源保留（`@string/` 引用、assets 目录），当前未启用故无验证面。

### 3.4 阻断清单（正式发布前必须闭合；本表即「缺签名材料产 unsigned 预备件并列阻断」的 DEC-4 落地）

| # | 阻断项 | 性质 | 解锁条件 |
|---|--------|------|---------|
| B1 | **正式签名材料/身份未指定**：无 WORKTOOL_* 四项环境（工作树内无 secrets/），本地候选 jks 未获用户指定 | 签名 | 用户提供正式签名材料或明示指定现有候选（DEC-4 一键转正）；届时按 SIGNING.md §2 注入重构建+`keytool -printcert -jarfile` 对指纹 |
| B2 | 生产 TLS 证书/私钥未提供（服务端 SR-09 强制非 loopback 必须 TLS） | 材料 | 生产 CA 证书到位（WT_TLS_CERT/WT_TLS_KEY） |
| B3 | 生产环境身份未确认：5.53 为测试服务，不得当正式环境（V2 §十三.P7） | 部署 | 生产主机/实例/地址经 P4 授权包冻结 |
| B4 | feature flags 生产值未冻结（§1#13 全集） | 配置 | P4/P6 逐项定值并写入部署描述符 |
| B5 | 生产诊断/lab 专用代码未移除归位：NodeTreeDebugActivity+入口按钮在 main 源集（§2 E8）；LabPairingSigningIdentity.kt（lab 配对 helper）在 main 源集、编进 release（§2 E15，W6 F-B 补账） | 代码 | 正式发布前移出/门控/归位 labDebug 源集（移交实现车道，非本轮边界；E15 归位须同步迁移其测试，不删测试） |
| B6 | minify/shrinkResource 未启用 → 压缩混淆验证面未建立（§3.3 登记） | 质量 | 启用时补生产注册/序列化/反射/资源保留验证 |
| B7 | 目标 Android/企微生产版本域未冻结（D1 单机实测不构成生产矩阵） | 范围 | P4 授权包绑定设备/企微版本集 |
| B8 | CAP-UPGRADE 升级/回滚链空实现（§5）——兼容升级链是 P3 原文要求项 | 能力 | 升级链六项核对闭合或 P6 明示接受首发新装-only |
| B9 | 生产部署面未交付：服务管理/开机自动恢复/健康探针编排/告警（P6 范围；/readyz 探针已存在） | 运维 | P6 发布评审交付操作手册 |
| B10 | 实机验收全 NOT_RUN：unsigned 预备件未经任何设备安装/联调（BUILD-RESULT 口径延续） | 验收 | P4 授权包获批后 S1-S3 演练 |

---

## 4. server/admin release 构建与依赖锁定（SBOM）

### 4.1 构建命令清单（可重复；G3.5 八产物重建沿用）

服务端（双平台，版本注入，命令=既有 build-server.py 口径）：
```
cd server
go build -trimpath -ldflags "-X cn.worktool.open/server/internal/admin.BuildVersion=<版本,打标签后注入,如 v0.1.0> -X cn.worktool.open/server/internal/admin.BuildRevision=<git-full> -X cn.worktool.open/server/internal/admin.BuildTime=<UTC-ISO>" -o worktool-server-<rev>-windows-amd64.exe ./cmd/server   # GOOS=windows GOARCH=amd64 CGO_ENABLED=0
go build …（同上）-o worktool-server-<rev>-linux-amd64 ./cmd/server              # GOOS=linux  GOARCH=amd64 CGO_ENABLED=0
```
既有 e1b98146 双产物（复用不重建）：windows `bfb678c3cba10c1d3cdc29b323408b7152402a87cfada75a8e6592109fc3eab6`（20,019,712 B）/ linux `96afcabd286ebb12a9b4e8c17a8a0f336444cea6acfbcaa5883f30fe995d6a37`（19,761,885 B），`deploy=NOT_RUN`。注意：本车道树 HEAD=d49b5bc 相对 e1b98146 仅 Android 资源改动，server 二进制零漂移 → e1b98146 产物哈希继续有效；G3.5 若在集成树重建则以新 commit 重出。

admin（零构建链静态面）：`admin/index.html + README.md + VERSION.json{sourceCommit}` 直接 zip（package-admin.py 口径）；生产伺服经 `-admin-ui <dir>` 挂载，**零 npm/零第三方运行时依赖**（THIRD-PARTY-NOTICES §管理端）。

运维配套：`cmd/wt-backup`（备份 CLI）随部署清单交付（BACKUP-RESTORE §1 成套件）。

### 4.2 依赖锁定与校验模式（本车道实测留档）

- Go：`server/go.mod` 钉死直接依赖 2 项（modernc.org/sqlite v1.34.4、gorilla/websocket v1.4.2，纯 Go 免 CGO 纪律）+ go.sum 锁定；校验模式 = 模块代理 + **GOSUMDB=sum.golang.org**（校验数据库模式，默认开启）+ `go mod verify` 本轮实测 **`all modules verified`**（`artifacts/server-go-mod-verify.txt`）；工具链 go1.25.1 windows/amd64（go.mod 声明 go 1.23，GOTOOLCHAIN=auto）
- Node：admin 无 package.json/无 lockfile（全仓核查无 package*.json）——node 仅作 UI 纯函数测试运行时（test/admin_ui_v3.spec.mjs 等直跑），当前运行时 v24.15.0；**无依赖锁定需求**（零第三方运行时依赖是构建事实而非豁免声明）
- Gradle：wrapper 钉版 8.7 + AGP 8.5.2 + Kotlin 1.9.24（libs.versions.toml），offline 解析（--offline 构建成功=锁面完整）

### 4.3 SBOM 导出（R6 F 增补项，全部留档 artifacts/）

| 面 | 文件 | 内容摘要 |
|----|------|---------|
| server 模块图 | `server-go-list-m-all.txt` | `go list -m all` 27 行（主模块+26 依赖：直接 2 + 运行时间接 13 + 仅测试图 11），尾部附 go 版本 |
| Android 运行时图 | `gradle-dependencies-releaseRuntimeClasspath.txt`（命令留档 `gradle-dependencies-command.json`，commit d49b5bc） | releaseRuntimeClasspath：kotlin-stdlib 1.9.24 / annotations 13.0 / kotlinx-serialization-json 1.6.3 / okhttp 4.12.0 / okio 3.6.0 / **eddsa 0.3.0** + 5 个内部模块；无新增依赖 |
| 许可证清单 | `docs/THIRD-PARTY-NOTICES.md` v2.0 交叉 | **交叉结论：一致**——Android 6 项运行时依赖与导出树逐项吻合（含版本）；Go 27 模块清单与 notices 全量覆盖（含 MPL-2.0 的 golang-lru/v2 声明义务、tzdata public domain 注记）。notices 中 eddsa 行"待下次 S1 重采合并进正式快照"注记——本次导出即完成该重采：**eddsa 0.3.0 实证在 releaseRuntimeClasspath**（W6 可据此撤销"待合并"注记，NOTICES 文件本轮不改：docs 根不属本车道写域） |

---

## 5. CAP-UPGRADE 空实行升级链覆盖核对（现状 vs V2 §十三.APK 段要求）

> 现状基线：FEATURE-SPECS.md CAP-UPGRADE 行（空实现/待定义：树内仅版本观测 `GET /api/v1/admin/server-version`（serverversion.go:31-36）+ hello clientVersion 落库（v2.go:453-457），无版本门控/APK 分发/回滚生产路径）+ 本车道新增核对。V2 §十三.APK 段原文要求六项核对：

| 检查点（V2 原文要求） | 现状 | 缺口/证据 |
|----------------------|------|----------|
| applicationId 一致 | 事实面已定：生产恒 `cn.worktool.open`；lab 为 `.lab` 跨包 | lab→生产=跨包新装（不同 applicationId 互不覆盖）；**生产首发后不得再改包名**（改即断升级链）——写入 B8 |
| versionCode 谱系 | versionCode=1（defaultConfig，lab/产品同源值）；无版本策略 | versionCode 只增策略未立（versionName 0.1.0）；正式发布须立单调递增纪律 |
| 签名谱系 | 候选 jks 指纹已公示（CERT-FINGERPRINT.txt）；**正式身份未指定（B1）** | Android 同包名升级必须同签名（SIGNING.md §3 丢失=无法升级）；旧包签名一致≠可保数据降级（V2 原文）——回滚策略不得依赖"换旧 APK" |
| 设备允许的降级机制 | 未实现：无 downgrade gate、无版本协商；服务端 robot registry 仅"旧二进制重启被标记拦截"降级围栏（robot_registry_runtime.go:22，依赖手工备份） | 降级须 root/adb（常规安装拒绝 versionCode 降级）；**未验证的卸载重装不能写作原位回滚**（V2 原文；R6-RELEASE-CLOSURE 退出门禁 4 同口径：journal v4 不允许仅降级旧 APK 当完整回滚） |
| 数据 schema 兼容 | 服务端：schema_migrations 事务性迁移 + wt-backup 快照保留 schema 集并按事务补齐（BACKUP-RESTORE §2）；端侧：SqliteJournalStore SCHEMA_VERSION=4（SqliteJournalStore.kt:425） | 端侧 journal v4 的降级兼容（v5→v4 数据回退）无实现无验证——升级链空实现主证 |
| Keystore 兼容 | AndroidKeystoreCredentialStore 存档（core:protocol-android）；配对身份 Ed25519 持久 seed | 卸载重装后 AndroidKeystore 键不可恢复（系统级）→ 重装=重新配对，账号/配对保留无证据（V2 原文"缺条件提前列阻断"）→ 已入 B8/B10 |

**结论**：CAP-UPGRADE 维持「空实现/待定义」，升级链六项中仅 applicationId/versionCode 事实面与备份工具（wt-backup，服务端侧）就位；签名谱系/降级机制/端侧 schema 回退/Keystore 重装兼容四项无实现无验证。首发若以"全新安装-only"放行，须 P6 发布评审明示接受并把本表列为已知限制（不得宣称支持原位升级/回滚）。

---

## 6. 验证与证据索引

| 证据 | 路径（`…\2026-11-13-wave3-r6-release-prep\`） |
|------|----------------------------------------------|
| unsigned APK 预备件 | `artifacts\worktool-release-unsigned-d49b5bc7.apk`（sha256 3db643b2…81e，2,128,802 B） |
| 构建命令/日志/结果 | `artifacts\release-unsigned-command.json` / `release-unsigned-build.log` / `RELEASE-UNSIGNED-BUILD-RESULT.json` |
| unsigned 验签实证 | `artifacts\release-unsigned-apksigner.log`（exit 1，DOES NOT VERIFY） |
| APK 包面 | `artifacts\release-unsigned-badging.log` |
| SBOM-server | `artifacts\server-go-list-m-all.txt` + `server-go-mod-verify.txt` |
| SBOM-android | `artifacts\gradle-dependencies-releaseRuntimeClasspath.txt` + `gradle-dependencies-command.json` |
| 构建驱动脚本（可复现） | `C:\Users\ivans\AI-Workspace\scratch\2026-11-13-wave3-r6-release-prep\build-release-unsigned.py`（+ verify-unsigned.py / export-deps.py） |
| W6 独立审计报告 | `C:\Users\ivans\AI-Workspace\zcode-WorkTool\deliverables\2026-11-13-production-delivery-v2\W6-AUDIT-W3R6-RELEASEPREP.txt`（总判定 PASS，7 审计点；F-A/F-B minor + F-C 口径，处置见 §8） |
| 车道树交付 | `docs\delivery\WAVE3-R6-RELEASE-PREP.md`（本文件同内容副本，提交 d49b5bc 之后） |

既有测试影响：本轮唯一代码改动为资源 xmlns 一行（§3.2），未动 gradle 配置/业务逻辑/测试 → 既有测试面零影响（lintVitalRelease 本身即新增生效的 release 门禁证据）；如后续车道合并要求，可补跑 `:app:testLabDebugUnitTest`。

## 7. 呈报裁决项（附最佳建议，D-DEL-2 纪律）

1. **DEC-4 落地确认**【建议：维持 unsigned 预备件+阻断清单现状，等你提供正式签名材料后一键转正】替代=现在指定本地候选 jks 为正式身份（代价：签名身份与你侧流程绑定前先行）；一键："维持预备件，签名材料稍后提供"。
2. **admin 测试回调面去留（§2 E13）**【建议：生产保留】合成探测不落库、需 admin 令牌、属运维诊断必需；替代=按最小面移除（代价：生产回调故障排查少一探针）；一键："回调测试面保留"。
3. **NodeTreeDebugActivity 处置（B5）**【建议：正式发布前移入 labDebug 源集或构建 flag 门控（实现移交后续车道）】现状风险低（exported=false、零上报）但违反 P3"移除任意点击入口"原文；一键："按建议在正式发布前移除"。

---

## 8. W6 独审处置记录（v1.1，2026-11-13）

- 审计结论：**PASS**（7 审计点全过；报告 `2026-11-13-production-delivery-v2\W6-AUDIT-W3R6-RELEASEPREP.txt`：改动面/unsigned 产物/差异表 14 项/排除账/阻断账 B1-B10/SBOM/CAP-UPGRADE 六项核对逐点复核，unsigned 哈希与 apksigner 拒签独立重跑一致）。
- **F-B（minor，清单完备性）→ 已修正**：补 E15 = LabPairingSigningIdentity.kt（main 源集 lab 配对 helper、编进 release、唯一非测试调用 labDebug LabPairingActivity.kt:132）入排除账，归 B5 需移除/归位组；处置方案（首选移入 labDebug 源集+测试同步迁移不删测试，备选构建期排除）与阻断级（B5，风险低=完备性归位）已写入 §2 E15；差异表 #6"全部在 labDebug 源集"绝对口径同步改为"除 E15 一处例外"；§3.4 B5 行同步扩为 E8+E15。
- **F-A（minor，证据链完备性）→ 已修正**：§3.2 补"首跑 fatal 日志未独立留档"如实口径注记（首跑/复跑共用日志文件名被成功跑覆盖；间接证据=基线拼写错误可 `git show e1b98146` 复现 + 修复后 lintVitalRelease PASS 留档），并重申硬边界：**后续任何门禁首跑失败一律独立命名留档、不得被成功运行覆盖**。
- **F-C（口径说明）→ 已更正**：§2 分类计数按审计实测口径载明：v1.0 原 14 项 = 已隔离 6 + 构建期排除 5 + 无需移除 1 + 需移除 1 + 需裁决 1（E4 双标计入已隔离）；v1.1 补 E15 后现账 **15 项 = 已隔离 6 + 构建期排除 5 + 无需移除 1 + 需移除 2 + 需裁决 1**。
- 本节与上述修正为纯文档处置（无代码/构建/产物变动；unsigned APK 及 artifacts 9 件原样有效，哈希不变）。
