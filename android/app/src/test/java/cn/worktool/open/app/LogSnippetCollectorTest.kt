package cn.worktool.open.app
import cn.worktool.open.core.protocol.WeworkMessageBean
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.util.Base64
import java.util.zip.GZIPInputStream

class LogSnippetCollectorTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun decode(value: String) = GZIPInputStream(Base64.getDecoder().decode(value).inputStream()).bufferedReader().readText()
    @Test fun correlationExceptionCannotSplitCompositeSecretsOrAcceptWrongFields() {
        val id="123e4567-e89b-12d3-a456-426614174000"
        val dir=temporary.newFolder()
        java.io.File(dir,"worktool_(2026_01_01).log").writeText(listOf(
            "commandId=$id safe", "commandId=prefix$id", "commandId=${id}suffix",
            "commandId=$id.trailing", "payload=$id", "token=$id",
            "{\"messageId\":\"$id\",\"status\":\"done\"}").joinToString("\n"))
        val result=LogSnippetCollector(dir).byMessage(id)!!
        val body=decode(result.payloadBase64)
        assertEquals("5",result.meta["excludedSensitiveLines"])
        assertTrue(body.contains("safe"));assertTrue(body.contains("done"))
        for(part in listOf(id,"prefix","suffix","trailing","payload","token"))assertFalse(body.contains(part))
    }
    @Test fun explicitlyRequestedUuidRemainsUsableButOtherOpaqueCredentialsAreExcluded() {
        val id="123e4567-e89b-12d3-a456-426614174000"
        val secret="aBcD0123456789xYz9876543210zYx1234567890"
        val dir=temporary.newFolder()
        java.io.File(dir,"worktool_(2026_01_01).log").writeText("commandId=$id state=finished\ncommandId=$id payload=$secret\n")
        val result=LogSnippetCollector(dir).byMessage(id)!!
        val body=decode(result.payloadBase64)
        assertFalse(body.contains(id));assertTrue(body.contains("ZCODE-CORRELATION-ID"));assertTrue(body.contains("state=finished"));assertFalse(body.contains(secret))
        assertEquals("1",result.meta["excludedSensitiveLines"])
    }
    @Test fun credentialsInJsonHeadersAndAssignmentsCannotSurviveGzipExport() {
        val dir=temporary.newFolder()
        java.io.File(dir,"worktool_(2026_01_01).log").writeText(
            "match {\"token\":\"abc-private\"}\nmatch Authorization: Bearer xyz-private\nmatch password=pwd-private\nmatch safe-line\n")
        val result=LogSnippetCollector(dir).byMessage("match")!!
        val body=decode(result.payloadBase64)
        for(secret in listOf("abc-private","xyz-private","pwd-private"))assertFalse(body.contains(secret))
        assertTrue(body.contains("safe-line"));assertEquals("3",result.meta["excludedSensitiveLines"])
    }
    @Test fun enumeratesActualDatesAcrossYearWithoutGuessingCurrentYear() {
        val dir=temporary.newFolder()
        java.io.File(dir,"worktool_(2025_12_31).log").writeText("[12-31 23:59:59.001] synthetic-old\n")
        java.io.File(dir,"worktool_(2026_01_01).log").writeText("[01-01 00:00:00.001] synthetic-new\n")
        java.io.File(dir,"other.log").writeText("[01-01 00:00:00.001] not-owned\n")
        val result=LogSnippetCollector(dir).byRange("2025-12-31 23:59:58","2026-01-01 00:00:01")!!
        val body=decode(result.payloadBase64)
        assertTrue(body.contains("synthetic-old"));assertTrue(body.contains("synthetic-new"));assertFalse(body.contains("not-owned"))
        assertFalse(result.meta.toString().contains(dir.path))
        assertNull(LogSnippetCollector(dir).byRange("2024-12-31 00:00:00","2024-12-31 23:59:59"))
    }
    @Test fun messageLookupFindsOlderFileAndRedactsBeforeCompression() {
        val dir=temporary.newFolder()
        java.io.File(dir,"worktool_(2025_12_31).log").writeText("[12-31 23:59:59] synthetic-msg phone=13800138000\n")
        java.io.File(dir,"worktool_(2026_01_01).log").writeText("[01-01 00:00:00] other\n")
        val body=decode(LogSnippetCollector(dir).byMessage("synthetic-msg")!!.payloadBase64)
        assertTrue(body.contains("synthetic-msg"));assertFalse(body.contains("13800138000"))
    }
    @Test fun excessiveRawTextFailsClosedWithoutBody() {
        val dir=temporary.newFolder()
        java.io.File(dir,"worktool_(2026_01_01).log").writeText("match x ".repeat(LogSnippetCollector.MAX_RAW_BYTES / 8 + 1))
        val result=LogSnippetCollector(dir).byMessage("match")!!
        assertTrue(result.truncated);assertEquals("",result.payloadBase64)
    }
    @Test fun actualReceiptUsesLogAndStringMetaNotRawMsgOrFileBase64() {
        val dir=temporary.newFolder();java.io.File(dir,"worktool_(2026_01_01).log").writeText("synthetic-msg")
        val result=LogSnippetCollector(dir).byMessage("synthetic-msg")!!
        val body=WeworkMessageBean(type=514,extras=buildJsonObject {
            put("log",result.payloadBase64);put("metaJson",buildJsonObject { result.meta.forEach { (k,v)->put(k,v) };put("logFilePath","private-path") })
        })
        val receipt=WeworkMessageBean(type=514,errorCode=0,metaJson="{\"dispatchId\":\"synthetic-command\"}")
        val projected=LogSnippetReceipt.attach(receipt,listOf(body))
        assertEquals(result.payloadBase64,projected.extraString("log"));assertNull(projected.rawMsg)
        val meta=Json.parseToJsonElement(projected.metaJson!!).jsonObject
        assertEquals("synthetic-command",meta["dispatchId"]!!.jsonPrimitive.content)
        assertFalse(meta.containsKey("logFilePath"));assertFalse(meta["originalBytes"]!!.jsonPrimitive.isString)
        assertNull(LogSnippetReceipt.attach(receipt.copy(errorCode=1),listOf(body)).extraString("log"))
    }
}
