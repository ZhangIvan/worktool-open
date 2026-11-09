package cn.worktool.open.core.protocol

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Pure JSON/business projection only. No signer, verifier, session or canonicalizer.
 * Reflection lets this exact test source fail on the pre-wiring candidate.
 */
class TerminalDetailsProjectionTest {
    private val codec = EnvelopeCodec()
    private fun valid(): JsonObject = Json.parseToJsonElement("""{"version":1,"commandType":238,"targetCount":1,"unitCount":2,"coverage":"COMPLETE","cells":[{"targetIndex":0,"unitIndex":0,"state":"LOCAL_COMPLETED","errorCode":0},{"targetIndex":0,"unitIndex":1,"state":"UNKNOWN","errorCode":0}]}""").jsonObject
    private fun accept(value: JsonElement?, type: Int = 238, t: Int? = 1, u: Int? = 2): JsonObject? {
        val c = try { Class.forName("cn.worktool.open.core.protocol.TerminalDetailsProjection") }
            catch (_: ClassNotFoundException) { fail("terminal result strict projection is missing"); return null }
        return c.getMethod("accept", JsonElement::class.java, Int::class.javaPrimitiveType,
            Int::class.javaObjectType, Int::class.javaObjectType).invoke(c.getField("INSTANCE").get(null), value, type, t, u) as JsonObject?
    }
    private fun attach(bean: WeworkMessageBean, value: JsonElement?): WeworkMessageBean {
        val c = try { Class.forName("cn.worktool.open.core.protocol.TerminalDetailsProjection") }
            catch (_: ClassNotFoundException) { fail("terminal result strict projection is missing"); return bean }
        return c.getMethod("attach", WeworkMessageBean::class.java, JsonElement::class.java)
            .invoke(c.getField("INSTANCE").get(null), bean, value) as WeworkMessageBean
    }
    private fun change(key: String, value: JsonElement) = JsonObject(valid() + (key to value))
    private fun cellChange(key: String, value: JsonElement): JsonObject {
        val cells = valid()["cells"]!!.jsonArray.toMutableList()
        cells[0] = JsonObject(cells[0].jsonObject + (key to value))
        return change("cells", JsonArray(cells))
    }
    @Test fun validProjectionHasOnlyFiniteFieldsAndNeverDelivery() {
        assertEquals(valid(), accept(valid()))
        assertFalse(accept(valid()).toString().contains("DELIVERED"))
    }
    @Test fun versionTypeDimensionsAndCoverageAreBound() {
        assertNull(accept(change("version", JsonPrimitive(2))))
        assertNull(accept(valid(), 229)); assertNull(accept(valid(), t=2)); assertNull(accept(valid(), u=1))
        assertNull(accept(change("coverage", JsonPrimitive("PARTIAL"))))
        assertNull(accept(change("targetCount", JsonPrimitive(0))))
        assertNull(accept(change("targetCount", JsonPrimitive(257))))
    }
    @Test fun numbersAreExactNonnegativeIntegers() {
        for (v in listOf(JsonPrimitive("1"), JsonPrimitive(1.0), JsonPrimitive(-1), JsonPrimitive(true), JsonNull))
            assertNull(accept(change("version", v)))
        assertNull(accept(cellChange("errorCode", JsonPrimitive(2147483648L))))
    }
    @Test fun unknownFieldsFreeTextAndExcessSizeRejectWholeDetail() {
        assertNull(accept(change("body", JsonPrimitive("PRIVATE BODY"))))
        assertNull(accept(cellChange("url", JsonPrimitive("https://private.invalid"))))
        assertNull(accept(change("coverage", JsonPrimitive("x".repeat(32769)))))
    }
    @Test fun malformedShapesMissingFieldsAndAbsentHaveSafeNullProjection() {
        for (v in listOf<JsonElement?>(null, JsonNull, JsonPrimitive("private"), JsonArray(emptyList()), JsonObject(valid()-"version")))
            assertNull(accept(v))
        assertNull(accept(change("cells", JsonObject(emptyMap()))))
        assertNull(accept(change("cells", JsonArray(emptyList()))))
    }
    @Test fun cellOrderDuplicatesStatesAndContradictoryCodesReject() {
        assertNull(accept(cellChange("targetIndex", JsonPrimitive(1))))
        assertNull(accept(cellChange("unitIndex", JsonPrimitive(1))))
        assertNull(accept(cellChange("state", JsonPrimitive("DELIVERED"))))
        assertNull(accept(cellChange("state", JsonPrimitive("LOCAL_FAILED"))))
        assertNull(accept(cellChange("errorCode", JsonPrimitive(1))))
    }
    @Test fun freshFactoryPreventsExtrasOverrideAndKeepsLegacyFields() {
        val old = WeworkMessageBean(238,errorCode=7,errorReason="old",rawMsg="old raw",metaJson="old meta",
            successList=listOf("old"),failList=listOf("old failed"),extras=mapOf("epoch" to JsonPrimitive(4), "terminalDetails" to JsonPrimitive("PRIVATE INJECTION")))
        val actual=attach(old,valid())
        assertEquals(valid(),actual.extras["terminalDetails"])
        assertEquals(old.copy(extras=old.extras-"terminalDetails"),actual.copy(extras=actual.extras-"terminalDetails"))
        assertFalse(actual.extras["terminalDetails"].toString().contains("PRIVATE"))
        val bad=attach(old,change("version",JsonPrimitive(8)))
        assertEquals(old.copy(extras=old.extras-"terminalDetails"),bad)
        assertFalse(attach(WeworkMessageBean(238),valid()).extras.containsKey("terminalDetails"))
    }
    @Test fun codecRemainsTransparentBeforeAuthenticationAndProjectionIsSeparate() {
        val invalids=listOf<JsonElement>(JsonNull,JsonPrimitive("raw unknown"),change("version",JsonPrimitive(9)),cellChange("body",JsonPrimitive("raw private")))
        for (raw in invalids) {
            val original=WeworkMessageBean(238,errorCode=7,extras=mapOf("terminalDetails" to raw))
            val text=codec.encodeV1(V1Envelope(socketType=3,list=listOf(original)))
            val decoded=(codec.decode(text) as WireMessage.V1).envelope.list.single()
            assertEquals(raw,decoded.extras["terminalDetails"])
            assertEquals(7,decoded.errorCode)
            assertNull(accept(decoded.extras["terminalDetails"]))
            assertEquals(text,codec.encodeV1((codec.decode(text) as WireMessage.V1).envelope))
        }
    }
    @Test fun absentOldClientAndValidCodecRoundTripRemainCompatible() {
        val legacy=WeworkMessageBean(238,errorCode=0)
        assertEquals(legacy,codec.beans(codec.listElement(listOf(legacy))).single())
        assertEquals(legacy,attach(legacy,null))
        val encoded=codec.listElement(listOf(attach(legacy,valid())))
        assertEquals(valid(),accept(codec.beans(encoded).single().extras["terminalDetails"]))
    }
}
