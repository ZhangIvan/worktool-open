package cn.worktool.open.app

import android.content.Context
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
    INVALID("采集材料无效、已过期或不可读取；采集关闭"),
}

internal data class CaptureProfileLoad(
    val availability: CaptureProfileAvailability,
    val profile: CaptureProfileRegistry.ActiveCaptureProfile? = null,
)

internal object BundledCaptureProfiles {
    // No approved capture calibration has been supplied. Server grants cannot fill this slot.
    private val reviewed: BundledCaptureProfile? = null
    private const val descriptor = "message-text-original-profile.json"
    private const val maxAssetBytes = 64 * 1024

    fun load(context: Context, clock: () -> Long): CaptureProfileLoad =
        load(reviewed, { installedTargetAppVersion(context) }, { name ->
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
            val signOff = bundle.origin.signOff
            val registry = CaptureProfileRegistry(clock)
            val installedProfile = registry.install(CaptureProfileRegistry.InstallMaterial(
                profileId = signOff.profileId,
                descriptorBytes = loadAsset(descriptor),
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
