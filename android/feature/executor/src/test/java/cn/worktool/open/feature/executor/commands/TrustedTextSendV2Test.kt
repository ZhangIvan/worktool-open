/*
 * Copyright 2026 WorkTool-Open contributors; Apache-2.0 (see LICENSE).
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2 trusted-send core JVM matrix (P1-SEND-ADAPTER lane). Same defense matrix as the
 * audited v1 [TrustedTextSendTest] plus the v2-specific gates (append-only ledger,
 * attribution ambiguity, draft-clear confirmation, failure-indicator states):
 *
 * old same-text row / ambiguous target / wrong direction / wrong scope / revision
 * regression / ledger (watermark) regression / post-input exception -> UNKNOWN (never
 * NOT_ATTEMPTED after the claim, never retryable); everything before the claim stays
 * NOT_ATTEMPTED with zero actions. All data synthetic.
 */
class TrustedTextSendV2Test {

    private val scope = SendScope("device-123", "account", "5.0.13-synth", "window-1", "target-id")
    private val intent = CommandIntent.SendText("synthetic-target", "synthetic-body")

    private inner class FixtureUi : TrustedTextUiV2, DurableSendAttempt {
        var current = SendSnapshotV2(scope, intent.targetRoom, true, 1, "", emptyList())
        var claimed = false
        var allowClaim = true
        var inputs = 0
        var sends = 0
        var snapshots = 0
        var onSnapshot: (Int) -> Unit = {}
        var afterInput: () -> Unit = {}
        var onSend: () -> Unit = { defaultSendWorld() }
        var onPause: () -> Unit = { renderNewRow() }

        fun defaultSendWorld() {
            current = current.copy(draft = "", rows = current.rows +
                SendRowV2("new-row", (current.rows.lastOrNull()?.sequence ?: 0L) + 1, true, intent.content, SendRowStateV2.OBSERVED))
        }

        fun renderNewRow() {
            current = current.copy(rows = current.rows.map {
                if (it.rowId == "new-row") it.copy(state = SendRowStateV2.RENDERED) else it
            })
        }

        override fun snapshot(): SendSnapshotV2? {
            snapshots += 1
            onSnapshot(snapshots)
            return current
        }

        override fun claim(request: CommandIntent.SendText, scope: SendScope): Boolean {
            if (claimed || !allowClaim) return false
            claimed = true
            return true
        }

        override fun inputIfUnchanged(before: SendSnapshotV2, text: String): Boolean {
            if (!current.ledgerMatches(before)) return false
            inputs += 1
            current = current.copy(revision = current.revision + 1, draft = text)
            afterInput()
            return true
        }

        override fun sendIfUnchanged(before: SendSnapshotV2): Boolean {
            if (!current.ledgerMatches(before)) return false
            sends += 1
            onSend()
            current = current.copy(revision = current.revision + 1)
            return true
        }

        override fun pause() = onPause()

        fun run() = TrustedTextSendV2(this, this, scope, maxPolls = 4).execute(intent)
    }

    // ---- confirmation path ----

    @Test
    fun `stable fresh outgoing row confirms local only`() {
        val f = FixtureUi()
        val r = f.run()
        assertEquals(SendObservation.LOCAL_SENT, r.observation)
        assertEquals(1, f.inputs)
        assertEquals(1, f.sends)
        assertTrue(r.reason.contains("recipient delivery unknown"))
    }

    @Test
    fun `same attempt cannot input or send twice`() {
        val f = FixtureUi()
        f.run()
        val second = f.run()
        assertEquals(SendObservation.NOT_ATTEMPTED, second.observation)
        assertEquals(1, f.sends)
    }

    // ---- adjudication clause E-1 anchor (W6 MAJOR reclassification) ----

    /**
     * E-1 contract anchor. v1's dispatchedId defense ("uncorrelated new same text is
     * not own send", TrustedTextSendTest `uncorrelated new same text is not own send`)
     * cannot exist on this platform: there is no action-correlation token. The world
     * below is exactly the single-candidate concurrent case — our send action happened
     * and exactly one strictly-new outgoing row with the identical content exists with
     * the draft cleared. That observation is IDENTICAL whether our send created the row
     * or another client of the same account concurrently sent the same text, so v2
     * attributes it and returns LOCAL_SENT. This is the adjudicated semantic deviation
     * E-1, not a bug: changing this behavior requires touching this test and re-opening
     * user adjudication (see the E-1 clause in TrustedTextSendV2 and the lane delivery).
     */
    @Test
    fun `E-1 concurrent identical outgoing from same account is attributed as LOCAL_SENT`() {
        val f = FixtureUi()
        // Single new same-text outgoing row + draft cleared: indistinguishable from a
        // concurrent identical send by another client of the same account.
        f.onSend = { f.defaultSendWorld() }
        assertEquals(SendObservation.LOCAL_SENT, f.run().observation)
    }

    // ---- old rows / direction / scope ----

    @Test
    fun `old same-text row in ledger never confirms`() {
        val f = FixtureUi()
        f.current = f.current.copy(rows = listOf(
            SendRowV2("old-row", 1, true, intent.content, SendRowStateV2.RENDERED)))
        f.onSend = {} // world unchanged: only the pre-existing old row exists
        assertEquals(SendObservation.UNKNOWN, f.run().observation)
        assertEquals(1, f.sends)
    }

    @Test
    fun `inbound direction never confirms`() {
        val f = FixtureUi()
        f.onSend = { f.current = f.current.copy(draft = "", rows = f.current.rows +
            SendRowV2("new-row", (f.current.rows.lastOrNull()?.sequence ?: 0L) + 1, false, intent.content, SendRowStateV2.OBSERVED)) }
        assertEquals(SendObservation.UNKNOWN, f.run().observation)
    }

    @Test
    fun `scope drift after send is unknown`() {
        val f = FixtureUi()
        f.onSend = {
            f.defaultSendWorld()
            f.current = f.current.copy(scope = scope.copy(windowGeneration = "other-window"))
        }
        assertEquals(SendObservation.UNKNOWN, f.run().observation)
    }

    @Test
    fun `wrong expected scope refuses before claim`() {
        val f = FixtureUi()
        val other = SendScope("other-device", "account", "5.0.13-synth", "window-1", "target-id")
        val r = TrustedTextSendV2(f, f, other).execute(intent)
        assertEquals(SendObservation.NOT_ATTEMPTED, r.observation)
        assertFalse(f.claimed)
    }

    // ---- regression defenses ----

    @Test
    fun `revision regression after send is unknown`() {
        val f = FixtureUi()
        f.onPause = {
            f.renderNewRow()
            f.current = f.current.copy(revision = 1)
        }
        assertEquals(SendObservation.UNKNOWN, f.run().observation)
    }

    @Test
    fun `sequence disorder in snapshot is unknown`() {
        val f = FixtureUi()
        f.current = f.current.copy(rows = listOf(SendRowV2("a", 5, true, "x", SendRowStateV2.RENDERED)))
        // New row minted BELOW the existing watermark: creation-order disorder.
        f.onSend = { f.current = f.current.copy(draft = "", rows = f.current.rows +
            SendRowV2("new-row", 3, true, intent.content, SendRowStateV2.OBSERVED)) }
        assertEquals(SendObservation.UNKNOWN, f.run().observation)
    }

    @Test
    fun `ledger shrink after send is unknown`() {
        val f = FixtureUi()
        f.current = f.current.copy(rows = listOf(
            SendRowV2("a", 1, false, "earlier", SendRowStateV2.RENDERED),
            SendRowV2("b", 2, true, "earlier-out", SendRowStateV2.RENDERED)))
        f.onSend = { f.defaultSendWorld() }
        f.onPause = {
            f.renderNewRow()
            f.current = f.current.copy(rows = f.current.rows.drop(1)) // head row vanished (scroll/virtualization)
        }
        assertEquals(SendObservation.UNKNOWN, f.run().observation)
    }

    @Test
    fun `tracked row mutation after send is unknown`() {
        val f = FixtureUi()
        f.current = f.current.copy(rows = listOf(SendRowV2("a", 1, false, "earlier", SendRowStateV2.RENDERED)))
        f.onSend = { f.defaultSendWorld() }
        f.onPause = {
            f.renderNewRow()
            f.current = f.current.copy(rows = f.current.rows.map {
                if (it.rowId == "a") it.copy(text = "changed") else it
            })
        }
        assertEquals(SendObservation.UNKNOWN, f.run().observation)
    }

    @Test
    fun `two new same-content rows are ambiguous`() {
        val f = FixtureUi()
        f.onSend = {
            f.current = f.current.copy(draft = "", rows = f.current.rows + listOf(
                SendRowV2("new-row", (f.current.rows.lastOrNull()?.sequence ?: 0L) + 1, true, intent.content, SendRowStateV2.OBSERVED),
                SendRowV2("other-new", (f.current.rows.lastOrNull()?.sequence ?: 0L) + 2, true, intent.content, SendRowStateV2.OBSERVED)))
        }
        assertEquals(SendObservation.UNKNOWN, f.run().observation)
    }

    // ---- exceptions and uncertainty ----

    @Test
    fun `input possibly effective then exception is unknown and unrepeatable`() {
        for (error in listOf(false, true)) {
            val f = FixtureUi()
            f.afterInput = { if (error) throw AssertionError("synthetic") else throw IllegalStateException("synthetic") }
            assertEquals(SendObservation.UNKNOWN, f.run().observation)
            assertEquals(1, f.inputs)
            assertEquals(0, f.sends)
            assertEquals(SendObservation.NOT_ATTEMPTED, f.run().observation)
            assertEquals(1, f.inputs)
        }
    }

    @Test
    fun `send exception is unknown and unrepeatable`() {
        for (error in listOf(false, true)) {
            val f = FixtureUi()
            f.onSend = { if (error) throw AssertionError("synthetic") else throw IllegalStateException("synthetic") }
            assertEquals(SendObservation.UNKNOWN, f.run().observation)
            assertEquals(1, f.sends)
            assertEquals(SendObservation.NOT_ATTEMPTED, f.run().observation)
            assertEquals(1, f.sends)
        }
    }

    @Test
    fun `input gate drift before input is unknown without action`() {
        val f = FixtureUi()
        f.onSnapshot = { if (it == 2) f.current = f.current.copy(revision = 9) }
        val r = f.run()
        assertEquals(SendObservation.UNKNOWN, r.observation)
        assertEquals(0, f.inputs)
    }

    @Test
    fun `rejected send action stays unknown`() {
        val h = object : TrustedTextUiV2 by FixtureUi() {
            override fun sendIfUnchanged(before: SendSnapshotV2) = false // platform refused the click
        }
        val attempt = object : DurableSendAttempt {
            var used = false
            override fun claim(request: CommandIntent.SendText, scope: SendScope): Boolean {
                if (used) return false
                used = true
                return true
            }
        }
        val r = TrustedTextSendV2(h, attempt, scope, 4).execute(intent)
        assertEquals(SendObservation.UNKNOWN, r.observation)
    }

    @Test
    fun `rejected input action stays unknown`() {
        val h = object : TrustedTextUiV2 by FixtureUi() {
            override fun inputIfUnchanged(before: SendSnapshotV2, text: String) = false
        }
        val attempt = object : DurableSendAttempt {
            var used = false
            override fun claim(request: CommandIntent.SendText, scope: SendScope): Boolean {
                if (used) return false
                used = true
                return true
            }
        }
        val r = TrustedTextSendV2(h, attempt, scope, 4).execute(intent)
        assertEquals(SendObservation.UNKNOWN, r.observation)
    }

    @Test
    fun `rendered row with uncleared draft stays unknown`() {
        val f = FixtureUi()
        // Row renders as sent but the draft is NOT cleared: ambiguous, must stay UNKNOWN.
        f.onSend = {
            f.current = f.current.copy(draft = intent.content, rows = f.current.rows +
                SendRowV2("new-row", (f.current.rows.lastOrNull()?.sequence ?: 0L) + 1, true, intent.content, SendRowStateV2.OBSERVED))
        }
        assertEquals(SendObservation.UNKNOWN, f.run().observation)
    }

    @Test
    fun `calibrated failure indicator reports local failure`() {
        val f = FixtureUi()
        f.onPause = {
            f.current = f.current.copy(rows = f.current.rows.map {
                if (it.rowId == "new-row") it.copy(state = SendRowStateV2.LOCAL_FAILED) else it
            })
        }
        assertEquals(SendObservation.LOCAL_FAILED, f.run().observation)
    }

    // ---- admission discipline ----

    @Test
    fun `ambiguous target and mentions refuse without claim`() {
        val f = FixtureUi()
        f.current = f.current.copy(uniqueTarget = false)
        assertEquals(SendObservation.NOT_ATTEMPTED, f.run().observation)
        assertFalse(f.claimed)
        val g = FixtureUi()
        assertEquals(
            SendObservation.NOT_ATTEMPTED,
            TrustedTextSendV2(g, g, scope).execute(intent.copy(atList = listOf("someone"))).observation,
        )
        assertFalse(g.claimed)
    }

    @Test
    fun `draft preserved before claim`() {
        val f = FixtureUi()
        f.current = f.current.copy(draft = "user draft")
        assertEquals(SendObservation.NOT_ATTEMPTED, f.run().observation)
        assertFalse(f.claimed)
        assertEquals(0, f.inputs)
    }

    @Test
    fun `no durable claim means no action`() {
        val f = FixtureUi()
        f.allowClaim = false
        val r = f.run()
        assertEquals(SendObservation.NOT_ATTEMPTED, r.observation)
        assertEquals(0, f.inputs)
        assertEquals(0, f.sends)
    }

    // ---- composition with SendTextExecutor (203 blocking semantics unchanged) ----

    @Test
    fun `v2 core composes as SendTextExecutor evidence and default stays blocked`() {
        val driver = FakeUiDriver()
        val gate = FakePauseGate()
        // Default (no adapter provisioned) stays blocked before any navigation/input/send.
        val blocked = CommandRunner(driver, gate).execute(
            intent, ExecutorRegistry.of(SendTextExecutor(trustedSend = null)))
        assertEquals(ExecutionStatus.FAILED, blocked.status)
        assertEquals(ExecutorErrorCodes.COMMAND_NOT_IMPLEMENTED, blocked.errorCode)
        assertEquals(SendTextExecutor.BLOCKED_REASON, blocked.errorReason)
        assertTrue(driver.actionLog.isEmpty())
        // With the v2 core provisioned (synthetic fixture ui), LOCAL_SENT -> Success.
        val f = FixtureUi()
        val sent = CommandRunner(driver, gate).execute(
            intent, ExecutorRegistry.of(SendTextExecutor(trustedSend = TrustedTextSendV2(f, f, scope, 4))))
        assertEquals(ExecutionStatus.SUCCEEDED, sent.status)
        // Unknown observation -> VERIFY_FAILED, never a silent success.
        val g = FixtureUi()
        g.onSend = {}
        val unknown = CommandRunner(driver, gate).execute(
            intent, ExecutorRegistry.of(SendTextExecutor(trustedSend = TrustedTextSendV2(g, g, scope, 4))))
        assertEquals(ExecutionStatus.FAILED, unknown.status)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, unknown.errorCode)
    }
}
