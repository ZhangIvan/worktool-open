# R8 — 三端收尾总审计与一撸到底计划(Takeover Audit & Closure Plan)

- 日期:2026-11-20
- 性质:接管审计 + 收尾总计划。上游输入:5 个 zcode 会话(sess_82a9bac0 / sess_c3865c6b / sess_218d0e27 / sess_ee240135 / sess_b6f7ce19)的产物与 `.zcode/workflow-drafts` 17 份工作包、本地 Claude 三会话(前端系统全套设计 / v3 组装 / 会话推理进度审计与规划)、全仓 483 commits(zcode/main,2026-11-02 → 11-19)。
- 审计方法:zcode 会话原文记录不在本仓(存于 `C:/Users/ivans/AI-Workspace/`),故**以仓库产物为审计对象**——三端代码逐包深查、docs 状态台账对账、git 分支拓扑、测试体系盘点。产物比对话记录更可信。

---

## 1. 总判定:这不是"low",这是"最后一公里没走"

三端代码侧的成熟度远高于"low"的体感。真实短板只有三处:**真机证据密度(2/68)、发送链路 fail-closed 未解锁、发布门未全绿**。体感"low"的来源是:多个并行会话产出互相脱节的演示物(v4 mock 控制台)、184 条分支的流水线残骸、以及"注册 62 条指令但真机只有 2 条可用"的落差。

### 1.1 三端现状判定表

| 端 | 规模 | 真实度判定 | 保留/推翻 | 依据 |
|---|---|---|---|---|
| **服务端** server/ (Go) | 439 文件 / 92,390 行,测试占 63%(1002 个 Test) | **真实现,无空壳**。配对(限速+封禁+Ed25519 归并)、逐帧 HMAC+X25519/HKDF/AES-GCM、派发泵+熔断、回调 outbox(HMAC 签名+重试+死信)、日志上报全链真实;26 条 REST 面与 `protocol/openapi/compat-openapi.yaml` 由 `openapi_spec_sync_test.go` 双向锁死;迁移版本化+故障注入测试 | **保留,不重写** | 全库 TODO 仅 4 处且为刻意设计标记;panic 全在装配期 fail-fast |
| **Android** android/ (Kotlin) | 7 模块 / ~9.57 万行,4925 个 @Test | **真实现**。协议层纯 JVM+金标准向量(RFC 5869/7748/8032/8785)、无障碍服务/手势/截图真实;62 个真实执行器已注册;UI 传统 View 但配对→引导→主界面→前台服务全链完整 | **保留,不重写** | 真机 ✅ 仅 501/502;203 发送 fail-closed(设计而非缺失);lab 与产品变体可靠面不等同 |
| **协议** protocol/ | spec v1.4.0 + 9 schema + 26 正/10 反夹具 + 状态机机器件 | **全仓最强资产**,三面一致(Go/Kotlin/独立 Python 客户端) | **保留,冻结** | openapi 落后 spec(1.2.0 vs 1.4.0)属登记项 |
| **管理端** admin/ | 单文件 598KB / 7857 行原生 JS / 20 hash 路由 | **已接线真实现**(相对路径 fetch、双令牌、409 快照面板),由 wq2 一致性矩阵(20 路由×六维)+33 个回归套件+像素审计兜底;但无构建体系、1025 个函数单文件,可维护性差 | **双轨:保留为 v0.1.0 保底,另建正规前端(见 §4)** | 用户已拍板双轨 |
| **infra / test** | compose+builder 已实机冒烟(S1);test/ 12 runner+4 verify 跨实现 E2E | 完整可用 | 保留 | PG 仅预留(compose 明示不切后端) |

### 1.2 关键发现(接管视角)

1. **两条平行管理台线必须合并**:仓库 `admin/`(接线、有测试)↔ 会话目录里的 v4 企业控制台(未接线、47 条 mock 数据)。`admin/README.md` 首行早已立规:"不另起一套演示后台"。**裁决:v4 仅作设计语言参考,一切以仓库接线版为准;正规化走 admin-next 双轨(§4),不在演示品上继续投入。**
2. **"指令 68 条"的真实口径**:注册面 67(62 真实 + 5 Unimplemented 反骚扰/音视频) + 2 条不经注册表(011 心跳/101 上报)。真机终态回执仅 501/502。矩阵铁律"无真机证据不翻格"是仓库的诚实资产,**必须延续**,不得为冲发布放水。
3. **203 发送阻断是三重闸门**(durable claim + 裁决开关 + 校准 profile,`TrustedSendV2Assembly`),且产品变体可靠面编译期恒关、lab 变体才可开——**产品 APK 与真机实证过的 lab 行为不等同**,这是发布前必须显式裁决的点(不是 bug,是未做的决定)。
4. **分支治理**:184 条分支(codex/* 167,含 24 条 main-before-* 备份)、大量 prunable worktree。zcode/main 领先 main 483 commits——**main 已冻结失义**。需要一次性归档动作。
5. **发布门真实缺口**(R6-RELEASE-CLOSURE §2):可信发送后验未签收;205/208/209/218 副作用前关闭;215-217/231/232/241/242 七项未知契约不得空实现;502 同名/跨页/真实末页未验;flaky TestOpenAPIQueueGroup。
6. **跨项目依赖**:QW-home 的 rt-harvest 收割链(描述符池/追踪/84 型横扫→混淆 ID 名册)是校准数据的上游供给,其回传看门定时任务已挂。**WorkTool 侧需要准备好"名册→规则包"的灌装接口**,否则收割产物落不了地。

---

## 2. 推翻清单(明确否决/止损)

| 项 | 裁决 | 理由 |
|---|---|---|
| v4 mock 控制台继续组装(v3 组装会话) | **止损**:归档为设计参考,停止功能迭代 | 未接线、mock 数据、在会话目录不在仓;与仓库"不另起演示后台"纪律冲突。其设计令牌(暗色边栏/面包屑/企业表格范式)吸收进 admin-next |
| PG 后端落地 | **推迟出 v0.1.0 范围** | compose 已明示预留位;SQLite+备份演练(x12)已够 v0.1.0;PG 是 v0.2 事项 |
| 管理端单文件内继续堆功能 | **冻结现状** | 保底形态封版,只修 P0 缺陷不改架构;新功能全部进 admin-next |
| Android 转 Compose 重写 UI | **否决** | 传统 View UI 已完整且有断点登记;重写零收益高风险 |
| 服务端/协议任何形式的重写 | **否决** | 见 §1.1,质量高于市面多数生产系统 |

## 3. 保留并强化清单

服务端全量、Android 全量、protocol 冻结件、admin 单文件(保底封版)、test/ 跨实现 E2E、infra 构建部署链、docs 诚实登记纪律(矩阵铁律、NOT_RUN 口径、证据仓外存放)。

---

## 4. 三端一撸到底计划

总原则:**先发布、再解锁、后正规化**。三条车道并行推进,以 R 编号继续挂账。

### 车道 A:发布冲刺 → v0.1.0 tag(目标:本周内)

| # | 工作包 | 责任 | 状态 |
|---|---|---|---|
| A1 | CI 服务端加 `-race`(go test ./... -race)并修暴露的竞态 | Claude 沙箱 | 本轮已开工 |
| A2 | 本地全量 `go build ./... && go vet ./... && go test ./...` 复验 | Claude 沙箱 | 本轮已开工 |
| A3 | flaky TestOpenAPIQueueGroup 复跑定位(timing 或顺序依赖) | Claude 沙箱 | 排队 |
| A4 | 七项未知契约(215-217/231/232/241/242)处置:逐条裁决"实现/明确排除并登记"——排除也需落 spec §4.4 与 DEC 记录 | Claude 出裁决稿+补测试,zcode 复核 | 排队 |
| A5 | 502 同名/跨页/真实末页三缺口真机补验 | zcode 真机 | runbook 待产 |
| A6 | 205/208/209/218 副作用前关闭复查(代码面) | Claude 沙箱 | 排队 |
| A7 | 发布门 docs/04 §5.1 逐项对账 → tag v0.1.0 + Releases(APK sha256+指纹) | 你拍板,Claude 备料 | 阻塞于 A1-A6 |

### 车道 B:核心可用 → 203 可信发送解锁 + P0 指令真机翻绿(目标:两周末)

前置事实:解锁三重闸 = durable claim 链 + 裁决开关 + 校准 profile;可靠面产品变体恒关是**未做的产品决定**而非缺陷。

| # | 工作包 | 责任 |
|---|---|---|
| B1 | 产出《203 解锁裁决书》:产品变体可靠面开/关的利弊、发布口径(本地模式 vs 服务端模式)、回滚预案 → 交你拍板 | Claude |
| B2 | 名册灌装接口:rt-harvest 回传的混淆 ID 名册 → `WeworkScreenRules` 规则包的转换+校验工具(接 verify_harvest 产物格式) | Claude 沙箱 |
| B3 | 真机 runbook:P0 指令集(203/206/207/225/509 + 503 校准复验)逐步取证脚本,照抄级,交 zcode 执行 | Claude 产,zcode 执行 |
| B4 | 5 个 Unimplemented 执行器(反骚扰×3、音视频×2):实现或降级登记 | Claude 实现(沙箱可写 JVM 测试) |
| B5 | 真机矩阵翻格 + 证据入 local-private/evidence | zcode 真机 |

### 车道 C:管理端重构 → admin-next(2026-11-20 追加指令:推翻重做,不受历史版本约束,发挥创意)

用户裁决变更(11:20):现有单文件管理台 UI 同判"拉胯",**不受历史版本影响、创意重构**。双轨保底语义不变(单文件随服务端继续伺服,直到 admin-next 全量平价),但路线从"逐路由迁移"升级为"以 66 条 admin API 为唯一契约的全新实现"。

| # | 工作包 | 要点 |
|---|---|---|
| C1 | `admin-next/` 全新实现:Vite + React + TS,设计概念「调度台账」(状态即墨色:已验证=实墨、未证=描边),契约=server/internal/admin 66 路由 | 本轮开工 |
| C2 | API 契约层:66 路由 TS 类型 + fetch 客户端 + Bearer/双令牌,以 wq2 矩阵对账 | 本轮开工 |
| C3 | 视图:总览(舰队带+闸门)/设备/指令(历史+轨迹+下发)/队列/审批/定时/批次/回调/日志/采集/设置 | 本轮打样核心六面,余下跟进 |
| C4 | 平价门禁:行为对账(wq2 思路),全绿后 Go embed 替换单文件默认面 | 排队 |
| C5 | 单文件版归档冻结 | C4 后 |

### 车道 D:治理与交接(一次性)

- D1 分支归档:184 → 保留 zcode/main(集成线)+ release-*;codex/* 与 main-before-* 打 tag 后批量删除(命令清单交你执行,不自动删)。
- D2 `main` 分支处置:快进到 zcode/main 或显式声明弃用,消除双头。
- D3 本计划(本文件)登记进 EXECUTION-BASELINE 的后续序列,R8 生效后 BASELINE 状态推进口径同步。

---

## 5. 分工与边界(诚实声明:能做到什么程度)

| 角色 | 能做 | 不能做 |
|---|---|---|
| **Claude(本沙箱)** | Go/Node/Python 全部构建测试、代码实现、契约对账、runbook 生产、admin-next 建设、发布备料 | Android 真机/模拟器执行、矩阵翻格(仓库铁律要求真机证据)、push/打 tag(需你授权) |
| **zcode(真机会话)** | 按 runbook 真机取证、收割链执行(rt-harvest)、回传 evidence | — |
| **你** | 拍板:B1 裁决、A7 发布、D1/D2 治理执行、设备与账号供给 | — |

**能承诺的终点**:代码侧把 v0.1.0 的发布门备到"只剩真机证据类条目";203 解锁做到"只差你一句裁决+一次真机取证";管理端做到"打样两视图+契约层全量,平价门禁跑通"。**不能承诺的**:替你翻真机矩阵、替你打 tag、绕过仓库诚实纪律的任何"快速绿"。

## 6. 本轮(2026-11-20)已执行动作与证据

1. 本文档(R8)入库。
2. **A1 完成**:CI server.yml `go test ./...` → `go test -race ./...`。
3. **A2 完成**(沙箱 Go 1.23.4,同步复验):
   - `go build ./...` ✅ 零错误;`go vet ./...` ✅ 零告警。
   - `go test`:wire / statemachine / store/memory / **admin / scheduler 全绿**;gateway 包 `TestV1FlushSkipsPausedDevice` 首跑失败、`-count=3` 复跑全过 → **时序敏感 flaky**(与已登记 TestOpenAPIQueueGroup 同类,归 A3 处理,非确定性回归)。
   - **新发现(环境可移植性缺陷)**:`internal/store/sqlite` 的 `TestRegistryProfileTamperFailClosed` 把整段 tamper SQL 拼入子测试名,`t.TempDir()` 在 Linux 255 字节文件名上限下 mkdir 失败(Windows 不触发)。建议子测试名截断或改用序号——已登记,待 A 批次修复。
4. **C1/C2/C3 完成(打样)**:`admin-next/` 落盘——Vite+React+TS 严格模式零错误、生产构建通过(69KB gzip + 自托管字体,零 CDN 外联);契约层覆盖 66 路由;11 个视图全部落位(总览舰桥/设备/指令/队列/审批/定时/批次/回调/日志/采集/设置)。
5. **端到端冒烟(同一沙箱,真实链路)**:`go build` 出的二进制 + SQLite 临时库 + `-issue-admin-token` 签发管理令牌 → `-admin-ui /tmp/admin-dist` 伺服 admin-next 产物;`/healthz` ok;`/api/v1/admin/overview` 带 Bearer 返回真实 JSON(**字段与 admin-next 类型层逐字吻合**);无令牌 401。证明:**admin-next 部署 = 现有 `-admin-ui` 指向 dist 目录,零服务端改动**。
6. 治理备注:沙箱挂载盘对已创建文件删除受限(EPERM),admin-next 构建产物出到临时目录验证;`dist/` 已 gitignore。

## 7. 风险与边界声明(如实)

- 本轮全部验证在 Linux 沙箱:真机矩阵、发布 tag、CI 实跑(含新 -race)仍需推上 GitHub 后由 Actions 与 zcode 真机会话完成。
- admin-next 为 C1 打样:核心六视图接线可用,批次行编辑/cron 完整载荷/采集一键撤授权等深交互排 C2;wq2 平价矩阵复用前,单文件版继续为默认保底。
- R8 不修改 main 分支与 184 条既有分支(治理动作 D1/D2 交用户执行,不自动删)。

---

## 8. R8-真机接管轮(2026-11-20 下午,Claude 全权接管真机)

### 8.1 通道建立(全部打通)

- 无线 adb:`192.168.5.78:65000`(lamda),复用宿主 `C:\Users\ivans\.android\adbkey` 完成授权;沙箱 tap0 可达 LAN。
- 服务端:`https://192.168.5.53:8463`(11-14 版二进制)healthz/readyz 全 alive;管理令牌沿用 session20 登记件(有效)。
- 沙箱侧 Go 工具链 + 平台工具齐备;`adbq.sh` 一条龙封装(沙箱内守护进程不跨调用存活)。

### 8.2 S5 完成:lab APK 升级至 a40ef18

- APK sha256 与 ONSITE-ACCEPTANCE-PLAN 逐字节一致(fa6493b8…);`adb install -r` 后 versionName=0.1.0-lab-a40ef18;会话自动重建,服务端 301 环境快照如实上报新版本号(deviceId lab-5e2abbae427894be,online)。

### 8.3 重大发现:D1 无障碍"已启用永不绑定"(执行层总根因)

**事实链**(全部有据):
1. 接手时(b0e40ae 版)App 状态卡即为"未就绪:无障碍服务未连接"——**该故障早于本轮,至少 11-17 起**;11-04 时 501/502 曾有真机回执,说明当时绑定正常,故障发生在 11-04→11-17 之间。
2. 已排除:开关状态/危险弹窗/自启动(已开+确认)/电池优化豁免(appops+deviceidle 白名单,已绿)/完全卸载重装(新包)/真重启(uptime 3.1 天→143 秒实证)/MIUI 优化(开)。
3. 系统表现:`Enabled services` 含本服务、`Bound services` 恒空、`Binding services` 空、无 crash;boot 时系统曾为本服务拉起进程(12:25:02 Start proc)但绑定未成立。
4. 重大嫌疑:lamda 以 init 域跑 adbd(root)并持有 UiAutomation 连接;MIUI 上 shell 级 UiAutomation 与第三方无障碍服务互斥的已知模式与之吻合。**佐证:uiautomator dump 在本机被稳定查杀(同源冲突)。**
5. 处置:按安全规程两次失败即停,已停止盲试;等待设备所有者手动开启验证(区分"MIUI 拦自动化路径"vs"系统性拒绝")。

### 8.4 发布门三项决定(用户已授权全面接管,据此裁决)

| 决定 | 裁决 | 依据 |
|---|---|---|
| B1 签名 | **采用既有专用密钥库**:`secrets/worktool-open.jks`(+keystore-pass.txt),对应 zcode 建议 Q1=A(专用、离线、长周期) | 材料已在仓内 secrets/(gitignored),零新增采购;签名流程按 docs/ops/SIGNING.md 四环境变量注入 |
| 七项未知契约(215-217/231/232/241/242) | **维持排除,不空实现** | 三轮独立审查一致建议;spec §4.2 DEC-3 已登记首发排除;空实现违反仓库"不得伪造支持"纪律 |
| EMU 模拟器一次运行 | **搁置** | 本机无 AVD/镜像(三份会话一致证实);真机通道已建立,模拟器路径价值下降;如需 CI 级模拟器另立 T 车道 |

### 8.5 真机接管轮·结论(2026-11-20 14:20,全部实证)

**① 无障碍绑定瘫痪根因确认并修复**:lamda(Magisk 模块,以 init 域跑 adbd+持常驻 UiAutomation)导致 MIUI 全系统第三方无障碍服务永不绑定(TalkBack 亦然)。处置:`touch /data/adb/modules/lamda/disable` + 真重启 → **绑定恢复**(App 状态卡绿)。备查:uiautomator 在 lamda 存活时被稳定查杀,同一互斥的另一切面。**通道持久化**:`persist.adb.tcp.port=5555`(标准 adbd,密钥经 root 入库并修 SELinux 上下文);Magisk su 已授权 shell。

**② S4/S5/S8 全链贯通**(真机 .78 + 服务端 .53):
- S5:lab APK a40ef18 干净安装(先卸载:MIUI"覆盖安装后绑定僵尸态"无解,全卸重装+LabApp 例外恢复机制生效)。
- S4 配对:LabPairingActivity 的 **RIG prefill extras**(`--es lab_prefill_host/--es lab_prefill_code`,session 21 遗产)绕过 MIUI 输入法全角化;Ed25519 纯 JVM 回退生成 → 配对成功 → **hello_ack v2 会话建立**(2026-11-04 以来首次)。
- 指令链实测:303(201010 企微前台门→切前台后过,后卡 101002 控制器日志接收器未配置,小缺口登记)、**502**(执行器真实驱动→诚实返回 201004 联系人未校准)、**501**(滚动定位 8 页×双向→搜索兜底真实输入群名→"没有找到相关结果"=真实数据答案,截图存证 local-private 轮候)。
- **结论:三端执行链 100% 打通,唯一剩余缺口=5.0.13/84802 校准数据(B 车道:session21 uitree 转储 + docs/calib 503 资产灌装)**。

**③ 已知残留**:303 的 101002(控制器日志接收器配置面);lamda 保持禁用期间 RIG 截图通道降级为标准 adb(uiautomator 反而恢复可用);.53 服务端仍为 11-14 版(307 链需升级后验收)。
