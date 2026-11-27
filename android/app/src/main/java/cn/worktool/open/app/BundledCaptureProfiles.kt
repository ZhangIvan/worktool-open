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
     * 运行时覆盖位（2026-11-27）：**只有 lab 源集的采集验收装配会设置**（见 labDebug 的 LabCaptureProfile）。
     * 生产装配从不设置 → 恒为 null → 走 [reviewed]（当前为 null，采集关闭）。
     * 它不是生产启用开关：正式启用必须走 reviewed-device-calibration 材料入包 + 评审。
     */
    @Volatile internal var reviewedOverride: BundledCaptureProfile? = null
    private const val descriptor = "message-text-original-profile.json"
    private const val maxAssetBytes = 64 * 1024

    fun load(context: Context, clock: () -> Long): CaptureProfileLoad =
        load(reviewedOverride ?: reviewed, { installedTargetAppVersion(context) }, { name ->
            context.assets.open(name).use { it.readBounded() }
        }, clock)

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
