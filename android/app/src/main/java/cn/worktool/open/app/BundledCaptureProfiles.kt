package cn.worktool.open.app

import android.content.Context
import cn.worktool.open.core.protocol.reliable.ReliableJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.ByteBuffer
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Capture calibration from the reviewed material bundled in the installed app. */
internal data class BundledCaptureProfile(
    val version: TargetAppVersion,
    val origin: CaptureInstallOrigin.DeviceCalibrated,
)

internal enum class CaptureProfileAvailability(val diagnostic: String?) {
    READY(null),
    MISSING("缺少审核通过的采集校准材料；采集关闭"),
    VERSION_MISMATCH("已安装版本与审核材料不匹配；采集关闭"),
    UNREVIEWED_DESCRIPTOR("采集描述档尚未完成实机校准；采集关闭"),
    INVALID("采集材料无效、已过期或不可读取；采集关闭"),
}

internal data class CaptureProfileLoad(
    val availability: CaptureProfileAvailability,
    val profile: CaptureProfileRegistry.ActiveCaptureProfile? = null,
)

internal object BundledCaptureProfiles {
    // No approved capture calibration has been supplied. Server grants cannot fill this slot.
    private val reviewed: BundledCaptureProfile? = null
    /**
     * 一份完整的采集材料来源：档案包（校准结构 + 签署）**连同**描述档/复核记录的字节来源。
     * 二者必须成对——2026-11-27 真机端到端抓到：只换档案包、字节仍从 APK 资产读时，读到的是入包的
     * 「未校准」描述档，设备报「采集描述档尚未完成实机校准」，而单测因为走的是带自定义加载器的
     * 内部重载而全绿。
     */
    internal data class CaptureMaterialSource(
        val bundle: BundledCaptureProfile,
        val loadAsset: (String) -> ByteArray,
    )
    private const val descriptor = "message-text-original-profile.json"
    private const val maxAssetBytes = 64 * 1024

    /**
     * 运行时材料来源（2026-11-27）：默认恒为 null → 走 [reviewed] + APK 资产（当前都为空/未校准，采集关闭）。
     * 写入点只有两处，且都要求「构建期显式携带材料」：labDebug 的验收装配（LabCaptureProfile.install，仅 lab 源集）；
     * 产品变体的进程入口 WorkToolApp.onCreate，但它只是把 ProductCaptureProfileAssembly 给出的来源装进来——
     * 默认构建的装配位恒 null（src/captureProfileOff），只有带 -PworktoolCaptureProfile 注入了已评审档案的构建
     * 才会非空（docs/ops/CAPTURE-PROFILE.md）。它不是运行期开关：资源覆盖、环境变量、系统属性都翻不动它。
     */
    @Volatile internal var materialSource: CaptureMaterialSource? = null

    fun load(context: Context, clock: () -> Long): CaptureProfileLoad =
        loadWith(materialSource, { installedTargetAppVersion(context) }, { name ->
            context.assets.open(name).use { it.readBounded() }
        }, clock)

    /** 设备入口的唯一实现：材料来源与档案包成对使用；来源为空时走生产默认（APK 资产）。 */
    internal fun loadWith(
        source: CaptureMaterialSource?,
        installed: () -> TargetAppVersion?,
        defaultLoadAsset: (String) -> ByteArray,
        clock: () -> Long,
    ): CaptureProfileLoad {
        val bundle = source?.bundle ?: reviewed
        val loadAsset = source?.loadAsset ?: defaultLoadAsset
        return load(bundle, installed, loadAsset, clock)
    }

    internal fun load(
        bundle: BundledCaptureProfile?,
        installed: () -> TargetAppVersion?,
        loadAsset: (String) -> ByteArray,
        clock: () -> Long,
    ): CaptureProfileLoad {
        bundle ?: return CaptureProfileLoad(CaptureProfileAvailability.MISSING)
        val invalid = CaptureProfileLoad(CaptureProfileAvailability.INVALID)
        return runCatching {
            if (installed() != bundle.version) return CaptureProfileLoad(CaptureProfileAvailability.VERSION_MISMATCH)
            val descriptorBytes = loadAsset(descriptor)
            val descriptorStatus = descriptorAvailability(descriptorBytes, bundle.version, bundle.origin.roomReaderSpec)
            if (descriptorStatus != CaptureProfileAvailability.READY) return CaptureProfileLoad(descriptorStatus)
            val signOff = bundle.origin.signOff
            val registry = CaptureProfileRegistry(clock)
            val installedProfile = registry.install(CaptureProfileRegistry.InstallMaterial(
                profileId = signOff.profileId,
                descriptorBytes = descriptorBytes,
                reviewRecordBytes = loadAsset(MessageCaptureReviewValidator.expectedFileName(signOff.profileId)),
                origin = bundle.origin,
            ))
            if (installedProfile !is CaptureProfileRegistry.InstallResult.Accepted ||
                !registry.review(signOff.profileId, signOff.signedBy) || !registry.select(signOff.profileId)
            ) return invalid
            val active = registry.activeProfile() ?: return invalid
            val identity = active.profile.identity
            if (TargetAppVersion(identity.versionName, identity.versionCode) != bundle.version) return invalid
            CaptureProfileLoad(CaptureProfileAvailability.READY, active)
        }.getOrDefault(invalid)
    }

    // Schema v1 belongs to this app's bundled review format. The source-method hashes
    // identify the supported parser subset. Human review and its material pins are separate.
    private fun descriptorAvailability(
        bytes: ByteArray,
        version: TargetAppVersion,
        reader: RoomPageStructure,
    ): CaptureProfileAvailability {
        val invalid = CaptureProfileAvailability.INVALID
        if (bytes.isEmpty() || bytes.size > maxAssetBytes) return invalid
        val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        val document = ReliableJson.parse(text) as? JsonObject ?: return invalid
        if (document["status"] == JsonPrimitive("uncalibrated-production-disabled")) {
            return CaptureProfileAvailability.UNREVIEWED_DESCRIPTOR
        }
        if (document.keys != setOf("schemaVersion", "status", "algorithm", "sources", "target")) return invalid
        if (document["schemaVersion"] != JsonPrimitive(1) ||
            document["status"] != JsonPrimitive("reviewed-device-calibration") ||
            document["algorithm"] != JsonPrimitive(OriginalApkTextTreeProfile.algorithm)
        ) return invalid
        val sources = JsonObject(OriginalApkTextTreeProfile.sourceHashes.mapValues { JsonPrimitive(it.value) })
        val target = JsonObject(mapOf(
            "packageName" to JsonPrimitive(WETARGET_PACKAGE),
            "versionName" to JsonPrimitive(version.name),
            "versionCode" to JsonPrimitive(version.code),
        ))
        if (document["sources"] != sources || document["target"] != target) return invalid
        if (reader.expectedPackageName != WETARGET_PACKAGE || !OriginalApkTextTreeProfile.supportsList(reader.listClass))
            return invalid
        return CaptureProfileAvailability.READY
    }

    private fun InputStream.readBounded(): ByteArray {
        val sink = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val count = read(buffer)
            if (count < 0) return sink.toByteArray()
            check(count > 0 && sink.size() + count <= maxAssetBytes)
            sink.write(buffer, 0, count)
        }
    }
}
