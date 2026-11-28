/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app.lab

import cn.worktool.open.app.BundledCaptureProfile
import cn.worktool.open.app.BundledCaptureProfiles
import cn.worktool.open.app.CaptureProfileLoad
import cn.worktool.open.app.CaptureInstallOrigin
import cn.worktool.open.app.CalibrationProvenanceSignOff
import cn.worktool.open.app.MessageCaptureReviewValidator
import cn.worktool.open.app.OriginalApkTextTreeProfile
import cn.worktool.open.app.R
import cn.worktool.open.app.RoomPageStructure
import cn.worktool.open.app.TargetAppVersion
import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * lab 采集验收装配位（2026-11-27；**仅 labDebug 源集**）。
 *
 * 用途：真机采集验收。构建时 `-PworktoolLabCaptureTitle=<会话显示标题>` → lab 变体生成资源
 * `wt_lab_capture_title`；[install] 读到非空标题就把一份「一次性验收档案」装进
 * [BundledCaptureProfiles.materialSource]（档案包 + 运行时材料来源成对），设备随后走**与生产完全同一条**装配/注册/选择路径。
 * 未带属性（资源为空串）→ 什么都不装；产品变体永远读不到非空值，生产默认（采集关闭）逐字不变。
 *
 * 这**不是生产启用开关**：档案的身份是 `lab-acceptance`，材料在运行时生成而非入包评审；
 * 正式启用必须走 reviewed-device-calibration 材料入包 + 所有者评审。
 *
 * 入向骨架已按真人样本校准（2026-11-27）：真人行首子节点是头像（`inboundAvatarClass`），正文深度 3；
 * 机器人行仍是「发送者头部在前、正文深度 1」。两种都认。
 */
internal object LabCaptureProfile {
    const val PROFILE_ID = "lab-acceptance-wecom-5_0_13-84802"
    private const val SIGNED_BY = "lab-acceptance"
    private const val SIGNED_AT_MILLIS = 1_794_000_000_000L // 2026-11 初，早于任何验收时钟
    private const val VALID_UNTIL_MILLIS = 1_900_000_000_000L // 2030 年初
    private val TARGET = TargetAppVersion("5.0.13", 84802L)
    // 证据哈希 = 仓库内真机净化夹具文件的 sha256
    //（android/app/src/test/resources/capture/wecom-5_0_13-84802/）
    // 页面证据 = 真人入向页面的结构探针（带头像骨架与「群聊(N)」标题的出处）；读取器证据 = 机器人行净化夹具。
    // 两者都必须等于仓库内对应文件的 sha256（LabCaptureProfileTest 逐字核对）。
    const val PAGE_EVIDENCE_SHA256 = "61d38275cd6c1a8f649e61f9549e35dd7456e9bd060a73081cd9070d540b8dee"
    const val READER_EVIDENCE_SHA256 = "426b9631f03df8f075dc17ab24ba1502bc15061925518b392bac87bd56c89125"
    private const val DESCRIPTOR_ASSET = "message-text-original-profile.json"
    const val TARGET_PACKAGE = "com.tencent.wework"

    /**
     * 校准读取结构：**树结构常数**与 CaptureCalibrationRealTreeTest 的 5.0.13 常数同值（真机净化夹具实证）；
     * 事件触发的两个开关（windowStateEventIgnoresClass / nonConversationWindowClasses）来自 2026-11-28 真机事件画像，
     * 那个测试的常数里没有（它只测树解析）。与产品注入档案（scripts/release/gen-capture-profile.py 的样例）逐字段同值。
     */
    fun spec(roomType: Int = 3): RoomPageStructure = RoomPageStructure(
        expectedPackageName = TARGET_PACKAGE,
        listClass = "android.widget.ListView",
        bubbleContainerClass = "android.widget.RelativeLayout",
        inboundMarkerClass = "android.view.ViewGroup",
        bodyContainerClass = "android.widget.RelativeLayout",
        bodyDepth = 1,
        inboundAvatarClass = "android.widget.ImageView", // 真人行：头像在气泡外层首子节点（2026-11-27 真机探针）
        bodyDepthWithAvatar = 3,                          // 真人行正文在 内容列 > 包装 > 正文 之下
        windowStateEventIgnoresClass = true,             // MIUI 的窗口状态事件带 FrameLayout 而非 Activity 类名（2026-11-28 真机事件画像）
        nonConversationWindowClasses = setOf("WwMainActivity"), // 企微首页的窗口事件会先到并占掉一次性快照额度（2026-11-28 真机实证）
        mediaClass = "android.widget.ImageView",
        loadingClass = "android.widget.ProgressBar",
        senderStructureClass = "android.view.ViewGroup",
        titleBarContainerClass = "android.widget.LinearLayout",
        displayTitleClass = "android.widget.TextView",
        titleDepth = 11,
        roomType = roomType,
        titleUtf8Budget = 1024,
        placeholderTexts = setOf("解析中"),
        maxRows = 100,
        maxDepth = 32,
        maxNodes = 4096,
        maxChildren = 200,
        displayTitleId = "o6j",
    )

    /** 标题为空白 → 不装任何材料（lab 构建未带属性时的默认行为）。非空 → 档案包 + 运行时材料来源成对提供。 */
    fun overrideFor(title: String): BundledCaptureProfiles.CaptureMaterialSource? =
        title.trim().takeIf { it.isNotEmpty() }?.let { BundledCaptureProfiles.CaptureMaterialSource(bundle(it), loader(it)) }

    /** 验收模式 = 本进程已装入采集材料来源（只有带采集标题属性的构建才会非空）。 */
    fun acceptanceMode(): Boolean = BundledCaptureProfiles.materialSource != null

    fun install(context: Context) {
        val title = runCatching { context.getString(R.string.wt_lab_capture_title) }.getOrDefault("")
        BundledCaptureProfiles.materialSource = overrideFor(title)
    }

    fun bundle(title: String, roomType: Int = 3): BundledCaptureProfile {
        val spec = spec(roomType)
        val descriptor = descriptorBytes()
        val review = reviewBytes(title, roomType)
        val signOff = CalibrationProvenanceSignOff.of(
            PROFILE_ID, sha256(descriptor), SIGNED_BY, SIGNED_AT_MILLIS, 1, sha256(review), spec,
        ) ?: error("lab capture sign-off rejected by its own shape rules")
        return BundledCaptureProfile(TARGET, CaptureInstallOrigin.DeviceCalibrated(spec, signOff))
    }

    /**
     * 与设备入口同一条路径（[BundledCaptureProfiles.loadWith]）：材料来源走 lab 的运行时字节；
     * 默认加载器传入「读 APK 资产」——来源若没有把加载器一并带上，就会落到入包的未校准描述档。
     */
    fun load(title: String, installed: TargetAppVersion?, clock: () -> Long): CaptureProfileLoad =
        BundledCaptureProfiles.loadWith(overrideFor(title), { installed }, { name ->
            java.io.File("src/main/assets/$name").readBytes()   // 测试里模拟 APK 资产（入包的未校准描述档）
        }, clock)

    fun loader(title: String): (String) -> ByteArray = { name ->
        when (name) {
            DESCRIPTOR_ASSET -> descriptorBytes()
            MessageCaptureReviewValidator.expectedFileName(PROFILE_ID) -> reviewBytes(title, 3)
            else -> error("unexpected capture asset: $name")
        }
    }

    fun descriptorBytes(): ByteArray = Json.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("schemaVersion", 1)
            put("status", "reviewed-device-calibration")
            put("algorithm", OriginalApkTextTreeProfile.algorithm)
            put("sources", JsonObject(OriginalApkTextTreeProfile.sourceHashes.mapValues { JsonPrimitive(it.value) }))
            put(
                "target",
                buildJsonObject {
                    put("packageName", TARGET_PACKAGE)
                    put("versionName", TARGET.name)
                    put("versionCode", TARGET.code)
                },
            )
        },
    ).toByteArray(Charsets.UTF_8)

    fun reviewBytes(title: String, roomType: Int = 3): ByteArray = Json.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("version", 1)
            put("profileId", PROFILE_ID)
            put("descriptorSha256", JsonPrimitive(sha256(descriptorBytes())))
            put("pageEvidenceSha256", PAGE_EVIDENCE_SHA256)
            put("roomReaderEvidenceSha256", READER_EVIDENCE_SHA256)
            put(
                "installedVersion",
                buildJsonObject {
                    put("versionName", TARGET.name)
                    put("versionCode", TARGET.code)
                },
            )
            put(
                "validity",
                buildJsonObject {
                    put("validFrom", SIGNED_AT_MILLIS)
                    put("expiresAt", VALID_UNTIL_MILLIS)
                },
            )
            put(
                "scope",
                buildJsonObject {
                    put("scopeKind", "display_title_class")
                    put("title", title)
                    put("roomType", roomType)
                    put("allowVisibleSnapshots", true)
                    put("allowSameTitleRooms", true)
                },
            )
        },
    ).toByteArray(Charsets.UTF_8)

    private fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
