package cn.worktool.open.feature.executor.runtime

import cn.worktool.open.core.protocol.WeworkMessageBeanSerializer
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.testBindings
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.intent.IntentNormalizer
import cn.worktool.open.feature.executor.intent.NormalizedIntent
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic parser-to-normalizer evidence only; does not validate calendar UI selection. */
class MeetingDateValidationTest {
    private val normalizer = IntentNormalizer(ExecutorRegistry.defaultFullBatch(testBindings()).supportedTypes)
    private val json = Json { ignoreUnknownKeys = true }
    private fun normalize(date: String) = normalizer.normalize(json.decodeFromString(
        WeworkMessageBeanSerializer, """{"type":511,"objectName":"$date"}"""))

    @Test fun impossibleDatesAreRejected() {
        for (date in listOf("2026-02-30", "2026-02-29", "1900-02-29", "2100-02-29",
            "2026-04-31", "2026-06-31", "2026-09-31", "2026-11-31",
            "2026-00-10", "2026-13-10", "2026-01-00", "2026-01-32")) {
            val result = normalize(date)
            assertTrue("Invalid calendar date accepted: $date", result is NormalizedIntent.Invalid)
            val invalid = result as NormalizedIntent.Invalid
            assertEquals(511, invalid.commandType)
            assertEquals("objectName", invalid.field)
            assertEquals("日期格式非法（须 yyyy-MM-dd）", invalid.reason)
        }
    }

    @Test fun validDatesRetainExactValueWithoutClockWindow() {
        for (date in listOf("2000-02-29", "2024-02-29", "2026-02-28", "1900-02-28",
            "2026-01-31", "2026-04-30", "2026-06-30", "2026-09-30", "2026-11-30",
            "2026-12-31", "2027-01-01", "0000-01-01", "0000-02-29", "9999-12-31")) {
            val result = normalize(date)
            assertTrue("Valid date rejected: $date", result is NormalizedIntent.Valid)
            assertEquals(date, ((result as NormalizedIntent.Valid).intent as CommandIntent.GetMeetingInfo).date)
        }
    }

    @Test fun missingAndMalformedDatesStillRejected() {
        for (date in listOf("", " ", "2026/01/01", "2026-1-01", "2026-01-1", " 2026-01-01", "2026-01-01 ", "+2026-01-01", "10000-01-01", "2026-01-01T00:00:00")) {
            val result = normalize(date)
            assertTrue(date, result is NormalizedIntent.Invalid)
            val invalid = result as NormalizedIntent.Invalid
            assertEquals("objectName", invalid.field)
            assertEquals(if (date.isBlank()) "必填（yyyy-MM-dd 会议日期）" else "日期格式非法（须 yyyy-MM-dd）", invalid.reason)
        }
        val bean = json.decodeFromString(WeworkMessageBeanSerializer, """{"type":511}""")
        assertEquals(NormalizedIntent.Invalid(511, "objectName", "必填（yyyy-MM-dd 会议日期）"), normalizer.normalize(bean))
    }

    @Test fun nonStringMeetingDatesKeepRequiredError() {
        for (value in listOf("null", "20260101", "true", "[]", "{}")) {
            val bean = json.decodeFromString(WeworkMessageBeanSerializer, """{"type":511,"objectName":$value}""")
            assertEquals(NormalizedIntent.Invalid(511, "objectName", "必填（yyyy-MM-dd 会议日期）"), normalizer.normalize(bean))
        }
    }

    @Test fun uploadLogDateCompatibilityIsUnchanged() {
        for (payload in listOf("""{"type":510}""", """{"type":510,"logDate":"2026-02-30"}""")) {
            val bean = json.decodeFromString(WeworkMessageBeanSerializer, payload)
            assertTrue(normalizer.normalize(bean) is NormalizedIntent.Valid)
        }
    }
}
