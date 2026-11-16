package cn.worktool.open.core.protocol

import cn.worktool.open.core.protocol.delivery.OrdinarySendAuthorityV1
import cn.worktool.open.core.protocol.reliable.ReliableJson
import java.io.File
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class OrdinarySendAuthorityContractTest {
    @Test fun sharedSafeIntegerUnicodeAndUnknownFieldVector() {
        val vector = ReliableJson.parse(File("../../../protocol/fixtures/ordinary-send-authority-v1.json").readText()).jsonObject
        val item = vector.getValue("item").jsonObject
        assertEquals(vector.getValue("payloadDigest").jsonPrimitive.content, OrdinarySendAuthorityV1.payloadDigest(item))
        for (invalid in listOf(
            """{"type":203,"type":203}""", """{"type":203,"other":1.25}""", """{"type":203,"other":9007199254740992}""",
        )) assertThrows(IllegalArgumentException::class.java) { ReliableJson.parse(invalid) }
    }
}
