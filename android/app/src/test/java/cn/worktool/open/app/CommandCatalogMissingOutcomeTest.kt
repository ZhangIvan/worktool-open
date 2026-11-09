package cn.worktool.open.app

import org.junit.Assert.*
import org.junit.Test

/** Real catalog renderer; synthetic maps model its volatile input, not durable recovery. */
class CommandCatalogMissingOutcomeTest {
    private val missing = "暂无执行结果记录（不代表未执行）"
    private fun text(type: Int, outcomes: Map<Int, CommandCatalog.Row.Outcome>) =
        CommandCatalog.lastStatusText(CommandCatalog.p0(outcomes).single { it.commandType == type }.lastOutcome)

    @Test fun freshCatalogDoesNotClaimNoExecution() {
        CommandCatalog.p0().forEach { assertEquals(missing, CommandCatalog.lastStatusText(it.lastOutcome)) }
    }

    @Test fun rebuildingCatalogWithoutVolatileHistoryDoesNotClaimNoExecution() {
        for (prior in listOf(CommandCatalog.Row.Outcome(true, 0, 1), CommandCatalog.Row.Outcome(false, 201102, 2))) {
            val old = mapOf(203 to prior)
            assertEquals(if (prior.success) "本机报告成功（收件方状态未知）" else "失败(code=201102)（收件方状态未知）", text(203, old))
            // Reconstruct the real catalog with the empty snapshot a new runtime owns.
            repeat(2) { assertEquals(missing, text(203, emptyMap())) }
            assertEquals(prior, old[203]) // Rebuilding never changes historical evidence.
        }
    }

    @Test fun knownResultsAndUnknownErrorCodesRemainVisible() {
        assertEquals("本机报告成功（收件方状态未知）", text(203, mapOf(203 to CommandCatalog.Row.Outcome(true, 0, 1))))
        for (code in listOf(201102, 999999)) {
            assertEquals("失败(code=$code)（收件方状态未知）", text(203, mapOf(203 to CommandCatalog.Row.Outcome(false, code, 2))))
        }
    }

    @Test fun unrelatedOrUnknownCommandResultCannotSupplyEvidence() {
        for (type in listOf(206, 999999)) {
            assertEquals(missing, text(203, mapOf(type to CommandCatalog.Row.Outcome(true, 0, 1))))
        }
        assertEquals(missing, CommandCatalog.lastStatusText(null))
        assertFalse(missing.contains("失败"))
        assertFalse(missing.contains("已发送"))
        assertFalse(missing.contains("已送达"))
    }
}
