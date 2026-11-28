/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 签署快照必须密封 RoomPageStructure 里的全部集合字段（2026-11-28 独立审计：nonConversationWindowClasses 漏封）。 */
class CalibrationProvenanceSignOffSealTest {
    @Test
    fun signOffSealsEverySetFieldOfTheReaderStructure() {
        val excluded = mutableSetOf("WwMainActivity", "OtherHome")
        val spec = RoomPageStructure.SYNTHETIC_UNCALIBRATED.copy(
            roomType = 3, windowStateEventIgnoresClass = true, nonConversationWindowClasses = excluded,
        )
        val signedAt = spec.copy(nonConversationWindowClasses = setOf("WwMainActivity", "OtherHome"))
        val signOff = CalibrationProvenanceSignOff.of("seal-test", "a".repeat(64), "tester", 1L, 1, "b".repeat(64), spec)!!
        // 签署之后改调用方手里的集合：已签署的结构必须不变（binds 仍认签署时的结构，且不再等于被改过的那个）。
        excluded += "LateAddition"
        assertTrue(signOff.binds("seal-test", "a".repeat(64), "b".repeat(64), signedAt))
        assertFalse("调用方手里的集合被改后，已签署结构不得跟着变", signOff.binds("seal-test", "a".repeat(64), "b".repeat(64), spec))
        assertFalse(signOff.binds("seal-test", "a".repeat(64), "b".repeat(64), spec.copy(nonConversationWindowClasses = emptySet())))
    }

    @Test
    fun aStructureIsSealedOnlyAtSignOffNotInTheCallersHands() {
        val excluded = mutableSetOf("WwMainActivity")
        val spec = RoomPageStructure.SYNTHETIC_UNCALIBRATED.copy(nonConversationWindowClasses = excluded)
        CalibrationProvenanceSignOff.of("seal-test", "a".repeat(64), "tester", 1L, 1, "b".repeat(64), spec)
        assertEquals("签署不改动调用方传入的结构本身", setOf("WwMainActivity"), spec.nonConversationWindowClasses)
    }
}
