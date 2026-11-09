package cn.worktool.open.app

import org.junit.Assert.*
import org.junit.Test

/** Pure rendering only: no session, executor, device, or receipt transmission is exercised. */
class CommandCatalogLocalResultTest {
    private fun text(type: Int, outcome: CommandCatalog.Row.Outcome) =
        CommandCatalog.lastStatusText(CommandCatalog.p0(mapOf(type to outcome))
            .single { it.commandType == type }.lastOutcome)

    @Test fun legacy203SuccessIsOnlyALocalReport() {
        assertEquals("本机报告成功（收件方状态未知）", text(203, CommandCatalog.Row.Outcome(true, 0, 7)))
    }

    @Test fun legacy203FailurePreservesErrorAndUnknownRecipient() {
        assertEquals("失败(code=201102)（收件方状态未知）", text(203, CommandCatalog.Row.Outcome(false, 201102, 7)))
    }

    @Test fun inconsistent203SuccessDoesNotHideNonzeroError() {
        assertEquals("失败(code=999999)（收件方状态未知）", text(203, CommandCatalog.Row.Outcome(true, 999999, 7)))
    }

    @Test fun non203LegacyStatusAndBareOutcomeStayCompatible() {
        assertEquals("成功", text(206, CommandCatalog.Row.Outcome(true, 0, 7)))
        assertEquals("失败(code=42)", text(206, CommandCatalog.Row.Outcome(false, 42, 7)))
        assertEquals("成功", CommandCatalog.lastStatusText(CommandCatalog.Row.Outcome(true, 0, 7)))
    }

    // The following field tests were added after the archived compatible first red.
    @Test fun previewIsADeclarationNotSendingOrVerifiedNoSideEffects() {
        val label = text(203, CommandCatalog.Row.Outcome(true, 0, 7, deviceDryRun = true))
        assertEquals("设备预览声明（非发送确认；收件方状态未知）", label)
        assertFalse(label.contains("本机发送观察"))
        assertFalse(label.contains("成功"))
        assertFalse(label.contains("无副作用"))
    }

    @Test fun previewTakesPrecedenceOverContradictoryLocalObservation() {
        for (local in listOf(false, true)) {
            assertEquals("设备预览声明（非发送确认；收件方状态未知）",
                text(203, CommandCatalog.Row.Outcome(true, 0, 7, deviceDryRun = true, localTextSent = local)))
        }
    }

    @Test fun every203FailureAndInconsistentCodeKeepsItsError() {
        for (success in listOf(false, true)) for (code in listOf(0, 201102, 999999)) {
            if (success && code == 0) continue
            for (dry in listOf(false, true)) for (local in listOf(false, true)) {
                val label = text(203, CommandCatalog.Row.Outcome(success, code, 7,
                    deviceDryRun = dry, localTextSent = local))
                assertTrue(label.startsWith("失败(code=$code)"))
                assertTrue(label.contains("收件方状态未知"))
                assertFalse(label.contains("本机发送观察"))
                assertFalse(label.contains("报告成功"))
                assertEquals(dry, label.contains("设备预览声明"))
            }
        }
    }

    @Test fun onlyExplicitLocalObservationChangesSuccessful203Label() {
        assertEquals("本机发送观察（收件方状态未知）",
            text(203, CommandCatalog.Row.Outcome(true, 0, 7, localTextSent = true)))
        assertEquals("本机报告成功（收件方状态未知）",
            text(203, CommandCatalog.Row.Outcome(true, 0, 7, localTextSent = false)))
        assertEquals("本机报告成功（收件方状态未知）",
            text(203, CommandCatalog.Row.Outcome(true, 0, 7)))
    }

    @Test fun catalogEnrichesOldContextWithoutMutatingHistoricalValues() {
        val prior = CommandCatalog.Row.Outcome(true, 0, 123, deviceDryRun = true, localTextSent = true)
        val snapshot = mapOf(203 to prior)
        repeat(2) {
            val shown = CommandCatalog.p0(snapshot).single { it.commandType == 203 }.lastOutcome!!
            assertEquals(203, shown.commandType)
            assertEquals(123L, shown.atMillis)
            assertTrue(shown.deviceDryRun)
            assertTrue(shown.localTextSent)
            assertEquals("设备预览声明（非发送确认；收件方状态未知）", CommandCatalog.lastStatusText(shown))
        }
        assertNull(prior.commandType)
        assertSame(prior, snapshot[203])
    }

    @Test fun replacementRecordsDoNotInheritPastFlags() {
        // Synthetic renderer input replacement, not a runtime/session execution test.
        val snapshot = mutableMapOf(203 to CommandCatalog.Row.Outcome(true, 0, 1, deviceDryRun = true))
        val before = CommandCatalog.p0(snapshot).single { it.commandType == 203 }.lastOutcome!!
        snapshot[203] = CommandCatalog.Row.Outcome(true, 0, 2, localTextSent = true)
        val observed = CommandCatalog.p0(snapshot).single { it.commandType == 203 }.lastOutcome!!
        assertEquals("本机发送观察（收件方状态未知）", CommandCatalog.lastStatusText(observed))
        snapshot[203] = CommandCatalog.Row.Outcome(true, 0, 3)
        val later = CommandCatalog.p0(snapshot).single { it.commandType == 203 }.lastOutcome!!
        assertEquals("本机报告成功（收件方状态未知）", CommandCatalog.lastStatusText(later))
        assertTrue(before.deviceDryRun)
        assertFalse(observed.deviceDryRun)
        assertFalse(later.localTextSent)
    }

    @Test fun everyNon203TypePreservesLegacyBooleanStatusForAllFlagAndErrorCombinations() {
        // Scope guard: even contradictory metadata cannot expand this 203-only rendering change.
        for (type in listOf(101, 206, 207, 225, 212, 501, 509)) {
            for (success in listOf(false, true)) for (code in listOf(0, 42, 999999)) {
                for (dry in listOf(false, true)) for (local in listOf(false, true)) {
                    val outcome = CommandCatalog.Row.Outcome(success, code, 7,
                        deviceDryRun = dry, localTextSent = local)
                    val expected = if (success) "成功" else "失败(code=$code)"
                    assertEquals(expected, text(type, outcome))
                    assertEquals(expected, CommandCatalog.lastStatusText(outcome.copy(commandType = type)))
                }
            }
        }
        // Unknown types and absent command context also keep the historical renderer contract.
        for (type in listOf(null, 102, 502, 999999)) {
            for (success in listOf(false, true)) for (code in listOf(0, 42)) {
                assertEquals(if (success) "成功" else "失败(code=$code)", CommandCatalog.lastStatusText(
                    CommandCatalog.Row.Outcome(success, code, 7, commandType = type,
                        deviceDryRun = true, localTextSent = true)))
            }
        }
    }

    @Test fun metadataDefaultsAndExplicitCommandContextAreConservative() {
        val old = CommandCatalog.Row.Outcome(true, 0, 7)
        assertNull(old.commandType)
        assertFalse(old.deviceDryRun)
        assertFalse(old.localTextSent)
        assertEquals("本机报告成功（收件方状态未知）", CommandCatalog.lastStatusText(old.copy(commandType = 203)))
        assertEquals("成功", CommandCatalog.lastStatusText(old.copy(commandType = 206)))
        assertEquals("暂无执行结果记录（不代表未执行）", CommandCatalog.lastStatusText(null))
    }
}
