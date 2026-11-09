package cn.worktool.open.feature.executor.diagnostic

import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.intent.CommandIntent
import org.junit.Assert.*
import org.junit.Test

class PausedOutcomeObservationTest {
    @Test fun pausedCellIsUnknownNotCompletedOrFailed() {
        val intent = CommandIntent.SendBatchText(listOf("synthetic"), listOf("synthetic"))
        val collector = BatchCellCollector(TerminalDetailsCandidate.plan(intent)!!)
        val lease = collector.claim()
        collector.inScope(lease) {
            collector.enter(0, 0)
            collector.returned(0, 0, StepOutcome.Paused("synthetic pause"))
        }
        val snapshot = collector.seal(lease)!!
        assertEquals(TerminalDetailsCandidate.State.UNKNOWN, snapshot.observations.single().state)
        assertEquals(0, snapshot.observations.single().errorCode)
    }
}
