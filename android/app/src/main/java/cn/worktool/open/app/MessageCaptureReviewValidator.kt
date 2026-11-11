package cn.worktool.open.app

import cn.worktool.open.core.accessibility.json.Json
import cn.worktool.open.core.accessibility.json.JsonValue
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * E-prep（CALIBRATION-READINESS 路径 E 离线先行，SYSTEM-ACCEPTANCE-PLAN P1）：
 * `message-capture-review-<profileId>.json` 的 JVM 校验器（schema + 防伪校验）。
 *
 * 必填：pageEvidenceSha256 / roomReaderEvidenceSha256 / descriptorSha256（=assets/
 * message-text-original-profile.json 源描述符哈希）/ 安装版本(versionName+versionCode) /
 * 有效期(validFrom+expiresAt) / 审批范围(scopeKind+title+roomType+双 opt-in 旗标)。
 * 任一缺失或格式非法即整体拒绝；哈希为全零/空串/占位符/短周期循环时**显式**拒绝为
 * [ReviewFileRejection.PLACEHOLDER_HASH]——防“只填哈希字符串伪装校准”。
 * 本校验器只证明记录完整、非占位；哈希是否对应真实取证内容，由 CALIBRATION-C/D/E
 * 的证据链离线绑定（TODO(CALIBRATION-C/D/E)：真实 review 记录落地后由审计侧调用）。
 *
 * 字段域与 [MessageCollectionProfiles.create] 的生产门一致（profileId 形状、title 1024
 * UTF-8 预算、"name(code)" 128 预算、roomType 1..4、scopeKind=display_title_class、
 * 双旗标），保证通过校验器的记录不会再被生产门以格式理由拒绝。
 * 独立新增文件——不修改 MessageCollectionProfiles.kt（Codex capture-consent 生产逻辑只读）。
 */
internal enum class ReviewFileRejection {
    /** 语法/UTF-8/根类型/重复键/未知键/超长——不是一份可解析的 review 记录。 */
    MALFORMED_JSON,

    /** version 字段不是受支持的整数 schema 版本（当前仅 1）。 */
    UNSUPPORTED_VERSION,

    /** 任一必填字段缺失或为 null。 */
    MISSING_REQUIRED_FIELD,

    /** 字段存在但类型/字符集/数值形状非法。 */
    INVALID_FIELD_FORMAT,

    /** 哈希为空串/全零/单字符重复/占位词，或三份证据哈希彼此相同（伪装填充）。 */
    PLACEHOLDER_HASH,

    /** 有效期非法（负数或 expiresAt<=validFrom）。 */
    INVALID_VALIDITY_PERIOD,

    /** 审批范围非法（scopeKind≠display_title_class、roomType 出界、title 非法、opt-in 旗标为 false）。 */
    INVALID_APPROVAL_SCOPE,

    /** 提供文件名时与 message-capture-review-<profileId>.json 命名规则不符。 */
    FILE_NAME_MISMATCH,
}

internal sealed interface MessageCaptureReviewValidation {
    data class Valid(val record: ValidatedMessageCaptureReview) : MessageCaptureReviewValidation
    data class Rejected(val reason: ReviewFileRejection, val detail: String) : MessageCaptureReviewValidation
}

/** 通过校验器的 review 记录（字段与审批域一一对应；不含任何证据正文）。 */
internal data class ValidatedMessageCaptureReview(
    val profileId: String,
    val descriptorSha256: String,
    val pageEvidenceSha256: String,
    val roomReaderEvidenceSha256: String,
    val versionName: String,
    val versionCode: Long,
    val validFrom: Long,
    val expiresAt: Long,
    val scopeKind: String,
    val title: String,
    val roomType: Int,
    val allowVisibleSnapshots: Boolean,
    val allowSameTitleRooms: Boolean,
)

internal object MessageCaptureReviewValidator {

    const val SCHEMA_VERSION = 1
    const val FILE_NAME_PREFIX = "message-capture-review-"
    const val FILE_NAME_SUFFIX = ".json"
    private const val MAX_REVIEW_BYTES = 64 * 1024
    private const val APP_VERSION_BUDGET = 128
    private const val TITLE_BUDGET = 1024

    private val HASH_FORMAT = Regex("[0-9a-f]{64}")
    private val PROFILE_ID_FORMAT = Regex("[A-Za-z0-9_.:-]{1,128}")
    private val PLACEHOLDER_WORDS = setOf(
        "todo", "tbd", "placeholder", "n/a", "na", "none", "null", "pending", "dummy", "fake",
    )
    private val ROOT_KEYS = setOf(
        "version", "profileId", "descriptorSha256", "pageEvidenceSha256", "roomReaderEvidenceSha256",
        "installedVersion", "validity", "scope",
    )
    private val INSTALLED_VERSION_KEYS = setOf("versionName", "versionCode")
    private val VALIDITY_KEYS = setOf("validFrom", "expiresAt")
    private val SCOPE_KEYS = setOf("scopeKind", "title", "roomType", "allowVisibleSnapshots", "allowSameTitleRooms")
    private val EVIDENCE_HASH_FIELDS = listOf("descriptorSha256", "pageEvidenceSha256", "roomReaderEvidenceSha256")

    fun expectedFileName(profileId: String): String = "$FILE_NAME_PREFIX$profileId$FILE_NAME_SUFFIX"

    /** 校验 review 记录字节。fileName 提供时额外校验与 profileId 的命名一致性。 */
    fun validate(bytes: ByteArray, fileName: String? = null): MessageCaptureReviewValidation {
        if (bytes.size > MAX_REVIEW_BYTES)
            return rejected(ReviewFileRejection.MALFORMED_JSON, "记录超过 $MAX_REVIEW_BYTES 字节")
        val text = try { decodeStrictUtf8(bytes) }
        catch (e: CharacterCodingException) {
            return rejected(ReviewFileRejection.MALFORMED_JSON, "非法 UTF-8 字节")
        }
        val root = (try { Json.parse(text) }
        catch (e: Json.JsonParseException) {
            return rejected(ReviewFileRejection.MALFORMED_JSON, "JSON 语法错误: ${e.message}")
        }) as? JsonValue.JsonObject
            ?: return rejected(ReviewFileRejection.MALFORMED_JSON, "根必须是 JSON 对象")
        if (hasDuplicateObjectKeys(text))
            return rejected(ReviewFileRejection.MALFORMED_JSON, "对象键重复（含转义等价键）")
        rejectUnknownKeys(root, ROOT_KEYS, "根对象")?.let { return it }
        val version = requiredIntegral(root, "version")
            ?: return if (root.fields["version"] == null)
                rejected(ReviewFileRejection.MISSING_REQUIRED_FIELD, "version")
            else rejected(ReviewFileRejection.UNSUPPORTED_VERSION, "version 必须是整数")
        if (version != SCHEMA_VERSION.toLong())
            return rejected(ReviewFileRejection.UNSUPPORTED_VERSION, "不支持的 schema 版本 $version")
        val profileId = requiredString(root, "profileId") ?: return rejectFormatOrMissing(root, "profileId")
        if (!PROFILE_ID_FORMAT.matches(profileId))
            return rejected(ReviewFileRejection.INVALID_FIELD_FORMAT, "profileId 形状非法")
        if (fileName != null && fileName != expectedFileName(profileId))
            return rejected(ReviewFileRejection.FILE_NAME_MISMATCH, "文件名须为 ${expectedFileName(profileId)}")
        val hashes = mutableListOf<String>()
        for (field in EVIDENCE_HASH_FIELDS) {
            val raw = root.fields[field] ?: return rejected(ReviewFileRejection.MISSING_REQUIRED_FIELD, field)
            val value = (raw as? JsonValue.JsonString)?.value
                ?: return rejected(ReviewFileRejection.INVALID_FIELD_FORMAT, "$field 必须是字符串")
            classifyHash(value)?.let { return rejected(it, "$field 为空串/全零/占位或非法哈希") }
            hashes += value
        }
        if (hashes.toSet().size != EVIDENCE_HASH_FIELDS.size)
            return rejected(
                ReviewFileRejection.PLACEHOLDER_HASH,
                "三份证据哈希必须彼此独立（页面证据/房间读取器证据/描述符是不同工件）",
            )
        val installed = requiredObject(root, "installedVersion") ?: return rejectFormatOrMissing(root, "installedVersion")
        rejectUnknownKeys(installed, INSTALLED_VERSION_KEYS, "installedVersion")?.let { return it }
        val versionName = requiredString(installed, "versionName") ?: return rejectFormatOrMissing(installed, "versionName")
        val versionCode = requiredIntegral(installed, "versionCode") ?: return rejectFormatOrMissing(installed, "versionCode")
        if (versionName.isBlank() || versionCode < 1 || !withinUtf8("$versionName($versionCode)", APP_VERSION_BUDGET))
            return rejected(
                ReviewFileRejection.INVALID_FIELD_FORMAT,
                "安装版本非法（非空 name、code>=1、\"name(code)\" 须在 $APP_VERSION_BUDGET UTF-8 预算内）",
            )
        val validity = requiredObject(root, "validity") ?: return rejectFormatOrMissing(root, "validity")
        rejectUnknownKeys(validity, VALIDITY_KEYS, "validity")?.let { return it }
        val validFrom = requiredIntegral(validity, "validFrom") ?: return rejectFormatOrMissing(validity, "validFrom")
        val expiresAt = requiredIntegral(validity, "expiresAt") ?: return rejectFormatOrMissing(validity, "expiresAt")
        if (validFrom < 0 || expiresAt <= validFrom)
            return rejected(ReviewFileRejection.INVALID_VALIDITY_PERIOD, "须 0<=validFrom<expiresAt")
        val scope = requiredObject(root, "scope") ?: return rejectFormatOrMissing(root, "scope")
        rejectUnknownKeys(scope, SCOPE_KEYS, "scope")?.let { return it }
        val scopeKind = requiredString(scope, "scopeKind") ?: return rejectFormatOrMissing(scope, "scopeKind")
        val title = requiredString(scope, "title") ?: return rejectFormatOrMissing(scope, "title")
        val roomType = requiredIntegral(scope, "roomType") ?: return rejectFormatOrMissing(scope, "roomType")
        val visible = requiredBool(scope, "allowVisibleSnapshots")
            ?: return rejectFormatOrMissing(scope, "allowVisibleSnapshots")
        val sameTitle = requiredBool(scope, "allowSameTitleRooms")
            ?: return rejectFormatOrMissing(scope, "allowSameTitleRooms")
        if (scopeKind != "display_title_class" || title.isBlank() || !withinUtf8(title, TITLE_BUDGET) ||
            roomType !in 1..4 || !visible || !sameTitle
        ) return rejected(
            ReviewFileRejection.INVALID_APPROVAL_SCOPE,
            "审批范围须 display_title_class + 非空标题($TITLE_BUDGET UTF-8) + roomType 1..4 + 双旗标 true",
        )
        return MessageCaptureReviewValidation.Valid(ValidatedMessageCaptureReview(
            profileId = profileId,
            descriptorSha256 = hashes[0],
            pageEvidenceSha256 = hashes[1],
            roomReaderEvidenceSha256 = hashes[2],
            versionName = versionName,
            versionCode = versionCode,
            validFrom = validFrom,
            expiresAt = expiresAt,
            scopeKind = scopeKind,
            title = title,
            roomType = roomType.toInt(),
            allowVisibleSnapshots = visible,
            allowSameTitleRooms = sameTitle,
        ))
    }

    /** 哈希分类：空串/占位词/单字符重复（含全零）/deadbeef 循环→占位；非 64 位小写 hex→格式非法；null=通过。 */
    private fun classifyHash(value: String): ReviewFileRejection? = when {
        value.isBlank() -> ReviewFileRejection.PLACEHOLDER_HASH
        value.lowercase() in PLACEHOLDER_WORDS -> ReviewFileRejection.PLACEHOLDER_HASH
        // Only a heuristic for periods <=8 (e.g. "ab" or "cafebabe"). Period 16 is not
        // rejected by this rule. Passing hash shape checks does not prove evidence exists
        // or authorize calibration; trusted evidence bytes must be checked independently.
        value.length == 64 && hasShortCycle(value.lowercase(), maxCycle = 8) -> ReviewFileRejection.PLACEHOLDER_HASH
        !HASH_FORMAT.matches(value) -> ReviewFileRejection.INVALID_FIELD_FORMAT
        else -> null
    }

    /** 最小周期 ≤ [maxCycle] 判定：取 p=1..min(maxCycle, len/2)，value 整除于 p 且
     *  周期块循环即整个串。 */
    private fun hasShortCycle(v: String, maxCycle: Int): Boolean {
        if (v.length % 2 != 0) return v.all { it == v.first() }
        val n = v.length
        for (p in 1..minOf(maxCycle, n / 2)) {
            if (n % p != 0) continue
            val block = v.substring(0, p)
            if ((0 until n step p).all { v.startsWith(block, it) }) return true
        }
        return false
    }

    private fun rejectUnknownKeys(
        o: JsonValue.JsonObject,
        known: Set<String>,
        where: String,
    ): MessageCaptureReviewValidation.Rejected? {
        val unknown = o.fields.keys.filter { !it.startsWith("_") && it !in known }
        return if (unknown.isEmpty()) null
        else rejected(ReviewFileRejection.MALFORMED_JSON, "$where 含未知字段: ${unknown.joinToString()}")
    }

    /** 缺失或 null→MISSING_REQUIRED_FIELD；存在但类型不符→INVALID_FIELD_FORMAT。 */
    private fun rejectFormatOrMissing(
        parent: JsonValue.JsonObject,
        key: String,
    ): MessageCaptureReviewValidation.Rejected {
        val field = parent.fields[key]
        return if (field == null || field is JsonValue.JsonNull)
            rejected(ReviewFileRejection.MISSING_REQUIRED_FIELD, key)
        else rejected(ReviewFileRejection.INVALID_FIELD_FORMAT, "$key 类型非法")
    }

    private fun requiredString(parent: JsonValue.JsonObject, key: String): String? =
        (parent.fields[key] as? JsonValue.JsonString)?.value

    private fun requiredObject(parent: JsonValue.JsonObject, key: String): JsonValue.JsonObject? =
        parent.fields[key] as? JsonValue.JsonObject

    private fun requiredBool(parent: JsonValue.JsonObject, key: String): Boolean? =
        (parent.fields[key] as? JsonValue.JsonBool)?.value

    /** 仅接受整型文本（拒绝 1.5/1e3）；超 Long 范围返回 null（按类型非法处理）。 */
    private fun requiredIntegral(parent: JsonValue.JsonObject, key: String): Long? =
        (parent.fields[key] as? JsonValue.JsonNumber)?.takeIf { it.isIntegralText }?.raw?.toLongOrNull()

    private fun decodeStrictUtf8(bytes: ByteArray): String =
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()

    /**
     * 共享 Json 解析器允许对象键后者覆盖前者；在已成功解析的原文上扫描重复键（含
     * \u 转义等价键，如 "ver\u0073ion" 与 "version"）。思路与 ProductionProfileRules
     * 同源（503 共享文件只读，不改其行为，本文件独立实现）。
     */
    private fun hasDuplicateObjectKeys(text: String): Boolean {
        val scopes = mutableListOf<MutableSet<String>?>()
        var i = 0
        while (i < text.length) {
            when (text[i]) {
                '{' -> scopes.add(mutableSetOf())
                '[' -> scopes.add(null)
                '}', ']' -> if (scopes.isNotEmpty()) scopes.removeAt(scopes.lastIndex)
                '"' -> {
                    val start = i++
                    while (i < text.length && text[i] != '"') {
                        if (text[i] == '\\') i++
                        i++
                    }
                    val end = i + 1
                    var after = end
                    while (after < text.length && text[after].isWhitespace()) after++
                    if (after < text.length && text[after] == ':' && scopes.lastOrNull() != null) {
                        val key = (Json.parse(text.substring(start, end)) as JsonValue.JsonString).value
                        if (!scopes.last()!!.add(key)) return true
                    }
                }
            }
            i++
        }
        return false
    }

    /** 与 MessageCollectionProfiles.withinUtf8 同语义：字符数与 UTF-8 字节数都不得超预算。 */
    private fun withinUtf8(value: String, max: Int) =
        value.length <= max && value.toByteArray(Charsets.UTF_8).size <= max

    private fun rejected(reason: ReviewFileRejection, detail: String) =
        MessageCaptureReviewValidation.Rejected(reason, detail)
}
