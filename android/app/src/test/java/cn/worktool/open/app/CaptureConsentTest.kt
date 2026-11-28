package cn.worktool.open.app

import kotlinx.serialization.json.*
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class CaptureConsentTest {
    @Test fun revocationSurvivesMissingChangedOrThrowingReviewAndPreservesOtherGrants() {
        for(mode in listOf("missing","changed","throws")) {
            var state="original"
            val other="d".repeat(32)
            val c=CaptureConsent("synthetic-device-pair-endpoint",{ scope ->
                if(scope.id==other || state=="original") review
                else when(state) { "missing"->null;"changed"->"e".repeat(64);else->error("review unavailable") }
            },{time},{mono},{(++seq).toString(16).padStart(32,'0')})
            val n=c.begin(1)!!.second;c.receive(1,reply(n,listOf(scope(),scope(other))))
            assertTrue(c.decide(1,id,true));assertTrue(c.decide(1,other,true))
            state=mode
            assertTrue(c.decide(1,id,false))
            state="original"
            assertFalse(c.rows(1).single { it.id==id }.approved)
            assertTrue(c.rows(1).single { it.id==other }.approved)
        }
    }
    private var time=1793664000000L;private var mono=1000L;private var seq=0
    private val id="a".repeat(32);private val review="b".repeat(64)
    private fun scope(grant:String=id,end:Long=time+60000)=buildJsonObject {
        put("grantId",grant);put("profileId","synthetic-profile");put("profileHash","c".repeat(64))
        put("appVersion","synthetic(1)");put("title","synthetic-room");put("roomType",1)
        put("scopeKind","display_title_class");put("allowVisibleSnapshots",true);put("allowSameTitleRooms",true)
        put("approvedAt",time-1000);put("expiresAt",end)
    }
    private fun consent(known:Boolean=true)=CaptureConsent("synthetic-device-pair-endpoint",{if(known)review else null},
        {time},{mono},{(++seq).toString(16).padStart(32,'0')})
    private fun reply(nonce:String,scopes:List<JsonObject> = listOf(scope()),status:String="ok")=buildJsonObject {
        put("type",904);put("request","capture_scope_v1");put("nonce",nonce);put("status",status)
        put("serverTime",time);put("leaseExpiresAt",if(status=="ok")time+10000 else time)
        put("scopes",JsonArray(scopes))
    }
    private fun sync(c:CaptureConsent):Pair<Long,String> = c.begin(1)!!.also { c.receive(1,reply(it.second)) }
    @Test fun serverScopeNeverImpliesLocalConsentAndUnknownCalibrationCannotBeApproved() {
        val c=consent();assertNull(c.tick(1));assertTrue(c.rows(1).isEmpty())
        sync(c);assertFalse(c.rows(1).single().approved)
        assertTrue(c.decide(1,id,true));assertTrue(c.rows(1).single().approved)
        c.decide(1,id,false);assertFalse(c.rows(1).single().approved)
        val unknown=consent(false);sync(unknown);assertFalse(unknown.rows(1).single().available)
        assertFalse(unknown.decide(1,id,true))
    }
    @Test fun leaseIsAnchoredToRequestNotLateResponseAndTimeoutNeverAutoRetries() {
        val c=consent();val n=c.begin(1)!!.second;mono+=9000;c.receive(1,reply(n))
        assertTrue(c.decide(1,id,true));mono+=1000
        assertTrue(c.rows(1).isEmpty());assertNull(c.tick(1));assertFalse(c.isActive())
        mono+=100000;assertNull(c.tick(2));assertTrue(c.rows(2).isEmpty())
    }
    @Test fun renewalAllReplacementPreservesOnlyExactImmutableScopeFingerprint() {
        val c=consent();val original=scope();val n=c.begin(1)!!.second;c.receive(1,reply(n,listOf(original)))
        assertTrue(c.decide(1,id,true));mono+=5000
        val renewal=c.tick(1)!!;c.receive(1,reply(renewal.second,listOf(original)))
        assertTrue(c.rows(1).single().approved)
        mono+=5000;val next=c.tick(1)!!
        c.receive(1,reply(next.second,listOf(scope(end=time+120000))))
        assertFalse(c.rows(1).single().approved)
    }
    @Test fun emptySnapshotDisconnectStopAndNewInstanceNeverRestoreLocalApproval() {
        val c=consent();sync(c);c.decide(1,id,true);mono+=5000
        c.receive(1,reply(c.tick(1)!!.second,emptyList()));assertFalse(c.isActive())
        sync(c);assertFalse(c.rows(1).single().approved);c.decide(1,id,true)
        assertNull(c.tick(2));assertTrue(c.rows(2).isEmpty());assertFalse(c.isActive())
        sync(c);c.decide(1,id,true);c.stop();sync(c);assertFalse(c.rows(1).single().approved)
        val replacement=consent();sync(replacement);assertFalse(replacement.rows(1).single().approved)
    }
    @Test fun wrongNonceDuplicateGenerationShapeSkewOrInvalidScopeStopsWithoutRetry() {
        val changes=listOf<(JsonObject)->JsonObject>(
            {JsonObject(it+mapOf("nonce" to JsonPrimitive("f".repeat(32))))},
            {JsonObject(it+mapOf("unexpected" to JsonPrimitive(true)))},
            {JsonObject(it+mapOf("serverTime" to JsonPrimitive(time+31000)))},
            {JsonObject(it+mapOf("scopes" to JsonArray(List(17){scope()})))},
            {JsonObject(it+mapOf("scopes" to JsonArray(listOf(JsonObject(scope()+mapOf("roomType" to JsonPrimitive(99)))))))})
        for(change in changes) { val c=consent();val n=c.begin(1)!!.second;c.receive(1,change(reply(n)));assertFalse(c.isActive());assertNull(c.tick(1)) }
        val c=consent();val n=sync(c).second;c.decide(1,id,true);c.receive(1,reply(n));assertFalse(c.isActive())
        val other=consent();val req=other.begin(1)!!;other.receive(2,reply(req.second));assertFalse(other.isActive())
    }
    @Test fun revokedOrChangedReviewCannotBeApprovedAndShortGrantEndsBeforeLease() {
        val c=consent();val n=c.begin(1)!!.second;c.receive(1,reply(n,listOf(scope(end=time+1000))))
        assertFalse(c.decide(1,id,true){null});assertTrue(c.decide(1,id,true))
        mono+=1000;assertTrue(c.rows(1).isEmpty())
        c.revokeAll();assertFalse(c.isActive());assertNull(c.tick(1))
    }
    @Test fun boundedRepliesDifferOnlyInSpendStateAndReachConsentValidator() {
        val fixtures = generateSequence(File(".").canonicalFile) { it.parentFile }
            .map { File(it, "protocol/fixtures") }
            .first { it.isDirectory }
        fun load(path: String) = Json.parseToJsonElement(File(fixtures, path).readText()).jsonObject
        val valid = load("capture-scope.reply.bounded.valid.json")
        val missing = load("negative/capture-scope.reply.bounded.missing-spent.json")
        val nonce = valid.getValue("nonce").jsonPrimitive.content
        assertEquals(nonce, missing.getValue("nonce").jsonPrimitive.content)
        val scopeWithoutSpent = missing.getValue("scopes").jsonArray.single().jsonObject
        assertFalse(scopeWithoutSpent.containsKey("budgetSpent"))
        val restored = JsonObject(scopeWithoutSpent + ("budgetSpent" to JsonPrimitive(false)))
        assertEquals(valid, JsonObject(missing + ("scopes" to JsonArray(listOf(restored)))))
        time = valid.getValue("serverTime").jsonPrimitive.long

        val c = CaptureConsent("synthetic-device-pair-endpoint", { review }, { time }, { mono }, { nonce })
        assertEquals(nonce, c.begin(1)?.second)
        c.receive(1, valid)
        assertTrue(c.isActive())
        assertTrue(c.rows(1).single().singleSnapshot)
        assertFalse(c.rows(1).single().serverSpent)
        assertFalse(c.rows(1).single().approved)

        assertEquals(nonce, c.begin(1)?.second)
        c.receive(1, missing)
        assertFalse(c.isActive())
        assertTrue(c.rows(1).isEmpty())
    }

    @Test fun continuousReplyFixtureIsCurrentIssuanceShapeAndReachesConsentValidator() {
        // WP-1（2026-11-17）：capture-scope.reply.valid.json 必须是现行两端签发/解析
        // 形状（连续模式=恰好 11 字段、grantId 32hex、profileHash 64hex、
        // scopeKind=display_title_class、≤24h 窗口），且能经真实 receive 链到达校验器。
        val fixtures = generateSequence(File(".").canonicalFile) { it.parentFile }
            .map { File(it, "protocol/fixtures") }
            .first { it.isDirectory }
        val valid = Json.parseToJsonElement(File(fixtures, "capture-scope.reply.valid.json").readText()).jsonObject
        assertEquals(setOf("type","request","nonce","status","serverTime","leaseExpiresAt","scopes"), valid.keys)
        val nonce = valid.getValue("nonce").jsonPrimitive.content
        time = valid.getValue("serverTime").jsonPrimitive.long
        val scopeElement = valid.getValue("scopes").jsonArray.single()
        assertEquals(setOf("grantId","profileId","profileHash","appVersion","title","roomType","scopeKind",
            "allowVisibleSnapshots","allowSameTitleRooms","approvedAt","expiresAt"), scopeElement.jsonObject.keys)
        val parsed = CaptureScope.parse(scopeElement, time)
        assertEquals("fedcba9876543210fedcba9876543210", parsed.id)
        val c = CaptureConsent("synthetic-device-pair-endpoint", { review }, { time }, { mono }, { nonce })
        assertEquals(nonce, c.begin(1)?.second)
        c.receive(1, valid)
        assertTrue(c.isActive())
        val row = c.rows(1).single()
        assertFalse(row.singleSnapshot)
        assertFalse(row.serverSpent)
        assertFalse(row.approved)
    }

    @Test fun singleSnapshotScopeRequiresCanonicalModeAndBooleanTogether() {
        val original = scope()
        val canonical = JsonPrimitive(CaptureScope.SINGLE_SNAPSHOT)
        fun modified(vararg fields: Pair<String, JsonPrimitive>) = JsonObject(original + fields)
        for (invalid in listOf(
            modified("captureMode" to canonical),
            modified("budgetSpent" to JsonPrimitive(false)),
            modified("captureMode" to JsonPrimitive("unknown"), "budgetSpent" to JsonPrimitive(false)),
            modified("captureMode" to canonical, "budgetSpent" to JsonPrimitive("false")),
        )) {
            val capture = consent()
            val request = capture.begin(1)!!
            capture.receive(1, reply(request.second, listOf(invalid)))
            assertFalse(capture.isActive())
            assertTrue(capture.rows(1).isEmpty())
        }
        for (valid in listOf(original, modified("captureMode" to canonical, "budgetSpent" to JsonPrimitive(false)))) {
            val capture = consent()
            val request = capture.begin(1)!!
            capture.receive(1, reply(request.second, listOf(valid)))
            assertTrue(capture.isActive())
            assertTrue(capture.decide(1, id, true))
            assertEquals(valid !== original, capture.rows(1).single().singleSnapshot)
        }
    }

    @Test fun retiredRequestCannotCloseReplacementAndPendingGateIsSingleUse() {
        val c=consent();val old=c.begin(1)!!;val replacement=c.begin(1)!!
        assertFalse(c.pendingMatches(1,old.second));assertTrue(c.pendingMatches(1,replacement.second))
        c.rejectRequest(old.first,old.second);assertTrue(c.isActive())
        c.receive(1,reply(replacement.second));assertFalse(c.pendingMatches(1,replacement.second))
        assertEquals(1,c.rows(1).size)
    }

    @Test fun denialNamesWhyAuthorizationIsFalse() {
        // 2026-11-28：真机上 allowed() 为假时只有「false」，看不到是租约、范围还是本机同意。
        val calibration = MessageCalibrationIdentity("synthetic", 1, "c".repeat(64))
        val approval = MessageCaptureApproval("synthetic-profile", review, "d".repeat(64), "e".repeat(64),
            "synthetic-room", 1, time - 1000, time + 60000, "display_title_class", true, true)
        val c = consent()
        assertFalse(c.allowed(1, approval, calibration))
        assertTrue("${c.denial()}", c.denial()!!.startsWith("lease-or-generation"))
        sync(c)
        assertFalse(c.allowed(1, approval, calibration))
        assertTrue("${c.denial()}", c.denial()!!.startsWith("not-approved"))
        assertFalse(c.allowed(1, approval.copy(title = "another-room"), calibration))
        assertEquals("scope-match (scopes=1)", c.denial())
        assertTrue(c.decide(1, id, true))
        assertTrue(c.allowed(1, approval, calibration)); assertNull(c.denial())
        assertTrue(c.decide(1, id, false))
        assertFalse(c.allowed(1, approval, calibration))
        assertTrue(c.denial()!!.startsWith("not-approved"))
    }
}
