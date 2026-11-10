package cn.worktool.open.app

import cn.worktool.open.feature.executor.query.QueryResult
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class QueryOutputScopeTest {
    @Test fun logBodyIsBufferedUntilSuccessfulCommitAndDiscardedOnFailure() {
        var sent=0
        val failed=QueryOutputScope(514,{true},{_,_->},{_,_->sent++})
        failed.onStructuredResult(514,buildJsonObject { put("log","synthetic") })
        assertEquals(0,sent);failed.close();failed.discard();assertEquals(0,sent)
        val success=QueryOutputScope(514,{true},{_,_->},{_,_->sent++})
        success.onStructuredResult(514,buildJsonObject { put("log","synthetic") })
        success.close();success.commit();assertEquals(1,sent)
    }

    @Test fun ownershipOldSameTypeScopeCannotBorrowNewScope() {
        val sent = mutableListOf<String>()
        val old = QueryOutputScope(507, { true }, { _, _ -> }, { _, _ -> sent.add("old") })
        old.close()
        val fresh = QueryOutputScope(507, { true }, { _, _ -> }, { _, _ -> sent.add("new") })
        assertTrue(runCatching { old.onStructuredResult(507, buildJsonObject {}) }.isFailure)
        fresh.onStructuredResult(507, buildJsonObject {}); fresh.close(); fresh.commit()
        assertEquals(listOf("new"), sent)
    }
    @Test fun ownershipRejectsWrongTypeWrongKindDuplicateAndOtherThread() {
        val s = QueryOutputScope(502, { true }, { _, _ -> }, { _, _ -> })
        assertTrue(runCatching { s.onQueryResult(501, QueryResult.GroupList(emptyList())) }.isFailure)
        assertTrue(runCatching { s.onQueryResult(502, QueryResult.GroupList(emptyList())) }.isFailure)
        var rejected = false
        val t=Thread { rejected=runCatching { s.onQueryResult(502, QueryResult.FriendList(emptyList())) }.isFailure }
        t.start();t.join(2000);assertFalse(t.isAlive);assertTrue(rejected)
        s.onQueryResult(502, QueryResult.FriendList(emptyList()))
        assertTrue(runCatching { s.onQueryResult(502, QueryResult.FriendList(emptyList())) }.isFailure)
        s.close();s.commit()
    }
    @Test fun ownershipFreezesBufferedPayloadAndRejectsDuplicate() {
        val values=mutableMapOf<String,JsonElement>("nameList" to JsonArray(listOf(JsonPrimitive("synthetic"))))
        var payload:JsonObject?=null
        val s=QueryOutputScope(507,{true},{_,_->},{_,p->payload=p})
        s.onStructuredResult(507,JsonObject(values));values.clear()
        assertNull(payload)
        assertTrue(runCatching { s.onStructuredResult(507,buildJsonObject {}) }.isFailure)
        s.close();s.commit()
        assertEquals(JsonArray(listOf(JsonPrimitive("synthetic"))),payload!!["nameList"])
        assertTrue(runCatching { s.commit() }.isFailure)
    }
    @Test fun ownershipKeeps508MultipleEmptyAnd239AliasOutputs() {
        val types=mutableListOf<Int>()
        val multi=QueryOutputScope(508,{true},{_,_->},{type,_->types.add(type)})
        repeat(3) { multi.onStructuredResult(501,buildJsonObject { put("groupName", "synthetic") }) }
        multi.close();multi.commit()
        val alias=QueryOutputScope(239,{true},{_,_->},{type,_->types.add(type)})
        alias.onStructuredResult(504,buildJsonObject {});alias.close();alias.commit()
        assertEquals(listOf(501,501,501,504),types)
    }
    @Test fun ownershipRevocationPreventsBufferedCommit() {
        var valid=true;var sent=0
        val s=QueryOutputScope(506,{valid},{_,_->},{_,_->sent++})
        s.onStructuredResult(506,buildJsonObject {});s.close();valid=false
        assertTrue(runCatching { s.commit() }.isFailure);assertEquals(0,sent)
    }
    @Test fun ownershipSharedHubCannotClaimAdmissionWithOrWithoutLoop() {
        val hub=RuntimePortHub(cn.worktool.open.core.task.PauseManager(clock = { 0L }),{0L})
        assertTrue(runCatching { hub.onStructuredResult(507,buildJsonObject {}) }.isFailure)
    }
}
