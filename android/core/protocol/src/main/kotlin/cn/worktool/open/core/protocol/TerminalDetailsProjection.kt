package cn.worktool.open.core.protocol

import kotlinx.serialization.json.*

/** Candidate business projection, NOT an authentication or delivery assertion.
 * The transport codec remains transparent: filtering before signature verification
 * would change signed content. Only the fresh terminal-result producer calls attach.
 */
object TerminalDetailsProjection {
    const val FIELD = "terminalDetails"
    const val MAX_BYTES = 32768
    const val MAX_CELLS = 256
    private val keys = setOf("version", "commandType", "targetCount", "unitCount", "coverage", "cells")
    private val cellKeys = setOf("targetIndex", "unitIndex", "state", "errorCode")
    private fun integer(o: JsonObject, key: String): Int? =
        (o[key] as? JsonPrimitive)?.takeIf { !it.isString }?.content
            ?.takeIf { it.matches(Regex("0|[1-9][0-9]*")) }?.toIntOrNull()
    private fun string(o: JsonObject, key: String): String? =
        (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** Whole-detail rejection leaves the original result untouched. Dimensions, if
     * supplied, must come from the corresponding normalized plan, not raw arrays.
     * JsonElement parsing has already collapsed duplicate keys; this is not a raw-byte receiver.
     */
    fun accept(raw: JsonElement?, commandType: Int, targets: Int? = null, units: Int? = null): JsonObject? {
        val obj = raw as? JsonObject ?: return null
        if (obj.keys != keys || obj.toString().toByteArray(Charsets.UTF_8).size > MAX_BYTES) return null
        if (commandType !in setOf(229, 238) || integer(obj, "version") != 1 ||
            integer(obj, "commandType") != commandType || string(obj, "coverage") != "COMPLETE") return null
        val t = integer(obj, "targetCount") ?: return null
        val u = integer(obj, "unitCount") ?: return null
        if (t !in 1..MAX_CELLS || u !in 1..MAX_CELLS || t.toLong() * u > MAX_CELLS ||
            (targets != null && targets != t) || (units != null && units != u)) return null
        val cells = obj["cells"] as? JsonArray ?: return null
        if (cells.size != t * u) return null
        val cleanCells = ArrayList<JsonElement>(cells.size)
        for ((i, rawCell) in cells.withIndex()) {
            val cell = rawCell as? JsonObject ?: return null
            if (cell.keys != cellKeys || integer(cell, "targetIndex") != i / u ||
                integer(cell, "unitIndex") != i % u) return null
            val state = string(cell, "state") ?: return null
            val code = integer(cell, "errorCode") ?: return null
            when (state) {
                "LOCAL_COMPLETED" -> if (code != 0) return null
                "LOCAL_FAILED" -> if (code == 0) return null
                "UNKNOWN", "NOT_ATTEMPTED" -> Unit
                else -> return null
            }
            cleanCells += buildJsonObject {
                put("targetIndex", i / u); put("unitIndex", i % u)
                put("state", state); put("errorCode", code)
            }
        }
        return buildJsonObject {
            put("version", 1); put("commandType", commandType)
            put("targetCount", t); put("unitCount", u); put("coverage", "COMPLETE")
            put("cells", JsonArray(cleanCells))
        }
    }

    /** Fresh ExecResult only. Caller owns commandId/attempt/terminal binding.
     * Same-name extras can never override the explicitly supplied validated detail.
     * This function does not process inbound signed data or persisted raw frames.
     */
    fun attach(legacy: WeworkMessageBean, detail: JsonElement?): WeworkMessageBean {
        val extras = legacy.extras - FIELD
        val accepted = if (legacy.errorCode != null) accept(detail, legacy.type) else null
        return legacy.copy(extras = if (accepted == null) extras else extras + (FIELD to accepted))
    }
}
