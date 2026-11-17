package cn.worktool.open.core.protocol

import cn.worktool.open.core.protocol.delivery.OrdinarySendAuthorityV1
import cn.worktool.open.core.protocol.reliable.ReliableJson
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OrdinarySendAuthorityContractTest {
    @Test fun sharedSafeIntegerUnicodeAndUnknownFieldVector() {
        val vector = ReliableJson.parse(File("../../../protocol/fixtures/ordinary-send-authority-v1.json").readText()).jsonObject
        val item = vector.getValue("item").jsonObject
        assertEquals(vector.getValue("payloadDigest").jsonPrimitive.content, OrdinarySendAuthorityV1.payloadDigest(item))
        for (invalid in listOf(
            """{"type":203,"type":203}""", """{"type":203,"other":1.25}""", """{"type":203,"other":9007199254740992}""",
        )) assertThrows(IllegalArgumentException::class.java) { ReliableJson.parse(invalid) }

        // WP-6 (2026-11-17): the full server-minted stamp is a shared cross-end vector.
        // The app only verifies, never recomputes, the owner digest; here we lock the
        // exact field set and every relation the app parser enforces on it.
        val stamp = vector.getValue("stamp").jsonObject
        assertEquals(
            setOf("version", "deviceId", "tokenVersion", "ownerDigest", "createdAt", "expiresAt", "payloadDigest"),
            stamp.keys,
        )
        assertEquals(1L, stamp.getValue("version").jsonPrimitive.longOrNull)
        assertEquals(3L, stamp.getValue("tokenVersion").jsonPrimitive.longOrNull)
        assertEquals("synthetic-device-0001", stamp.getValue("deviceId").jsonPrimitive.content)
        val createdAt = stamp.getValue("createdAt").jsonPrimitive.longOrNull!!
        val expiresAt = stamp.getValue("expiresAt").jsonPrimitive.longOrNull!!
        assertEquals(OrdinarySendAuthorityV1.TTL_MILLIS, expiresAt - createdAt)
        assertEquals(createdAt, item.getValue("ts").jsonPrimitive.longOrNull)
        assertEquals(createdAt, item.getValue("originalCreatedAt").jsonPrimitive.longOrNull)
        assertTrue((item.getValue("epoch").jsonPrimitive.longOrNull ?: 0L) > 0)
        val hex64 = Regex("[0-9a-f]{64}")
        val owner = stamp.getValue("ownerDigest").jsonPrimitive.content
        val digest = stamp.getValue("payloadDigest").jsonPrimitive.content
        assertTrue(hex64.matches(owner))
        assertTrue(hex64.matches(digest))
        assertEquals(OrdinarySendAuthorityV1.payloadDigest(item), digest)
        assertEquals(5, (vector.getValue("ownerScope") as kotlinx.serialization.json.JsonArray).size)
    }
}
