package cn.worktool.open.app

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Capture calibration from the reviewed material bundled in the installed app. */
internal data class BundledCaptureProfile(
    val version: TargetAppVersion,
    val origin: CaptureInstallOrigin.DeviceCalibrated,
)

internal object BundledCaptureProfiles {
    // No approved capture calibration has been supplied. Server grants cannot fill this slot.
    private val reviewed: BundledCaptureProfile? = null
    private const val descriptor = "message-text-original-profile.json"
    private const val maxAssetBytes = 64 * 1024

    fun load(context: Context, clock: () -> Long): CaptureProfileRegistry.ActiveCaptureProfile? =
        load(reviewed, { installedTargetAppVersion(context) }, { name ->
            context.assets.open(name).use { it.readBounded() }
        }, clock)

    internal fun load(
        bundle: BundledCaptureProfile?,
        installed: () -> TargetAppVersion?,
        loadAsset: (String) -> ByteArray,
        clock: () -> Long,
    ): CaptureProfileRegistry.ActiveCaptureProfile? {
        bundle ?: return null
        return runCatching {
            if (installed() != bundle.version) return null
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
            ) return null
            val active = registry.activeProfile() ?: return null
            active.takeIf {
                TargetAppVersion(it.profile.identity.versionName, it.profile.identity.versionCode) == bundle.version
            }
        }.getOrNull()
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
