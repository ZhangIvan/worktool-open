import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

/*
 * app 模块（T1.2）：壳工程 + 空引导页。
 * 包名 cn.worktool.open（ADR-04，docs/00 §ADR）。
 * Release 签名按 docs/ops/SIGNING.md §2 从环境变量注入（WORKTOOL_* 四项齐备才启用，
 * 缺失则产 unsigned APK / CI 跳过 assembleRelease）——密钥文件绝不入库（G13）。
 * C-7 修复（docs/04 §8，W-M4）：WORKTOOL_STORE_FILE 解析规则 = 绝对路径按原样；
 * 相对路径按【仓库根】（android/ 的上一级）解析——SIGNING.md §2 的
 * `secrets/worktool-open.jks` 即仓库根相对形态。旧实现 rootProject.file() 相对
 * android/ 解析成 android/secrets/（不存在）→ 签名构建必然失败。
 */
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

val wtStoreFile: String? = System.getenv("WORKTOOL_STORE_FILE")
val wtStorePassword: String? = System.getenv("WORKTOOL_STORE_PASSWORD")
val wtKeyAlias: String? = System.getenv("WORKTOOL_KEY_ALIAS")
val wtKeyPassword: String? = System.getenv("WORKTOOL_KEY_PASSWORD")
val hasReleaseSigning = !wtStoreFile.isNullOrBlank() && !wtStorePassword.isNullOrBlank() &&
    !wtKeyAlias.isNullOrBlank() && !wtKeyPassword.isNullOrBlank()

// Explicit candidate identity is display metadata only. Keep ordinary builds byte-compatible
// in version naming; never accept arbitrary text in manifest/build configuration.
val worktoolCandidateRevision: String? = providers.gradleProperty("worktoolCandidateRevision").orNull?.also {
    require(it.matches(Regex("[0-9a-fA-F]{7,40}"))) {
        "worktoolCandidateRevision must be 7..40 hexadecimal characters"
    }
}?.lowercase()

// 产品变体「已评审采集校准档案」构建期注入口（2026-11-28）：-PworktoolCaptureProfile=<目录>（或环境变量
// WORKTOOL_CAPTURE_PROFILE）非空时，把该目录作为额外的 Kotlin 源目录挂到 debug/release（替换默认的
// src/captureProfileOff 恒 null 形态；目录内容由 scripts/release/gen-capture-profile.py 生成），并给 testDebug
// 挂上针对生成提供者的单测；未带属性 = 不编译任何额外源码，BundledCaptureProfiles.materialSource 恒为 null。
// labDebug 永远不挂（lab 用自己的 LabCaptureProfile 验收装配位，避免双份）。
// 配置期响亮失败：显式给出但为空（如 shell 变量未设置导致的 -PworktoolCaptureProfile=）/ 目录不存在 / 不含 .kt /
// 不是档案目录（没有提供者实现与装配位有提供者形态）/ 指向模板目录——一律不静默回落到「未注入」
//（那会让一个本应带档案的构建悄悄变成不带）。流程与安全边界：docs/ops/CAPTURE-PROFILE.md。
val captureProfileTemplateDir: File = File(projectDir, "capture-profile-template")
val captureProfileRequest: String? = listOfNotNull(
    providers.gradleProperty("worktoolCaptureProfile").orNull,
    providers.environmentVariable("WORKTOOL_CAPTURE_PROFILE").orNull,
).firstOrNull()

val productCaptureProfileDir: File? = captureProfileRequest?.let { raw ->
    if (raw.isBlank()) {
        throw GradleException(
            "worktoolCaptureProfile / WORKTOOL_CAPTURE_PROFILE 被设置为空值：要么不设置（= 不带档案的普通构建），" +
                "要么给出 scripts/release/gen-capture-profile.py 输出的 kotlin/ 目录",
        )
    }
    val dir = File(raw.trim()).let { if (it.isAbsolute) it else rootProject.projectDir.resolve(it) }.canonicalFile
    if (!dir.isDirectory) {
        throw GradleException("worktoolCaptureProfile 指向的目录不存在: $dir（相对路径按 android/ 解析）")
    }
    val template = captureProfileTemplateDir.canonicalFile
    if (dir == template || dir.path.startsWith(template.path + File.separator)) {
        throw GradleException(
            "worktoolCaptureProfile 不能指向模板目录 $template：它是生成器的输入，先用 " +
                "scripts/release/gen-capture-profile.py 生成档案目录",
        )
    }
    val kotlinSources = dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    if (kotlinSources.isEmpty()) {
        throw GradleException("worktoolCaptureProfile 目录下没有任何 .kt 文件: $dir（应指向生成器输出的 kotlin/ 子目录）")
    }
    // 必须真的是一份档案目录：生成器只产出一个 ReviewCaptureProfileProvider.kt，正文（去掉注释后）同时有
    // ProductCaptureProfileProvider 的实现、object ProductCaptureProfileAssembly 与 `const val injected: Boolean = true`。
    // 守卫按「形态」而不是注释里的词——纯子串匹配能被一句 KDoc 满足（2026-11-28 独立审计：captureProfileOff
    // 此前被拒只是因为它的注释碰巧没写这个词；放过 = 带属性的构建悄悄变成不带档案，而 assembleRelease 不跑注入测试）。
    if (kotlinSources.size != 1 || kotlinSources.single().name != "ReviewedCaptureProfileProvider.kt") {
        throw GradleException(
            "worktoolCaptureProfile 目录必须恰好包含生成器产出的一个 ReviewCaptureProfileProvider.kt: " +
                kotlinSources.joinToString(", ") { it.name },
        )
    }
    /**
     * 去掉 Kotlin 注释（块注释可嵌套、整行与行尾的行注释）；字符串字面量（含原始字符串）里的注释起始序列原样保留。
     *（本注释里不能出现块注释起始符：Kotlin 块注释可嵌套，会把后面的代码一起吞掉。）
     * 用途：档案目录的形态判定只看代码，不看注释——否则一句行尾注释就能满足守卫（2026-11-29 独立审计）。
     */
    fun stripKotlinComments(src: String): String {
    val out = StringBuilder()
    var i = 0
    while (i < src.length) {
        val c = src[i]
        val n = if (i + 1 < src.length) src[i + 1] else ' '
        when {
            c == '/' && n == '/' -> while (i < src.length && src[i] != '\n') i++
            c == '/' && n == '*' -> {
                var depth = 1
                i += 2
                while (i < src.length && depth > 0) {
                    if (src[i] == '/' && i + 1 < src.length && src[i + 1] == '*') { depth++; i += 2 }
                    else if (src[i] == '*' && i + 1 < src.length && src[i + 1] == '/') { depth--; i += 2 }
                    else i++
                }
            }
            c == '"' && src.startsWith("\"\"\"", i) -> {
                val end = src.indexOf("\"\"\"", i + 3)
                val stop = if (end < 0) src.length else end + 3
                out.append(src, i, stop)
                i = stop
            }
            c == '"' -> {
                out.append(c)
                i++
                while (i < src.length && src[i] != '"') {
                    if (src[i] == '\\' && i + 1 < src.length) { out.append(src[i]); i++ }
                    if (i < src.length) { out.append(src[i]); i++ }
                }
                if (i < src.length) { out.append('"'); i++ }
            }
            else -> { out.append(c); i++ }
        }
    }
    return out.toString()
    }
    val kotlinCode = stripKotlinComments(kotlinSources.single().readText())
    val hasForm = listOf(
        Regex(""":\s*ProductCaptureProfileProvider\b"""),            // 提供者实现
        Regex("""\bobject\s+ProductCaptureProfileAssembly\b"""),     // 装配位
        Regex("""const\s+val\s+injected\s*:\s*Boolean\s*=\s*true"""), // 有提供者形态
    ).all { it.containsMatchIn(kotlinCode) }
    if (!hasForm) {
        throw GradleException(
            "worktoolCaptureProfile 目录不是一份档案目录（缺提供者实现、装配位或 injected=true 形态）: $dir",
        )
    }
    dir
}

android {
    namespace = "cn.worktool.open.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "cn.worktool.open"
        minSdk = 26
        // 2026-11-19 生产收敛 WF2：合成持久恢复回路测试包（compile-only；JUnit3 +
        // 框架 runner，同 core:accessibility 先例；运行需设备/模拟器，本轮 NOT_RUN）。
        testInstrumentationRunner = "cn.worktool.open.app.WtJunit3Runner"
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
    }

    if (hasReleaseSigning) {
        // C-7：绝对路径按原样；相对路径按仓库根（android/ 上一级）解析。
        // 文件不存在 = 响亮失败（旧实现会在配置/执行期报晦涩错误，且永远找不到
        // android/secrets/ 下的文件——密钥实际在仓库根 secrets/ 或 CI 临时目录）。
        val storeFileResolved: File = File(wtStoreFile!!).let {
            if (it.isAbsolute) it else rootProject.projectDir.parentFile.resolve(it)
        }
        if (!storeFileResolved.isFile) {
            throw GradleException(
                "WORKTOOL_STORE_FILE 解析为 ${storeFileResolved.absolutePath} 但文件不存在" +
                    "（C-7：绝对路径按原样，相对路径按仓库根解析；见 docs/ops/SIGNING.md §2）"
            )
        }
        signingConfigs {
            create("release") {
                storeFile = storeFileResolved
                storePassword = wtStorePassword
                keyAlias = wtKeyAlias
                keyPassword = wtKeyPassword
                // 签名方案显式声明（2026-11-26）：minSdk 26 ≥ 24，v1（JAR 签名）已无用故关闭；
                // v2 为 7.0+ 的校验主体；v3 开启以保留日后「密钥轮换、老用户免重装」的通道
                // （proof-of-rotation）——首次发布前开启零成本，发布后再补就得走轮换流程。
                // 此前 SIGNING.md 写「v2/v3 由 AGP 默认启用」，实测 AGP 默认只出 v2（apksigner 可证）。
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        // W-M3R 真机装配（D1 lab）：lab 变体 = 独立 buildType（非 flavor），保证
        // debug/release 产品变体任务名与源集零改动（CI assembleDebug 不受影响，
        // G12 精神），产物任务名 assembleLabDebug。lab 专属内容全部在
        // src/labDebug/ 源集：networkSecurityConfig 信任 lab CA + 配对最小 UI
        // （INTERNET 权限已上移产品 main 源集，CR UI-01 修复，2026-11-03）；
        // applicationId 加 .lab 后缀与产品安装共存。
        create("labDebug") {
            initWith(getByName("debug"))
            isDebuggable = true
            applicationIdSuffix = ".lab"
            versionNameSuffix = worktoolCandidateRevision?.let { "-lab-$it" } ?: "-lab"
            matchingFallbacks += listOf("debug") // 库模块无 labDebug 变体 → 回落 debug
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    sourceSets {
        // W-M3R 裁决 B（2026-11-03）：D1（Android 12/API 31）JCA 无 Ed25519 任何算法名，
        // 配对必填 ed25519PublicKey（spec §5.1.2 冻结）→ lab 一次性密钥对经构建参数注入
        // labDebug 资产（build/generated/，不入库）；资产只含公钥单字段（CR-R2 白名单
        // 拷贝），私钥仅存 local-private/ 注入参数侧，不入库、不入日志、不入 APK 产物（G13）。
        // 产品级回退提供者 = T2.6（W-M4，钉版本纯 Kotlin Ed25519，过 AUD-07 后生效）。
        getByName("labDebug") {
            assets.srcDir(layout.buildDirectory.dir("generated/labAssets"))
        }
        // Wave11 可靠面装配位（2026-11-16）：Kotlin/AGP 源集叠加式，同 FQN 双源集 =
        // Redeclaration——非 Lab 恒关形态（src/reliablePlaneOff，编译期 false 不读资源）
        // 以目录粒度挂到 debug/release；labDebug 用 src/labDebug 同名文件（res 驱动）。
        // main 源集不含本类；未来新增 buildType 若未挂任一形态=编译期响亮失败（不静默回退）。
        getByName("debug") { java.srcDir("src/reliablePlaneOff/java") }
        getByName("release") { java.srcDir("src/reliablePlaneOff/java") }
        // 采集校准档案装配位（2026-11-28）：debug/release 二选一——注入目录（有提供者形态）或
        // src/captureProfileOff（恒 null 形态）；两者同 FQN，同时挂 = Redeclaration。
        // labDebug 不在此列：其形态在 src/labDebug（恒 null），注入目录永不挂到 labDebug。
        for (productVariant in listOf("debug", "release")) {
            getByName(productVariant) {
                if (productCaptureProfileDir != null) java.srcDir(productCaptureProfileDir)
                else java.srcDir("src/captureProfileOff/java")
            }
        }
        // 装配位两种形态各自的严格单测，按构建二选一挂到 testDebug（接线一致性测试在 src/test，两种构建都跑）：
        // 默认构建 = src/testCaptureProfileOff（恒 null 形态）；带档案构建 = src/testCaptureProfile（针对生成提供者）。
        getByName("testDebug") {
            java.srcDir(if (productCaptureProfileDir != null) "src/testCaptureProfile/java" else "src/testCaptureProfileOff/java")
        }
    }
}

// lab 注入资产生成：WORKTOOL_LAB_ED25519_KEY_JSON（或 gradle property）提供
// {"ed25519PublicKeyHex":..,"ed25519PrivatePkcs8Hex":..}；未提供则资产缺位，
// lab 配对 UI 如实报错（fail-closed，不落任何兜底密钥）。
// CR-R2 白名单拷贝：注入参数侧含私钥（仅存 local-private/，G13），但端侧只消费
// ed25519PublicKeyHex（LabPairingActivity.loadLabInjectedEd25519PublicHex）——
// 资产只落公钥单字段，私钥绝不写入 build/generated、绝不进入 labDebug APK 产物。
val labEd25519KeyJson: String? = providers.gradleProperty("worktoolLabEd25519KeyJson")
    .orElse(providers.environmentVariable("WORKTOOL_LAB_ED25519_KEY_JSON"))
    .orNull

val wtGenerateLabEd25519Asset = tasks.register("wtGenerateLabEd25519Asset") {
    outputs.upToDateWhen { false } // 始终按最新构建参数重生成（值不入日志）
    doLast {
        val dir = layout.buildDirectory.dir("generated/labAssets").get().asFile
        dir.mkdirs()
        val f = File(dir, "lab_ed25519_key.json")
        if (labEd25519KeyJson.isNullOrBlank()) {
            f.delete()
        } else {
            // 注入 JSON 须含形状合法的 ed25519PublicKeyHex（64 位小写 hex，与端侧
            // 运行时校验同契约）；形状非法 = 构建期注入错误，立即失败不产半份资产
            val parsed = groovy.json.JsonSlurper().parseText(labEd25519KeyJson) as? Map<*, *>
                ?: throw GradleException("lab 注入密钥 JSON 形状非法（须为对象）")
            val publicHex = parsed["ed25519PublicKeyHex"] as? String
            if (publicHex == null || !publicHex.matches(Regex("^[0-9a-f]{64}$"))) {
                throw GradleException("lab 注入密钥缺/非法 ed25519PublicKeyHex（fail-closed，资产不落盘）")
            }
            f.writeText("""{"ed25519PublicKeyHex":"$publicHex"}""")
        }
    }
}

tasks.matching { it.name == "mergeLabDebugAssets" }.configureEach {
    dependsOn(wtGenerateLabEd25519Asset)
}

// lab 网络安全配置构建期注入（2026-11-04 公开仓脱敏）：lab CA 信任域主机不再
// 硬编码于入库 XML——经 gradle property worktoolLabHost / 环境变量
// WORKTOOL_LAB_HOST 注入（真实部署传内网地址；缺省=RFC5737 合成段 192.0.2.10，
// 合成段构建仅用于 CI 形状校验）。资源通过 AGP generated-source 注册，实际输出目录由 AGP 决定（同名静态
// XML 已从 labDebug/res/xml 移除，避免资源合并冲突）。
abstract class GenerateLabNetworkConfig : DefaultTask() {
    @get:Input
    abstract val labHost: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val dir = outputDirectory.dir("xml").get().asFile
        dir.mkdirs()
        File(dir, "network_security_config.xml").writeText(
            """
            |<?xml version="1.0" encoding="utf-8"?>
            |<network-security-config>
            |    <domain-config cleartextTrafficPermitted="false">
            |        <domain includeSubdomains="false">${labHost.get()}</domain>
            |        <trust-anchors>
            |            <certificates src="@raw/ca_lab" />
            |        </trust-anchors>
            |    </domain-config>
            |</network-security-config>
            """.trimMargin(),
        )
    }
}

val wtGenerateLabNetworkConfig = tasks.register<GenerateLabNetworkConfig>("wtGenerateLabNetworkConfig") {
    labHost.set(providers.gradleProperty("worktoolLabHost")
        .orElse(providers.environmentVariable("WORKTOOL_LAB_HOST"))
        .orElse("192.0.2.10"))
    // Fallback only: AGP generated-source registration assigns the actual output directory.
    outputDirectory.set(layout.buildDirectory.dir("generated/labRes"))
}

// W8 A3 lab 发送校准装配位（2026-11-15）：-PworktoolLabCalibration=<appVersion>（如
// 5.0.13(84802)）→ labDebug 变体生成同名覆盖资源 wt_lab_send_calibration；未带属性
// 或其他变体读 main 默认空串=零装配零注册（DEC-1 生产开关语义逐字不变）。
// 生成 res 而非 BuildConfig：沿 GenerateLabNetworkConfig 先例（N2 自核——buildFeatures
// 未启 buildConfig，generated res 无需动模块配置且天然变体隔离）。
abstract class GenerateLabSendCalibrationRes : DefaultTask() {
    @get:Input
    abstract val calibrationVersion: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val dir = outputDirectory.dir("values").get().asFile
        dir.mkdirs()
        File(dir, "wt_lab_send_calibration.xml").writeText(
            """
            |<?xml version="1.0" encoding="utf-8"?>
            |<resources>
            |    <string name="wt_lab_send_calibration" translatable="false">${calibrationVersion.get()}</string>
            |</resources>
            """.trimMargin(),
        )
    }
}

val wtGenerateLabSendCalibrationRes = tasks.register<GenerateLabSendCalibrationRes>("wtGenerateLabSendCalibrationRes") {
    calibrationVersion.set(providers.gradleProperty("worktoolLabCalibration")
        .orElse(providers.environmentVariable("WORKTOOL_LAB_CALIBRATION"))
        .orElse(""))
    outputDirectory.set(layout.buildDirectory.dir("generated/labSendCalibrationRes"))
}

// Wave11 受控可靠面装配位（2026-11-16）：-PworktoolLabReliablePlane=1（或环境变量
// WORKTOOL_LAB_RELIABLE_PLANE）→ labDebug 变体生成 wt_lab_reliable_plane（非空=on）；
// 未带属性或其他变体 = main 源集的 ReliablePlaneAssembly 恒关实现（编译期 false，
// 资源覆盖/环境变量无法翻转非 Lab 拒绝）。沿 GenerateLabSendCalibrationRes 先例：
// generated res + 变体隔离；main res 不需要默认值（main 不读该资源）。
abstract class GenerateLabReliablePlaneRes : DefaultTask() {
    @get:Input
    abstract val planeEnabled: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val dir = outputDirectory.dir("values").get().asFile
        dir.mkdirs()
        File(dir, "wt_lab_reliable_plane.xml").writeText(
            """
            |<?xml version="1.0" encoding="utf-8"?>
            |<resources>
            |    <string name="wt_lab_reliable_plane" translatable="false">${planeEnabled.get()}</string>
            |</resources>
            """.trimMargin(),
        )
    }
}

val wtGenerateLabReliablePlaneRes = tasks.register<GenerateLabReliablePlaneRes>("wtGenerateLabReliablePlaneRes") {
    planeEnabled.set(providers.gradleProperty("worktoolLabReliablePlane")
        .orElse(providers.environmentVariable("WORKTOOL_LAB_RELIABLE_PLANE"))
        .orElse(""))
    outputDirectory.set(layout.buildDirectory.dir("generated/labReliablePlaneRes"))
}

// 采集验收装配位（2026-11-27）：-PworktoolLabCaptureTitle=<会话显示标题>（或环境变量
// WORKTOOL_LAB_CAPTURE_TITLE）→ labDebug 变体生成 wt_lab_capture_title；未带属性或其他变体为空串
// = lab 的 LabCaptureProfile.install 不装载任何采集档案。产品变体永远读不到非空值，
// BundledCaptureProfiles 的生产默认（reviewed=null → 采集关闭）逐字不变。
// 用途：真机采集验收——在拿到真人入向样本后复核校准常数并跑端到端；不是生产启用开关。
abstract class GenerateLabCaptureTitleRes : DefaultTask() {
    @get:Input
    abstract val captureTitle: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val dir = outputDirectory.dir("values").get().asFile
        dir.mkdirs()
        val title = captureTitle.get().replace("&", "&amp;").replace("<", "&lt;").replace("'", "\\'")
        File(dir, "wt_lab_capture_title.xml").writeText(
            """
            |<?xml version="1.0" encoding="utf-8"?>
            |<resources>
            |    <string name="wt_lab_capture_title" translatable="false">$title</string>
            |</resources>
            """.trimMargin(),
        )
    }
}

val wtGenerateLabCaptureTitleRes = tasks.register<GenerateLabCaptureTitleRes>("wtGenerateLabCaptureTitleRes") {
    captureTitle.set(providers.gradleProperty("worktoolLabCaptureTitle")
        .orElse(providers.environmentVariable("WORKTOOL_LAB_CAPTURE_TITLE"))
        .orElse(""))
    outputDirectory.set(layout.buildDirectory.dir("generated/labCaptureTitleRes"))
}

androidComponents {
    finalizeDsl { ext ->
        // 模板目录 android/app/capture-profile-template/ 永不参与编译（显式排除）：它只放生成器的输入
        //（档案 JSON 与 .kt.tmpl），任何源集的 java 源目录都不得落在它里面。
        //（AGP 8.5 的 srcDirs 是「追加」函数、不可读回；可读的是 directories: Set<String>。）
        val template = captureProfileTemplateDir.canonicalFile
        ext.sourceSets.forEach { set ->
            val leaking = set.java.directories
                .map { projectDir.toPath().resolve(it).toFile().canonicalFile }
                .filter { it == template || it.path.startsWith(template.path + File.separator) }
            if (leaking.isNotEmpty()) {
                throw GradleException("模板目录不得作为源目录: sourceSet ${set.name} -> $leaking")
            }
        }
    }
    onVariants(selector().withBuildType("labDebug")) { variant ->
        variant.sources.res?.addGeneratedSourceDirectory(
            wtGenerateLabNetworkConfig,
            GenerateLabNetworkConfig::outputDirectory,
        )
        variant.sources.res?.addGeneratedSourceDirectory(
            wtGenerateLabSendCalibrationRes,
            GenerateLabSendCalibrationRes::outputDirectory,
        )
        variant.sources.res?.addGeneratedSourceDirectory(
            wtGenerateLabReliablePlaneRes,
            GenerateLabReliablePlaneRes::outputDirectory,
        )
        variant.sources.res?.addGeneratedSourceDirectory(
            wtGenerateLabCaptureTitleRes,
            GenerateLabCaptureTitleRes::outputDirectory,
        )
    }
}

dependencies {
    // 无障碍服务骨架（T1.2 声明透明服务；T2.4 落地原子操作）
    implementation(project(":core:accessibility"))
    // 协议层（T2.2：纯 JVM 协议语义 + Android 落地适配）
    implementation(project(":core:protocol"))
    implementation(project(":core:protocol-android"))
    // 本地任务引擎（T3.3：模式A 规则/cron/fallback 仲裁/暂停/干跑，纯 JVM）
    implementation(project(":core:task-engine"))
    // T3.1 指令执行器框架（app 层装配适配：FeatureExecutorBinding 合流两车道）
    implementation(project(":feature:executor"))

    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    androidTestImplementation(libs.junit)
}

// Test-only execution logic shared by real instrumentation runners and JVM regression.
android {
    sourceSets {
        getByName("test").java.srcDir(rootProject.file("test-support/src"))
        getByName("androidTest").java.srcDir(rootProject.file("test-support/src"))
    }
}
