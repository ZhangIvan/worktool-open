package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.intent.CommandIntent
import org.junit.Assert.*
import org.junit.Test

class TrustedTextSendTest {
    private val scope = SendScope("device-123", "account", "version", "window-1", "target-id")
    private val intent = CommandIntent.SendText("synthetic-target", "synthetic-body")
    private inner class Fixture : TrustedTextUi, DurableSendAttempt {
        var current = SendSnapshot(scope, intent.targetRoom, true, 1, "", 10, emptyList())
        var claimed = false
        var inputs = 0
        var clicks = 0
        var onPause: () -> Unit = {}
        var afterInput: () -> Unit = {}
        var onSend: () -> Unit = { current = current.copy(revision = 3, historyWatermark = 11, draft = "", rows = listOf(
            SendRow("new-row", 11, true, intent.content, LocalSendState.SENT))) }
        override fun snapshot() = current
        override fun claim(intent: CommandIntent.SendText, scope: SendScope): Boolean {
            if (claimed) return false
            claimed = true
            return true
        }
        override fun inputIfUnchanged(before: SendSnapshot, text: String): Boolean {
            check(claimed)
            inputs++
            current = current.copy(revision = 2, draft = text)
            afterInput()
            return true
        }
        override fun sendIfUnchanged(before: SendSnapshot): String? { clicks++; onSend(); return "new-row" }
        override fun pause() = onPause()
        fun run() = TrustedTextSend(this, this, scope, 2).execute(intent)
    }
    @Test fun `trusted fresh outgoing row produces local only confirmation`() {
        val f = Fixture()
        assertEquals(SendObservation.LOCAL_SENT, f.run().observation)
        assertEquals(1, f.inputs); assertEquals(1, f.clicks)
    }
    @Test fun `old same text and cleared input are unknown`() {
        val f = Fixture()
        f.onSend = { f.current = f.current.copy(revision = 3, historyWatermark = 11, draft = "", rows = listOf(
            SendRow("old-row", 10, true, intent.content, LocalSendState.SENT))) }
        assertEquals(SendObservation.UNKNOWN, f.run().observation)
    }
    @Test fun `same attempt cannot input or send twice`() {
        val f = Fixture(); f.run(); f.current = f.current.copy(draft = "")
        assertEquals(SendObservation.NOT_ATTEMPTED, f.run().observation)
        assertEquals(1, f.clicks)
    }
    @Test fun `draft preserved before claim`() {
        val f = Fixture(); f.current = f.current.copy(draft = "user draft")
        assertEquals(SendObservation.NOT_ATTEMPTED, f.run().observation)
        assertFalse(f.claimed); assertEquals(0, f.inputs)
    }
    @Test fun `inbound same text is not outgoing evidence`() {
        val f = Fixture(); f.onSend = { f.current = f.current.copy(revision = 3, historyWatermark = 11, rows = listOf(
            SendRow("new-row", 11, false, intent.content, LocalSendState.SENT))) }
        assertEquals(SendObservation.UNKNOWN, f.run().observation)
    }
    @Test fun `uncorrelated new same text is not own send`() {
        val f = Fixture(); f.onSend = { f.current = f.current.copy(revision = 3, historyWatermark = 11, rows = listOf(
            SendRow("another-client-row", 11, true, intent.content, LocalSendState.SENT))) }
        assertEquals(SendObservation.UNKNOWN, f.run().observation)
    }
    @Test fun `local explicit failure is separate and not retryable`() {
        val f = Fixture(); f.onSend = { f.current = f.current.copy(revision = 3, historyWatermark = 11, rows = listOf(
            SendRow("new-row", 11, true, intent.content, LocalSendState.FAILED))) }
        assertEquals(SendObservation.LOCAL_FAILED, f.run().observation)
        f.run(); assertEquals(1, f.clicks)
    }
    @Test fun `wrong window invalidates otherwise perfect new row`() {
        val f = Fixture(); f.onSend = { f.current = f.current.copy(revision = 3, historyWatermark = 11,
            scope = scope.copy(windowGeneration = "new-window"), rows = listOf(
            SendRow("new-row", 11, true, intent.content, LocalSendState.SENT))) }
        assertEquals(SendObservation.UNKNOWN, f.run().observation)
    }
    @Test fun `throw after click is unknown and cannot resend`() {
        val f = Fixture(); f.onSend = { throw IllegalStateException("synthetic") }
        assertEquals(SendObservation.UNKNOWN, f.run().observation)
        f.run(); assertEquals(1, f.clicks)
    }
    @Test fun `ambiguous target and mentions refuse without claim`() {
        val f = Fixture(); f.current = f.current.copy(uniqueTarget = false)
        assertEquals(SendObservation.NOT_ATTEMPTED, f.run().observation); assertFalse(f.claimed)
        val g = Fixture()
        assertEquals(SendObservation.NOT_ATTEMPTED, TrustedTextSend(g, g, scope).execute(
            intent.copy(atList = listOf("someone"))).observation)
        assertFalse(g.claimed)
    }

    @Test fun `revision or watermark regression after pending is unknown`() {
        for (regressRevision in listOf(true, false)) {
            val f = Fixture()
            f.onSend = { f.current = f.current.copy(revision = 5, historyWatermark = 12,
                rows = listOf(SendRow("new-row", 11, true, intent.content, LocalSendState.PENDING))) }
            f.onPause = { f.current = f.current.copy(
                revision = if (regressRevision) 4 else 6,
                historyWatermark = if (regressRevision) 12 else 11,
                rows = listOf(SendRow("new-row", 11, true, intent.content, LocalSendState.SENT))) }
            assertEquals(SendObservation.UNKNOWN, f.run().observation)
            assertEquals(1, f.inputs); assertEquals(1, f.clicks)
            f.run(); assertEquals(1, f.clicks)
        }
    }
    @Test fun `input and send exceptions or errors preserve unknown without retry`() {
        for (afterSend in listOf(false, true)) for (error in listOf(false, true)) {
            val f = Fixture()
            val fail: () -> Unit = { if (error) throw AssertionError("synthetic") else throw IllegalStateException("synthetic") }
            if (afterSend) f.onSend = fail else f.afterInput = fail
            assertEquals(SendObservation.UNKNOWN, f.run().observation)
            assertEquals(intent.content, f.current.draft)
            assertEquals(1, f.inputs); assertEquals(if (afterSend) 1 else 0, f.clicks)
            f.run(); assertEquals(1, f.inputs)
        }
    }

}
