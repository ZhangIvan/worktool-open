package cn.worktool.open.core.protocol.reliable

import kotlinx.serialization.json.*

/** Narrow interoperable v1 profile, deliberately not a claim of arbitrary-number RFC8785 support. */
object ReliableJson {
    fun validate(value: JsonElement, depth: Int = 0) {
        require(depth <= 32) { "Reliable JSON depth exceeds 32" }
        when(value) {
            is JsonObject -> value.forEach { (key,v) -> string(key);validate(v, depth+1) }
            is JsonArray -> value.forEach { validate(it, depth+1) }
            is JsonPrimitive -> if(value.isString) string(value.content) else if(value != JsonNull && value.content !in setOf("true","false")) {
                require(value.content.matches(Regex("-?(0|[1-9][0-9]*)")))
                val n=value.content.toLongOrNull() ?: error("Unsupported reliable number")
                require(n in -9007199254740991L..9007199254740991L)
            }
        }
    }
    private fun string(s: String) {
        var i=0
        while(i<s.length) {
            val c=s[i++]
            require(c!='\uFFFD') { "Unsupported replacement character" }
            if(c.isHighSurrogate()) { require(i<s.length && s[i].isLowSurrogate());i++ }
            else require(!c.isLowSurrogate())
        }
    }
    fun parse(raw: String): JsonElement {
        val parsed=Json.parseToJsonElement(raw)
        // Parsing first validates grammar; this lexical pass preserves duplicate member evidence.
        var i=0
        fun whitespace() { while(i<raw.length && raw[i].isWhitespace()) i++ }
        fun tokenString(): String {
            val start=i++;var escaped=false
            while(i<raw.length) { val c=raw[i++];if(!escaped && c=='"') break;escaped=if(escaped) false else c=='\\' }
            return Json.parseToJsonElement(raw.substring(start,i)).jsonPrimitive.content
        }
        fun value() {
            whitespace()
            when(raw[i]) {
                '{' -> { i++;whitespace();val keys=HashSet<String>()
                    if(raw[i]=='}') { i++;return }
                    while(true) { whitespace();require(keys.add(tokenString())) { "Duplicate reliable JSON key" };whitespace();i++;value();whitespace()
                        if(raw[i++]=='}') break }
                }
                '[' -> { i++;whitespace();if(raw[i]==']') { i++;return };while(true) { value();whitespace();if(raw[i++]==']') break } }
                '"' -> tokenString()
                else -> { while(i<raw.length && raw[i] !in ",]} \r\n\t") i++ }
            }
        }
        value();validate(parsed);return parsed
    }
}
