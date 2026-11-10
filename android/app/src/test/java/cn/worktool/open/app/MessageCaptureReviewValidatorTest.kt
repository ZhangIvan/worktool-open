package cn.worktool.open.app

import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

/**
 * E-prep 离线测试（CALIBRATION-READINESS 路径 E，SYSTEM-ACCEPTANCE-PLAN P1）。
 * 全部为合成记录——哈希来自合成字符串的 SHA-256，绝不使用任何真实取证数据。
 * TODO(CALIBRATION-C/D/E)：真实 review 记录落地后，以真实证据哈希复跑同 schema。
 */
class MessageCaptureReviewValidatorTest {

    /** 原始 JSON 数字注入（非整型/指数/负数等负例）。 */
    private data class Raw(val text: String)

    /** 合成 review 记录构建器：字段置 null=从 JSON 中移除该成员（缺失负例）。 */
    private class Review(
        var version: Any? = 1L,
        var profileId: Any? = "synthetic-review-1",
        var descriptorSha256: Any? = DESCRIPTOR_HASH,
        var pageEvidenceSha256: Any? = PAGE_HASH,
        var roomReaderEvidenceSha256: Any? = ROOM_READER_HASH,
        var versionName: Any? = "5.0.13",
        var versionCode: Any? = 84802L,
        var validFrom: Any? = 1762300000000L,
        var expiresAt: Any? = 1893456000000L,
        var scopeKind: Any? = "display_title_class",
        var title: Any? = "synthetic-room",
        var roomType: Any? = 1L,
        var allowVisibleSnapshots: Any? = true,
        var allowSameTitleRooms: Any? = true,
        var extraRootKey: String? = null,
    )

    private fun Review.json(): String {
        fun m(key: String, value: Any?): String? = when (value) {
            null -> null
            is String -> "\"$key\":" + jsonString(value)
            is Long -> "\"$key\":$value"
            is Boolean -> "\"$key\":$value"
            is Raw -> "\"$key\":${value.text}"
            else -> error("unsupported fixture value")
        }
        return listOfNotNull(
            m("version", version), m("profileId", profileId),
            m("descriptorSha256", descriptorSha256),
            m("pageEvidenceSha256", pageEvidenceSha256),
            m("roomReaderEvidenceSha256", roomReaderEvidenceSha256),
            extraRootKey?.let { "\"$it\":1" },
            "\"installedVersion\":{" + listOfNotNull(m("versionName", versionName), m("versionCode", versionCode)).joinToString(",") + "}",
            "\"validity\":{" + listOfNotNull(m("validFrom", validFrom), m("expiresAt", expiresAt)).joinToString(",") + "}",
            "\"scope\":{" + listOfNotNull(
                m("scopeKind", scopeKind), m("title", title), m("roomType", roomType),
                m("allowVisibleSnapshots", allowVisibleSnapshots), m("allowSameTitleRooms", allowSameTitleRooms),
            ).joinToString(",") + "}",
        ).joinToString(",", "{", "}")
    }

    private fun jsonString(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun validJson() = Review().json()

    private fun rejectionOf(json: String, fileName: String? = null): ReviewFileRejection {
        val result = MessageCaptureReviewValidator.validate(json.toByteArray(Charsets.UTF_8), fileName)
        assertTrue("expected rejection but was $result", result is MessageCaptureReviewValidation.Rejected)
        return (result as MessageCaptureReviewValidation.Rejected).reason
    }

    private fun rejectionOf(bytes: ByteArray): ReviewFileRejection {
        val result = MessageCaptureReviewValidator.validate(bytes)
        assertTrue("expected rejection but was $result", result is MessageCaptureReviewValidation.Rejected)
        return (result as MessageCaptureReviewValidation.Rejected).reason
    }

    @Test fun validRecordPassesAndExposesEveryApprovedField() {
        val fileName = "message-capture-review-synthetic-review-1.json"
        assertEquals(fileName, MessageCaptureReviewValidator.expectedFileName("synthetic-review-1"))
        val result = MessageCaptureReviewValidator.validate(validJson().toByteArray(Charsets.UTF_8), fileName)
        assertEquals(
            MessageCaptureReviewValidation.Valid(ValidatedMessageCaptureReview(
                profileId = "synthetic-review-1",
                descriptorSha256 = DESCRIPTOR_HASH,
                pageEvidenceSha256 = PAGE_HASH,
                roomReaderEvidenceSha256 = ROOM_READER_HASH,
                versionName = "5.0.13",
                versionCode = 84802L,
                validFrom = 1762300000000L,
                expiresAt = 1893456000000L,
                scopeKind = "display_title_class",
                title = "synthetic-room",
                roomType = 1,
                allowVisibleSnapshots = true,
                allowSameTitleRooms = true,
            )),
            result,
        )
        // `_` 前缀注释键允许；不提供文件名时不做命名检查。
        assertTrue(MessageCaptureReviewValidator.validate(
            (validJson().dropLast(1) + ",\"_comment\":\"synthetic reviewer note\"}").toByteArray(), fileName,
        ) is MessageCaptureReviewValidation.Valid)
        assertTrue(MessageCaptureReviewValidator.validate(validJson().toByteArray()) is MessageCaptureReviewValidation.Valid)
    }

    @Test fun missingEachRequiredFieldIsRejected() {
        val fields = listOf(
            "version", "profileId", "descriptorSha256", "pageEvidenceSha256", "roomReaderEvidenceSha256",
            "versionName", "versionCode", "validFrom", "expiresAt",
            "scopeKind", "title", "roomType", "allowVisibleSnapshots", "allowSameTitleRooms",
        )
        for (field in fields) {
            val review = Review().apply { setField(this, field, null) }
            assertEquals("field=$field", ReviewFileRejection.MISSING_REQUIRED_FIELD, rejectionOf(review.json()))
        }
    }

    private fun setField(review: Review, field: String, value: Any?) {
        when (field) {
            "version" -> review.version = value
            "profileId" -> review.profileId = value
            "descriptorSha256" -> review.descriptorSha256 = value
            "pageEvidenceSha256" -> review.pageEvidenceSha256 = value
            "roomReaderEvidenceSha256" -> review.roomReaderEvidenceSha256 = value
            "versionName" -> review.versionName = value
            "versionCode" -> review.versionCode = value
            "validFrom" -> review.validFrom = value
            "expiresAt" -> review.expiresAt = value
            "scopeKind" -> review.scopeKind = value
            "title" -> review.title = value
            "roomType" -> review.roomType = value
            "allowVisibleSnapshots" -> review.allowVisibleSnapshots = value
            "allowSameTitleRooms" -> review.allowSameTitleRooms = value
        }
    }

    @Test fun malformedDuplicateUnknownOversizedOrNonUtf8RecordsAreRejected() {
        assertEquals(ReviewFileRejection.MALFORMED_JSON, rejectionOf("{"))
        assertEquals(ReviewFileRejection.MALFORMED_JSON, rejectionOf("not-json"))
        assertEquals(ReviewFileRejection.MALFORMED_JSON, rejectionOf(validJson() + " x"))
        assertEquals(ReviewFileRejection.MALFORMED_JSON,
            rejectionOf(validJson().replace("\"version\":1,", "\"version\":1,\"version\":1,")))
        assertEquals(ReviewFileRejection.MALFORMED_JSON,
            rejectionOf(validJson().replace("\"version\":1,", "\"version\":1,\"ver\\u0073ion\":1,")))
        assertEquals(ReviewFileRejection.MALFORMED_JSON,
            rejectionOf(Review().apply { extraRootKey = "typo" }.json()))
        assertEquals(ReviewFileRejection.MALFORMED_JSON,
            rejectionOf(validJson().replace("\"scopeKind\":\"display_title_class\"",
                "\"scopeKind\":\"display_title_class\",\"extra\":1")))
        assertEquals(ReviewFileRejection.MALFORMED_JSON,
            rejectionOf(Review().apply { title = "a".repeat(70 * 1024) }.json()))
        // 非法 UTF-8 字节序列（0xFF 在 UTF-8 中永不合法）。
        assertEquals(ReviewFileRejection.MALFORMED_JSON,
            rejectionOf(validJson().toByteArray(Charsets.UTF_8) + byteArrayOf(0xff.toByte(), 0x28.toByte())))
    }

    @Test fun placeholderHashStringsAreExplicitlyRejected() {
        for (bad in listOf(
            "", " ",                                        // 空串
            "0".repeat(64), "f".repeat(64), "a".repeat(64), // 全零/单字符重复
            "deadbeef".repeat(8),                            // 经典伪装哈希
            "TODO", "placeholder", "N/A", "tbd",            // 占位词（lowercase 判定，大小写不敏感）
        )) {
            assertEquals("hash=$bad", ReviewFileRejection.PLACEHOLDER_HASH,
                rejectionOf(Review().apply { pageEvidenceSha256 = bad }.json()))
        }
        // 三份证据哈希彼此相同 = 伪装填充（不同工件不可能同哈希）。
        assertEquals(ReviewFileRejection.PLACEHOLDER_HASH,
            rejectionOf(Review().apply { descriptorSha256 = PAGE_HASH; roomReaderEvidenceSha256 = PAGE_HASH }.json()))
    }

    @Test fun malformedHashShapesAreRejectedAsFormatErrors() {
        for (bad in listOf("a".repeat(63), "a".repeat(65), "z".repeat(63) + "a", "A1b2c3d4e5f6a7b8".repeat(4))) {
            assertEquals("hash=$bad", ReviewFileRejection.INVALID_FIELD_FORMAT,
                rejectionOf(Review().apply { roomReaderEvidenceSha256 = bad }.json()))
        }
    }

    @Test fun invalidFieldFormatsAreRejected() {
        for (case in listOf(
            Review().apply { versionName = "" } to "versionName blank",
            Review().apply { versionName = "中".repeat(43) } to "combined >128 UTF-8",
            Review().apply { versionCode = 0L } to "versionCode 0",
            Review().apply { versionCode = -1L } to "versionCode -1",
            Review().apply { versionCode = Raw("1.5") } to "fraction code",
            Review().apply { versionCode = Raw("1e3") } to "exponent code",
            Review().apply { versionCode = "84802" } to "string code",
            Review().apply { profileId = "has space" } to "profileId shape",
            Review().apply { profileId = "x".repeat(129) } to "profileId length",
            Review().apply { roomType = "1" } to "string roomType",
            Review().apply { roomType = Raw("1.5") } to "fraction roomType",
        )) {
            assertEquals(case.second, ReviewFileRejection.INVALID_FIELD_FORMAT, rejectionOf(case.first.json()))
        }
    }

    @Test fun validityPeriodRulesAreEnforced() {
        for (case in listOf(
            Review().apply { expiresAt = 1762300000000L } to "equal",
            Review().apply { expiresAt = 1762299999999L } to "inverted",
            Review().apply { validFrom = Raw("-1") } to "negative",
        )) {
            assertEquals(case.second, ReviewFileRejection.INVALID_VALIDITY_PERIOD, rejectionOf(case.first.json()))
        }
    }

    @Test fun approvalScopeRulesAreEnforced() {
        for (case in listOf(
            Review().apply { scopeKind = "unique_identity" } to "wrong scopeKind",
            Review().apply { roomType = 0L } to "roomType 0",
            Review().apply { roomType = 5L } to "roomType 5",
            Review().apply { allowVisibleSnapshots = false } to "visible opt-in false",
            Review().apply { allowSameTitleRooms = false } to "same-title opt-in false",
            Review().apply { title = "" } to "blank title",
            Review().apply { title = "中".repeat(342) } to "title 1026B over budget",
        )) {
            assertEquals(case.second, ReviewFileRejection.INVALID_APPROVAL_SCOPE, rejectionOf(case.first.json()))
        }
        // 1024 UTF-8 字节边界在预算内必须通过。
        assertTrue(MessageCaptureReviewValidator.validate(
            Review().apply { title = "中".repeat(341) + "a" }.json().toByteArray()
        ) is MessageCaptureReviewValidation.Valid)
    }

    @Test fun unsupportedVersionAndFileNameMismatchAreRejected() {
        assertEquals(ReviewFileRejection.UNSUPPORTED_VERSION, rejectionOf(Review().apply { version = 2L }.json()))
        assertEquals(ReviewFileRejection.UNSUPPORTED_VERSION, rejectionOf(Review().apply { version = Raw("1.5") }.json()))
        assertEquals(ReviewFileRejection.UNSUPPORTED_VERSION, rejectionOf(Review().apply { version = "1" }.json()))
        assertEquals(ReviewFileRejection.FILE_NAME_MISMATCH,
            rejectionOf(validJson(), "message-capture-review-other-id.json"))
        assertEquals(ReviewFileRejection.FILE_NAME_MISMATCH, rejectionOf(validJson(), "review.json"))
    }

    companion object {
        private fun sha256Hex(s: String): String = MessageDigest.getInstance("SHA-256")
            .digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

        /** 三份互不相同的合成哈希（真实 SHA-256 输出，来源为合成字符串）。 */
        private val PAGE_HASH = sha256Hex("synthetic-page-evidence")
        private val ROOM_READER_HASH = sha256Hex("synthetic-room-reader-evidence")
        private val DESCRIPTOR_HASH = sha256Hex("synthetic-descriptor")
    }

    // ---- F-8（独审）：任意短周期循环哈希族拒绝泛化 ----

    @org.junit.Test
    fun shortCycleHashesRejectedGenerically() {
        val m = MessageCaptureReviewValidator::class.java.getDeclaredMethod("classifyHash", String::class.java)
        m.isAccessible = true
        org.junit.Assert.assertNotNull(m.invoke(MessageCaptureReviewValidator, "ab".repeat(32)))            // 周期2
        org.junit.Assert.assertNotNull(m.invoke(MessageCaptureReviewValidator, "cafebabe".repeat(8)))       // 周期8
        org.junit.Assert.assertNotNull(m.invoke(MessageCaptureReviewValidator, "0f".repeat(32)))            // 周期2（数字hex）
        org.junit.Assert.assertNull(m.invoke(MessageCaptureReviewValidator, "0123456789abcdef".repeat(4)))  // 周期16 合法形状不属占位
    }
}
