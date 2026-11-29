# 产品变体采集校准档案（Capture Profile）：评审、生成与带档案构建

- 版本：v1.0（2026-11-28）；负责人：维护组（采集线）
- 适用：Android **产品变体** `debug` / `release`（包名 `cn.worktool.open`）。`labDebug` 不走本流程（它有自己的验收装配位 `LabCaptureProfile`，注入目录永不挂到 labDebug）。
- 代码：`android/app/src/main/java/cn/worktool/open/app/ProductCaptureProfileProvider.kt`（接口）、`WorkToolApp.kt`（装载点）、`BundledCaptureProfiles.kt`（设备入口，**语义未改**）；装配位三形态：`src/captureProfileOff/`（默认恒 null）/ 生成目录（有提供者）/ `src/labDebug/`（恒 null）；Gradle 注入口 `android/app/build.gradle.kts`（`worktoolCaptureProfile`）；生成器 `scripts/release/gen-capture-profile.py`；模板 `android/app/capture-profile-template/`。

## 0. 先读这一段：这是安全边界

> **带档案的产品包 = 具备读取消息正文的前提。**
> 不带档案时，产品里没有任何采集校准材料，`BundledCaptureProfiles.materialSource` 恒为 null，会话页面的消息正文在设备上**永远不会被读取**。
> 带档案后，只有「目标企微版本精确匹配 + 档案在有效期内 + 服务端为该会话建了授权 + 用户在设备上对本机明确同意」四个条件同时成立，设备才会读取**批准范围内**（页面显示标题类 + roomType）会话页面的**入向纯文本**并加密上报。
>
> 因此：**正式启用前必须由项目所有者逐字段评审档案 JSON 并登记（§5）。任何构建都不得把样例 JSON（`signedBy=sample-signer`）原样用于正式包。** 档案有效期上限默认 366 天，到期自动失效；续期 = 重新评审。

## 1. 机制与不变量（默认为什么是关的）

| 事实 | 保障方式 |
|---|---|
| 不带 `-PworktoolCaptureProfile` 的构建**不编译任何提供者** | 提供者实现不在源码树里，只存在于生成器输出的目录；Gradle 只在属性非空时把该目录加进 debug/release 的 Kotlin 源集 |
| 装配位默认恒 null | `src/captureProfileOff/…/ProductCaptureProfileAssembly.kt`：`injected=false`、`materialSource()=null`，不读资源/环境变量/文件。与注入目录里的「有提供者」形态**同 FQN**，二选一挂载（沿 `ReliablePlaneAssembly` 先例：Kotlin/AGP 源集是叠加式的，同 FQN 双源集 = Redeclaration） |
| `materialSource` 默认恒 null | `WorkToolApp.onCreate` 只做 `materialSource = 装配位.source(this)`，默认形态给的是 null |
| 设备入口语义不变 | `BundledCaptureProfiles` 除注释外零改动：`loadWith` 仍是唯一实现、生产常量 `reviewed` 仍为 null、没有任何「无条件启用」路径；材料仍要过描述档键集/目标版本/复核记录哈希/有效期/签署的全部校验 |
| labDebug 不受影响 | 注入目录永不挂到 labDebug；lab 用 `src/labDebug` 的恒 null 形态 + `LabCaptureProfile`；labDebug 清单叠加层用 `tools:replace="android:name"` 把 Application 改为 `LabApp`（合并后的清单实测 application = LabApp），`WorkToolApp` 不运行 |
| 配置期响亮失败 | 属性被显式设为空值（如 shell 变量未设置导致的 `-PworktoolCaptureProfile=`）/ 目录不存在 / 没有 `.kt` / 不是档案目录（没有提供者实现与装配位有提供者形态——例如误指向 `src/captureProfileOff`）/ 指向模板目录 → Gradle 配置期报错，**绝不静默回落成「不带档案」**（那会让一个本应带档案的构建悄悄变成不带） |
| 模板目录永不参与编译 | `android/app/capture-profile-template/` 在 `src/` 之外；Gradle `finalizeDsl` 断言任何源集的 java 源目录都不落在它里面 |
| 单测锁 | `src/test/…/ProductCaptureProfileWiringTest`（两种构建都跑）：编译进来的装配位形态与编译进来的提供者实现一致、清单接线；`src/testCaptureProfileOff/…/ProductCaptureProfileDefaultTest`（仅默认构建编译）：`injected=false`、`materialSource` null、`loadWith(null)` → MISSING；`src/testCaptureProfile/…/ProductCaptureProfileInjectedTest`（仅带属性构建编译）：生成档案走生产装配到 READY、版本/有效期拒绝、材料-签署-结构绑定、孤儿档案包回落到未校准资产的回归。另有既有的 `BundledCaptureProfilesOverrideTest`（两种构建都跑）锁 `loadWith(null)` → MISSING |

## 2. 准备材料（档案 JSON 每个字段从哪来）

输入模板与样例：`android/app/capture-profile-template/profile.example.json`（企微 5.0.13(84802)、标题「群聊(4)」、roomType 3；结构常数与证据哈希取自仓库内真机净化夹具）。以 `_` 开头的键是说明，会被忽略；其余键严格校验，**未知键即报错**。

### 2.1 `target`：目标企微版本
- `packageName` 只能是 `com.tencent.wework`（代码常量 `WETARGET_PACKAGE`）。
- `versionName` / `versionCode`：设备上 `adb shell dumpsys package com.tencent.wework | grep -E "versionName|versionCode"`。必须**精确等于**设备安装的版本——差一个版本号，设备就报「已安装版本与审核材料不匹配；采集关闭」（VERSION_MISMATCH）。
- 描述档 `message-text-original-profile.json` 的 `target` 由此生成；描述档字节的 sha256 就是档案哈希（§6 的 `profileHash`）。

### 2.2 `scope`：会话标题与 roomType
- `title`：采集范围用的是 **display_title_class**——绑定的是**进入会话后页面顶部显示的标题**，不是会话列表里的群名。未命名群进入后显示「群聊(N)」（N = 当前成员数），所以样例是「群聊(4)」；成员数一变标题就变 → 必须重新评审。非空、≤ 1024 UTF-8 字节。
- `roomType`：1..4，必须与 `structure.roomType` 一致（样例 3 = 内部群；口径以服务端与夹具为准）。
- 两个旗标 `allowVisibleSnapshots` / `allowSameTitleRooms` 由生成器固定为 `true`（App 校验器要求两者为 `true`）。

### 2.3 `structure`：RoomPageStructure（校准读取结构）
设备读取会话页面的「结构常数」，**全部来自真机取证，不得凭推断填写**：
- 来源：lab 变体的结构探针（`LabStructureSnapshotReceiver`，输出不含任何文本）或 `uiautomator dump` 经 `test/calib_sanitize.py` 净化的夹具。已入库参考：`android/app/src/test/resources/capture/wecom-5_0_13-84802/README.md`（两种入向骨架的实证表）。
- 样例值（企微 5.0.13）的含义：列表 `android.widget.ListView`（只支持 ListView / RecyclerView）；气泡外层 `android.widget.RelativeLayout`；机器人行 `inboundMarkerClass=android.view.ViewGroup`、`bodyDepth=1`；真人行 `inboundAvatarClass=android.widget.ImageView`、`bodyDepthWithAvatar=3`；标题节点 `displayTitleClass=android.widget.TextView`、`titleDepth=11`、`displayTitleId=o6j`；`windowStateEventIgnoresClass=true`（MIUI 上会话窗口不发带 Activity 类名的窗口状态事件，靠列表容器 2048 事件触发）；`nonConversationWindowClasses=["WwMainActivity"]`（已知不是会话页面的窗口类名短名排除集——把企微拉到前台时首页的窗口状态事件会先到并占掉一次性快照额度，2026-11-28 真机实证；只在开关为 true 时允许配置，生成器会拒绝死配置）；遍历预算 `maxDepth=32`（真实树深 21）、`maxNodes=4096`、`maxRows=100`、`maxChildren=200`。
- 生成器拒绝：与 scope 不一致的 roomType、不受支持的列表类、合成草稿结构（`RoomPageStructure.SYNTHETIC_UNCALIBRATED`）、头像类与正文深度只填一个、预算 < 1，以及三条「装配能 READY 但设备永远采不到」的组合：`maxDepth < titleDepth`（遍历到不了标题节点）、`titleUtf8Budget` 小于标题字节数、标题本身就是 `placeholderTexts` 里的占位文本。

### 2.4 `evidence`：三份证据哈希从哪来
复核记录要登记三份**互不相同**的 sha256：

| 哈希 | 是什么 | 怎么得到 |
|---|---|---|
| `descriptorSha256` | 描述档字节的 sha256 | 生成器按目标版本算出并打印（不需要手填；可选填入 `evidence.descriptorSha256` 做交叉核对，不一致即报错） |
| `pageEvidenceSha256` | **页面证据**：证明结构常数来自真实页面的那份净化证据 | `sha256sum <文件>`。样例 = `group-chat-incoming-human-structure-probe.txt`（真人入向页结构探针） |
| `roomReaderEvidenceSha256` | **读取器证据**：读取器按该结构能读出入向行的净化夹具 | `sha256sum <文件>`。样例 = `group-chat-incoming-robot-reply-sanitized.xml` |

填写 `evidence.pageEvidenceFile` / `evidence.roomReaderEvidenceFile`（相对仓库根）时，生成器会**重新计算文件的 sha256 并与填写的哈希比对**，不一致即报错——这是防「哈希抄错 / 证据被换」的机械检查。占位哈希（全零、短周期循环、`todo` 等）、大写 hex、两份相同都会被拒绝。

### 2.5 复核记录（review record）与签署（sign-off）的含义
- 复核记录 `message-capture-review-<profileId>.json`：声明「这份描述档（哈希）、这两份证据（哈希）、这个安装版本、这个有效期、这个审批范围」是一个整体。设备上 `CaptureProfileRegistry.install` 会重算描述档与复核记录的哈希并逐项比对。
- 签署 `CalibrationProvenanceSignOff`：把 profileId、描述档哈希、复核记录哈希、读取结构（RoomPageStructure 快照）四者**绑定**在一起。`signedBy` / `signedAt` / `version` 是本地声明的元数据，**不是密码学签名**——它表达的是「谁、何时评审了这份材料」。
- `signOff.signedBy`：评审者标签（非空、≤ 128 UTF-8 字节）。设备装配时它作为 `review()` 的评审者参数、并参与签署对象的身份比较；**设备审计日志只记 profileId / 事件 / 时间，不记这个标签**——「谁评审了」的证据在登记记录（§5），不在设备上。**样例里的 `sample-signer` 是占位身份**，正式档案必须写真实评审者。
- `signOff.signedAt`：必须 ≤ `validFrom`；设备上若签署时刻晚于当前时钟，档案不可激活（防「未来签署」）。
- `profileId`：`[A-Za-z0-9_.:-]{1,128}`；`lab-` 前缀被生成器拒绝（lab 验收身份不得进产品）；含 `:` 的也被拒绝（复核记录文件名 `message-capture-review-<profileId>.json` 在 Windows 上会变成备用数据流）。它同时是服务端授权的键之一，一旦用于正式授权不要再改。

### 2.6 `validity`：有效期
- 设备只在 `validFrom <= now < expiresAt` 时允许激活；到期后档案变 INVALID（采集关闭），需要**重新评审**、重新生成、重新构建。
- 生成器规则：`signedAt <= validFrom < expiresAt`；默认上限 366 天（`--max-validity-days` 可调，但放宽上限不等于免评审）；已过期的输入直接报错。建议按发布节奏给 90 天。
- 时间写带时区的 ISO-8601（如 `2026-11-28T00:00:00Z`）或 epoch 毫秒；无时区的写法会被拒绝。

## 3. 生成

```bash
# 0) 生成器自测（纯标准库；生成/确定性/哈希/转义 + 负例 + 生成器常量与 App 源码逐字比对；已在 .github/workflows/android.yml 里跑）
python3 scripts/release/gen-capture-profile.py --selftest

# 1) 复制模板并逐字段改成已评审的值（不要直接用样例）
mkdir -p local-private/capture-profiles/<profileId>
cp android/app/capture-profile-template/profile.example.json local-private/capture-profiles/<profileId>/profile.json

# 2) 生成（输出目录放在 local-private/ 下——它随 APK 一起决定了安全边界；该目录已被 .gitignore 排除）
python3 scripts/release/gen-capture-profile.py \
  --input local-private/capture-profiles/<profileId>/profile.json \
  --out   local-private/capture-profiles/<profileId>/gen
```

输出：

```
<out>/kotlin/ReviewedCaptureProfileProvider.kt              交给 Gradle 的唯一源文件（提供者 + 装配位「有提供者」形态）
<out>/material/message-text-original-profile.json           描述档（与 Kotlin 内嵌字节逐字节相同，便于离线 sha256sum）
<out>/material/message-capture-review-<profileId>.json      复核记录
<out>/PROFILE-SUMMARY.json                                   哈希/有效期/签署者一览（登记用）
```

- 同一输入 → 逐字节相同的输出（无时间戳）。重新生成后 `diff -r` 应无差异。
- **样例身份默认被拒绝**：`profileId` 以 `sample-` 开头或 `signedBy=sample-signer` 时生成器报错（§0 的机械门禁）。只有验收/演练才加 `--allow-sample-identity`；正式包必须用真实的档案 ID 与签署者。
- `structure.nonConversationWindowClasses: null` 与缺省等价（空排除集）；其余类型不合法即报错。样例身份判定不分大小写、忽略首尾空白。
- `structure.nonConversationWindowClasses` 不得含已评审的会话页面类（`MessageListActivity` 等，按类名识别的分支先于排除集，是死配置），生成器会拒绝。
- 生成器会先把 App 侧会做的形状校验（`MessageCaptureReviewValidator` / `CalibrationProvenanceSignOff` / `CaptureProfileRegistry` / `OriginalApkTextTreeProfile.supportsList` / `BundledCaptureProfiles.descriptorAvailability`）在生成前做一遍，任一不满足即报错、不落任何文件——不要生成一份「到设备上才发现装配被拒」的档案。生成器镜像的几个 App 常量（算法名、源哈希、目标包名）每次生成前都与 App 源码逐字比对——落地时就抓到过一次手抄少一位的源哈希（那种档案到设备上会被判 INVALID）。
- **为什么把材料以 JSON 字面量嵌在 Kotlin 里，而不是打成 assets**：(1) 一个源文件就是完整档案，评审者只看一份文本；(2) 描述档/复核记录的字节在生成时就确定、哈希随之确定，设备侧仍按字节重算校验；(3) 不需要给 debug/release 再接一套 assets 源目录，也没有「主 APK 里未校准描述档被覆盖/被读到」的歧义。代价：材料在 dex 里是字符串常量（`unzip -p <apk> 'classes*.dex' | grep -a -c '<profileId>'` 可见；注意 debug 包是多 dex），不能像 assets 那样单独替换——这正是要的（替换 = 重新生成 = 重新评审）。

## 4. 构建带档案的产品包并核验

```bash
cd android
PROFILE=<仓库根>/local-private/capture-profiles/<profileId>/gen/kotlin

./gradlew assembleDebug   -PworktoolCaptureProfile=$PROFILE
./gradlew assembleRelease -PworktoolCaptureProfile=$PROFILE   # 签名四项环境变量见 docs/ops/SIGNING.md；缺省产 unsigned 包
# 也可用环境变量：export WORKTOOL_CAPTURE_PROFILE=$PROFILE

# 针对生成提供者的单测（只在带属性时编译，8 例；核心是「走生产装配到 READY」）
./gradlew :app:testDebugUnitTest -PworktoolCaptureProfile=$PROFILE --tests '*ProductCaptureProfile*'
```

相对路径按 `android/` 解析。**未设置**属性与环境变量 = 普通构建（不编译任何额外源码）；**显式给出空值**（典型：`-PworktoolCaptureProfile=$PROFILE` 而 `$PROFILE` 没设置）会在 Gradle 配置期报错，不会被当成普通构建——请据报错修正变量，不要靠「构建成功了」判断带没带档案，以产物核验为准。

产物核验（三条都做）：

```bash
APK=app/build/outputs/apk/release/app-release-unsigned.apk     # 或 app/build/outputs/apk/debug/app-debug.apk
# ① 提供者类在 dex 里（debug 包是多 dex，务必用 classes*.dex；默认构建的同一命令应输出 0）
unzip -p $APK 'classes*.dex' | grep -a -c 'Lcn/worktool/open/app/ReviewedCaptureProfileProvider;'
# ② 进程入口已注册
$ANDROID_SDK/build-tools/<ver>/aapt dump xmltree $APK AndroidManifest.xml | grep -A8 'E: application' | grep 'android:name'   # cn.worktool.open.app.WorkToolApp
# ③ 登记用的 APK 指纹
sha256sum $APK
```

撤销：不带属性的构建覆盖安装 = 采集关闭（产品包里没有任何材料）。

## 5. 登记（正式启用前，所有者评审）

每次正式启用，把以下内容作为一个「启用记录」存入 `local-private/capture-profiles/<profileId>/`（不入库；`local-private/` 已被 `.gitignore` 排除），并在所有者处留一份摘要：

| 项 | 值的来源 |
|---|---|
| 档案 JSON 与其 sha256 | 输入文件；`PROFILE-SUMMARY.json` 的 `sourceJsonSha256` |
| profileId / 目标版本 / 标题 / roomType | `PROFILE-SUMMARY.json` |
| 三份证据哈希与证据文件路径 | `PROFILE-SUMMARY.json` 的 `hashes`；JSON 的 `evidence.*File` |
| 有效期、签署者、签署时刻 | `PROFILE-SUMMARY.json` 的 `validity` / `signOff` |
| 生成目录 `kotlin/` 的 sha256 | `PROFILE-SUMMARY.json` 的 `files.kotlinSha256` |
| APK 文件名与 sha256 | `sha256sum <apk>` |
| 评审结论（谁、何时、依据） | 所有者书面结论 |

到期或撤销后：删除服务端授权 → 设备侧授权失效；需要继续采集就重新评审一份新档案。

## 6. 与服务端授权的衔接

设备档案只是前提之一。服务端还要为该会话建授权（`POST /api/v1/admin/message-observations/grants?target=<设备>`，先 `GET …/grants/context?target=` 取当前所有者/回调绑定）。授权体里的 `profileId`、`profileHash`（= 描述档 sha256）、`appVersion`（`5.0.13(84802)` 形式）、`title`、`roomType`、`scopeKind` 必须与 `PROFILE-SUMMARY.json` 一致——`ActiveCaptureProfile.reviewFor` 逐项比对，任一不同设备报「采集授权拒绝: review-mismatch」。之后还要设备主界面「明确同意此范围」。

## 7. 本次落地时的验证记录（2026-11-28，沙箱）

见提交说明与交付报告；要点：默认 `assembleDebug` / `assembleRelease` 成功且 dex 中提供者类 0 处；带样例档案的 `assembleDebug` / `assembleRelease` 成功且 dex 中提供者类存在；`ProductCaptureProfileDefaultTest` + `ProductCaptureProfileWiringTest` + `BundledCaptureProfilesOverrideTest`（默认构建）与 `ProductCaptureProfileInjectedTest` + `ProductCaptureProfileWiringTest`（带档案构建）全部通过；labDebug 清单合并后 application = LabApp，`LabCaptureProfileTest` 等既有测试通过；生成器 `--selftest`（检查数与负例数以脚本输出为准；2026-11-28 晚：36 项检查 + 49 个负例），另对 14 条规则做了「删掉规则看自测是否变红」的变异抽查，全部变红。

## 8. 已知边界

- 采集只在**配对当次的加密会话**内可用，应用重启后需重新配对（既有设计，见 `SessionRuntime` 冷恢复说明）；每次重新配对后旧授权对设备不可见，需重新建授权。
- 一个产品包只装**一份**档案：一个目标版本、一个标题类 + roomType。多会话/多版本需要多份档案时，扩展提供者为列表——不改动本机制的默认关闭语义。
- 样例 JSON 的证据哈希绑定的是仓库内净化夹具；正式档案必须换成当次取证的证据文件。
- 本机制的「签署」是本地声明的评审元数据，不是密码学签名；防伪靠的是哈希绑定 + 所有者评审登记 + APK 指纹。
