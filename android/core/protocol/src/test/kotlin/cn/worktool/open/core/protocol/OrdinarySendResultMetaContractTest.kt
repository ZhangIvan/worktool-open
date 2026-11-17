package cn.worktool.open.core.protocol

import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP-6 (2026-11-17): LOCAL_SENT 跨端契约的产端绑定。
 * protocol/fixtures/ordinary-send-result-meta.json 是唯一共享样本：metaJson 段固化
 * DeviceSessionLoop 产端写入字段（localTextSent → executionEvidence/recipientDelivery；
 * deviceDryRun → deviceDryRun），管理台 hasLocalSendEvidence 消费同一文件
 * (test/admin_local_send_evidence.spec.mjs)。字段改名时本测试与该 spec 同步变红。
 * 产端行为断言（写入/不写入路径）在 ReliableCommandSessionTest；此处锁字段名与值域。
 */
class OrdinarySendResultMetaContractTest {
    @Test fun sharedVectorMatchesProducerFieldShape() {
        val fixtures = generateSequence(File(".").canonicalFile) { it.parentFile }
            .map { File(it, "protocol/fixtures/ordinary-send-result-meta.json") }
            .first { it.isFile }
        val root = fixtures.readText().let { kotlinx.serialization.json.Json.parseToJsonElement(it).jsonObject }
        val cases = (root.getValue("cases") as JsonArray).map { it.jsonObject }
        assertEquals(listOf("local-sent", "device-dry-run-claim", "plain-receipt"), cases.map { it.getValue("id").jsonPrimitive.content })

        val local = cases[0].getValue("metaJson").jsonObject
        assertEquals("synthetic-203-0001", local.getValue("dispatchId").jsonPrimitive.content)
        assertEquals("LOCAL_SENT", local.getValue("executionEvidence").jsonPrimitive.content)
        assertEquals("UNKNOWN", local.getValue("recipientDelivery").jsonPrimitive.content)
        assertFalse("local-sent metaJson never carries deviceDryRun", "deviceDryRun" in local)

        val dry = cases[1].getValue("metaJson").jsonObject
        assertTrue("deviceDryRun" in dry)
        assertFalse("dry-run metaJson never claims LOCAL_SENT", "executionEvidence" in dry)

        val plain = cases[2].getValue("metaJson").jsonObject
        assertEquals(setOf("dispatchId"), plain.keys)
    }
}
