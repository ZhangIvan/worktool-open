package cn.worktool.open.app

import android.content.Context
import android.os.Build
import cn.worktool.open.core.accessibility.android.RuleConfigLoader
import cn.worktool.open.core.accessibility.json.Json
import cn.worktool.open.core.accessibility.json.JsonValue
import cn.worktool.open.core.accessibility.rules.MatchSpec
import cn.worktool.open.core.accessibility.rules.RuleConfig
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

/** FR-30: packaged 503 rule admission only. No remote rules, device calibration or signing protocol. */
internal class ProductionProfileRules(
    private val readVersion: () -> WeComBuild?,
    private val openAsset: (String) -> InputStream,
    private val reviewed: List<ReviewedAsset> = REVIEWED_ASSETS,
) {
    data class WeComBuild(val packageName: String, val versionName: String?, val versionCode: Long?)
    data class ReviewedAsset(val build: WeComBuild, val fileName: String, val sha256: String)

    /** Null is deliberately unavailable; callers must never substitute default selectors. */
    fun resolve(): WeworkScreenRules? = try {
        val build = readVersion()
        if (build == null || build.packageName != PACKAGE || build.versionName.isNullOrBlank() ||
            build.versionCode == null || build.versionCode <= 0) null
        else {
            val entry = reviewed.filter { it.build == build }.singleOrNull()
            if (entry == null || !ASSET_PATH.matches(entry.fileName) ||
                entry.fileName.contains("sample", ignoreCase = true) || !HASH.matches(entry.sha256)) null
            else {
                val bytes = readBoundedAsset(entry.fileName)
                // A review pins exact packaged bytes; the digest alone does not prove calibration.
                if (digest(bytes) != entry.sha256) null
                else {
                    val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
                    val config = RuleConfigLoader.fromAssetSource(entry.fileName) { bytes.inputStream() }
                    if (hasDuplicateObjectKeys(text) || !completeProfile(config)) null
                    else WeworkScreenRules(config)
                }
            }
        }
    } catch (_: Exception) {
        // Fixed outward refusal, with no package/version, asset path or platform error disclosure.
        null
    }

    private fun readBoundedAsset(fileName: String): ByteArray = openAsset(fileName).use { stream ->
        val buffer = ByteArray(MAX_ASSET_BYTES + 1)
        var used = 0
        while (used < buffer.size) {
            val count = stream.read(buffer, used, buffer.size - used)
            if (count < 0) break
            if (count == 0) {
                val byte = stream.read()
                if (byte < 0) break
                buffer[used++] = byte.toByte()
            } else used += count
        }
        require(used <= MAX_ASSET_BYTES)
        buffer.copyOf(used)
    }

    private fun completeProfile(config: RuleConfig): Boolean =
        (config.selectors.map { it.id }.toSet() in listOf(REQUIRED, CALIBRATED_REQUIRED)) &&
            config.selectors.map { it.id }.toSet().size == config.selectors.size &&
            config.selectors.all { selector ->
                val m = selector.match
                validMatch(m) && listOf(m.text, m.textContains, m.resourceId, m.contentDesc).any { !it.isNullOrBlank() } &&
                    m.resourceId !in PLACEHOLDERS && selector.chain.all { step ->
                        step.match?.let { validMatch(it) && it.resourceId !in PLACEHOLDERS } ?: true
                    }
            }

    private fun validMatch(match: MatchSpec): Boolean = !match.isEmpty &&
        listOf(match.text, match.textContains, match.resourceId, match.className, match.contentDesc)
            .none { it != null && it.isBlank() }

    /** The shared parser permits duplicate JSON keys. Reject them here without changing its behavior.
     * Runs only after a successful full parse, scans scopes and quoted tokens, and never rewrites JSON. */
    private fun hasDuplicateObjectKeys(text: String): Boolean {
        val scopes = mutableListOf<MutableSet<String>?>()
        var i = 0
        while (i < text.length) {
            when (text[i]) {
                '{' -> scopes.add(mutableSetOf())
                '[' -> scopes.add(null)
                '}', ']' -> scopes.removeAt(scopes.lastIndex)
                '"' -> {
                    val start = i++
                    while (text[i] != '"') {
                        if (text[i] == '\\') i++
                        i++
                    }
                    val end = i + 1
                    var after = end
                    while (after < text.length && text[after].isWhitespace()) after++
                    if (after < text.length && text[after] == ':') {
                        val key = (Json.parse(text.substring(start, end)) as JsonValue.JsonString).value
                        if (!scopes.last()!!.add(key)) return true
                    }
                }
            }
            i++
        }
        return false
    }

    companion object {
        const val PACKAGE = "com.tencent.wework"
        const val UNAVAILABLE_REASON = "503 profile rules are unavailable or not calibrated; no profile navigation or result"
        private const val MAX_ASSET_BYTES = 64 * 1024
        private val ASSET_PATH = Regex("wework-profile/[A-Za-z0-9_-]+\\.json")
        private val HASH = Regex("[0-9a-f]{64}")
        private val REQUIRED = setOf(WeworkSelectorIds.CONTACTS_TAB, WeworkSelectorIds.ME_TAB,
            WeworkSelectorIds.ME_NAME, WeworkSelectorIds.ME_CORP)
        private val PLACEHOLDERS = setOf("com.tencent.wework:id/me_name", "com.tencent.wework:id/me_corp")

        // Reviewed against 2026-11-09 important-only device evidence; exact build only.
        // Historical 501/502 results and broad UI compatibility ranges do not qualify a 503 entry.
        // 2026-11-17 asset gained _-prefixed structural assertions (asset-as-assertion-source,
        // docs/calib/README.md sec4); reviewed bytes re-pinned, selectors unchanged.
        private val CALIBRATED_REQUIRED = cn.worktool.open.feature.executor.commands.CalibratedMyInfoExecutor.SELECTORS
        private val REVIEWED_ASSETS: List<ReviewedAsset> = listOf(ReviewedAsset(
            WeComBuild(PACKAGE, "5.0.13", 84802L), "wework-profile/wecom-5_0_13-84802.json",
            "289a14a7e026e036a1628c24a70f4a1fb8912ab3257701a092c4abc8b8824bd5"))

        private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

        fun fromContext(context: Context): ProductionProfileRules = ProductionProfileRules(
            readVersion = {
                @Suppress("DEPRECATION")
                val info = context.packageManager.getPackageInfo(PACKAGE, 0)
                @Suppress("DEPRECATION")
                val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
                WeComBuild(info.packageName, info.versionName, code)
            },
            openAsset = { context.assets.open(it) },
        )
    }
}
