package cn.worktool.open.core.protocol.reliable

import kotlinx.serialization.json.*

/** Public-producer shape checks mirror server reliable admission, not business completion. */
object ReliablePayload {
    private val reportTypes=setOf(101,301,302,904,102,103,104,105,511,512,513,515)
    fun validate(purpose: String,payload: JsonArray,expectedCommandType: Int? = null) {
        require(payload.isNotEmpty())
        payload.forEach { element ->
            val item=element as? JsonObject ?: error("Report/result must be object")
            val type=(item["type"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: error("Invalid type")
            val error=(item["errorCode"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
            val isResult=type in 201..509 && error!=null
            if(purpose=="result") {
                require(payload.size==1 && isResult) { "Reliable result requires type201..509 and integer errorCode" }
                require(expectedCommandType==null || expectedCommandType==type) { "Command/result type conflict" }
                listOf("errorReason","runTime","metaJson","rawMsg").forEach { key ->
                    item[key]?.takeIf { it!=JsonNull }?.let { require(it is JsonPrimitive && it.isString) { "Invalid result $key" } }
                }
                item["timeCost"]?.takeIf { it!=JsonNull }?.let { require(it is JsonPrimitive && !it.isString && it.longOrNull!=null) }
                listOf("successList","failList").forEach { key ->
                    item[key]?.takeIf { it!=JsonNull }?.let { v -> require(v is JsonArray && v.all { it is JsonPrimitive && it.isString }) }
                }
            } else {
                require(purpose=="report" && type in reportTypes && !isResult) { "Unsupported reliable report class" }
            }
        }
    }
}
