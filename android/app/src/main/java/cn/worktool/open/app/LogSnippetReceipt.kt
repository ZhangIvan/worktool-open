package cn.worktool.open.app

import cn.worktool.open.core.protocol.WeworkMessageBean
import kotlinx.serialization.json.*

/** Original socket3 log/metaJson field family; bounded zcode privacy metadata, not file paths. */
internal object LogSnippetReceipt {
    fun attach(receipt: WeworkMessageBean, captured: List<WeworkMessageBean>): WeworkMessageBean {
        if (receipt.type != 514 || receipt.errorCode != 0) return receipt
        val body = captured.singleOrNull()?.takeIf { it.type == 514 } ?: return receipt
        val log = body.extraString("log") ?: error("Missing log snippet")
        check(log.isNotEmpty() && log.length <= LogSnippetCollector.MAX_BASE64_BYTES)
        val source = body.extras["metaJson"] as? JsonObject ?: error("Missing log metadata")
        val meta = Json.parseToJsonElement(receipt.metaJson ?: "{}").jsonObject.toMutableMap()
        for ((key, required) in mapOf("compression" to "gzip", "encoding" to "base64", "charset" to "utf-8")) {
            check(source[key]?.jsonPrimitive?.content == required)
            meta[key] = JsonPrimitive(required)
        }
        check(source["truncated"]?.jsonPrimitive?.content == "false")
        meta["truncated"] = JsonPrimitive(false)
        for (key in listOf("originalBytes", "compressedBytes", "payloadBytes", "excludedSensitiveLines")) {
            val count = source[key]?.jsonPrimitive?.content?.toLongOrNull() ?: error("Missing log size")
            check(count >= 0)
            if(key == "originalBytes") check(count <= LogSnippetCollector.MAX_RAW_BYTES)
            if(key == "payloadBytes") check(count == log.length.toLong())
            meta[key] = JsonPrimitive(count)
        }
        return receipt.copy(rawMsg = null, metaJson = JsonObject(meta).toString(), extras = receipt.extras + ("log" to JsonPrimitive(log)))
    }
}
