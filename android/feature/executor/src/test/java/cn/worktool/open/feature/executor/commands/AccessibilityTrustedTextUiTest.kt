/*
 * Copyright 2026 WorkTool-Open contributors; Apache-2.0 (see LICENSE).
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.rules.MatchSpec
import cn.worktool.open.core.accessibility.rules.SelectorDef
import cn.worktool.open.core.accessibility.tree.NodeRect
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.fake.EDIT_TEXT
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.TEXT_VIEW
import cn.worktool.open.feature.executor.fake.VIEW_GROUP
import cn.worktool.open.feature.executor.fake.fakeNode
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.UiDriver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Android production adapter matrix on SYNTHETIC trees (P1-SEND-ADAPTER lane).
 *
 * The selectors here are deliberately synthetic (com.example.synth) — NO WeCom
 * calibration is claimed: the G5 2026-11-12 round never reached the chat screen
 * (CALIB-FINDINGS #6), so no real profile can be registered today. These tests verify
 * the adapter mechanics over the same UiNode/SelectorEngine channel the real
 * accessibility driver feeds: real-tree snapshot -> minted row identity -> observation
 * ledger -> guarded input/send -> permanent break on continuity violation.
 */
class AccessibilityTrustedTextUiTest {

    private companion object {
        const val PKG = "com.example.synth"
        const val VERSION = "5.0.13-synth"
        fun res(id: String) = "$PKG:id/$id"
        fun sel(id: String, resourceId: String) = SelectorDef(id, MatchSpec(resourceId = resourceId))
    }

    /** Synthetic profile; explicitly labeled as claiming no WeCom calibration. */
    private fun profile(withFailureIndicator: Boolean = true) = CalibratedChatEvidenceProfile(
        appVersion = VERSION,
        chatTitle = sel("synth.title", res("title")),
        messageList = sel("synth.list", res("list")),
        messageRow = sel("synth.row", res("row")),
        rowTextNode = sel("synth.rowtext", res("text")),
        outgoingMarker = sel("synth.out", res("out_marker")),
        failureIndicator = if (withFailureIndicator) sel("synth.fail", res("fail")) else null,
        chatInput = sel("synth.input", res("input")),
        sendButton = sel("synth.send", res("send")),
        evidenceRef = "synthetic-test-only",
    )

    /** Root wrapper exposing a controllable window identity (packageName/windowId). */
    private class WindowedRoot(
        delegate: cn.worktool.open.feature.executor.fake.FakeExecutorNode,
        override val packageName: String?,
        override val windowId: Int?,
    ) : UiNode by delegate

    /** FakeUiDriver keeps the action channel; only the active-root view is added. */
    private class ActiveRootDriver(
        base: UiDriver,
        private val rootProvider: () -> UiNode?,
    ) : UiDriver by base {
        override fun currentActiveRoot(): UiNode? = rootProvider()
    }

    /** Synthetic chat world: every node gets distinct bounds so value-identity dedup
     *  never collapses distinct rows (same-text rows must stay distinct observations). */
    private class SynthChat(val titleText: String) {
        val title = fakeNode(text = titleText, resId = res("title"), cls = TEXT_VIEW, bounds = NodeRect(0, 0, 1080, 96))
        val list = fakeNode(resId = res("list"), cls = VIEW_GROUP, scrollable = true, bounds = NodeRect(0, 96, 1080, 1980))
        val input = fakeNode(resId = res("input"), cls = EDIT_TEXT, editable = true, clickable = true, bounds = NodeRect(0, 1980, 1080, 2080))
        val send = fakeNode(resId = res("send"), cls = TEXT_VIEW, clickable = true, bounds = NodeRect(900, 1980, 1080, 2080))
        val root = fakeNode(cls = VIEW_GROUP, bounds = NodeRect(0, 0, 1080, 2400)) {
            add(fakeNode(cls = VIEW_GROUP, bounds = NodeRect(0, 0, 1080, 96)) { add(title) })
            add(list)
            add(fakeNode(cls = VIEW_GROUP, bounds = NodeRect(0, 1980, 1080, 2080)) {
                add(input)
                add(send)
            })
        }

        private var nextTop = 110

        /** Adds a row; returns its text node for later mutation. Distinct bounds per row. */
        fun addRow(text: String, outgoing: Boolean, failed: Boolean = false) {
            val top = nextTop
            nextTop += 90
            val row = fakeNode(resId = res("row"), cls = VIEW_GROUP, bounds = NodeRect(0, top, 1080, top + 90))
            val textNode = fakeNode(text = text, resId = res("text"), cls = TEXT_VIEW, bounds = NodeRect(10, top + 8, 880, top + 82))
            row.add(textNode)
            if (outgoing) row.add(fakeNode(resId = res("out_marker"), cls = VIEW_GROUP, bounds = NodeRect(900, top + 8, 990, top + 82)))
            if (failed) row.add(fakeNode(resId = res("fail"), cls = VIEW_GROUP, bounds = NodeRect(1000, top + 8, 1070, top + 82)))
            list.add(row)
        }

        /** Send effect: input draft becomes a new outgoing row and the draft clears. */
        fun commitSend() {
            val text = input.textValue
            if (!text.isNullOrBlank()) {
                addRow(text, outgoing = true)
                input.textValue = null
            }
        }
    }

    private fun scope(windowToken: String = "$PKG#3") =
        SendScope("device-1", "account-1", VERSION, windowToken, "target-1")

    private fun world(title: String = "外部群测试群"): SynthChat = SynthChat(title)

    private fun driverOf(chat: SynthChat, windowId: Int? = 3): Pair<ActiveRootDriver, FakeUiDriver> {
        val base = FakeUiDriver()
        val root = WindowedRoot(chat.root, PKG, windowId)
        val driver = ActiveRootDriver(base) { root }
        val sendEffect: () -> Unit = {
            val last = base.actionLog.lastOrNull()
            if (last != null && last.startsWith("click(") && last.contains(res("send"))) chat.commitSend()
        }
        base.onAfterAction = sendEffect
        return driver to base
    }

    private val intent = CommandIntent.SendText("外部群测试群", "synthetic-body")

    // ---- snapshot mechanics ----

    @Test
    fun `snapshot seeds ledger rows with minted identity and observed target`() {
        val chat = world()
        chat.addRow("历史入站消息", outgoing = false)
        chat.addRow("历史出站消息", outgoing = true)
        val (driver, _) = driverOf(chat)
        val ui = AccessibilityTrustedTextUi(driver, profile(), scope())
        val first = ui.snapshot()
        assertNotNull(first)
        first!!
        assertEquals("外部群测试群", first.exactTarget)
        assertTrue(first.uniqueTarget)
        assertEquals("", first.draft)
        assertEquals(2, first.rows.size)
        assertEquals(listOf(false, true), first.rows.map { it.outgoing })
        assertTrue(first.rows.all { it.state == SendRowStateV2.OBSERVED })
        assertTrue(first.rows.map { it.rowId }.distinct().size == 2)
        assertTrue(first.rows.zipWithNext().all { (a, b) -> a.sequence < b.sequence })
        // Second observation of the same tree advances stability state (indicator registered).
        val second = ui.snapshot()
        assertNotNull(second)
        assertTrue(second!!.rows.all { it.state == SendRowStateV2.RENDERED })
    }

    @Test
    fun `ambiguous title makes the observation untrusted`() {
        val chat = world()
        chat.addRow("历史", outgoing = false)
        chat.root.add(fakeNode(text = "外部群测试群", resId = res("title"), cls = TEXT_VIEW, bounds = NodeRect(0, 2200, 540, 2300)))
        val (driver, _) = driverOf(chat)
        val ui = AccessibilityTrustedTextUi(driver, profile(), scope())
        assertNull(ui.snapshot())
    }

    @Test
    fun `unknown or different window identity denies an observation`() {
        val chat = world()
        for (windowId in listOf(null, -1, 7)) {
            val (driver, base) = driverOf(chat, windowId)
            val ui = AccessibilityTrustedTextUi(driver, profile(), scope())
            assertNull(ui.snapshot())
            assertTrue(base.actionLog.isEmpty())
        }
    }

    @Test
    fun `input and send use the validated observation nodes`() {
        for (send in listOf(false, true)) {
            val base = FakeUiDriver()
            val original = world()
            val other = world("other-room")
            var reads = 0
            val driver = ActiveRootDriver(base) {
                val chat = if (++reads <= 2) original else other
                WindowedRoot(chat.root, PKG, 3)
            }
            val ui = AccessibilityTrustedTextUi(driver, profile(), scope())
            val before = ui.snapshot()!!
            var invoked: UiNode? = null
            val actionDriver = object : UiDriver by driver {
                override fun inputText(node: UiNode, text: String): Boolean {
                    invoked = node
                    return true
                }
                override fun click(node: UiNode): Boolean {
                    invoked = node
                    return true
                }
            }
            val actionUi = AccessibilityTrustedTextUi(actionDriver, profile(), scope())
            if (send) assertTrue(actionUi.sendIfUnchanged(before))
            else assertTrue(actionUi.inputIfUnchanged(before, "synthetic"))
            assertEquals(2, reads)
            assertTrue(invoked === if (send) original.send else original.input)
        }
    }

    // ---- ledger continuity (the v2 watermark defense) ----

    @Test
    fun `tracked row disappearance permanently breaks the session`() {
        val chat = world()
        chat.addRow("第一行", outgoing = false)
        chat.addRow("第二行", outgoing = false)
        val (driver, _) = driverOf(chat)
        val ui = AccessibilityTrustedTextUi(driver, profile(), scope())
        assertNotNull(ui.snapshot())
        // Scroll/virtualization removes the head row.
        chat.list.children.first().detachFromParent()
        assertNull(ui.snapshot())
        // Even after the row returns, the session stays broken (no silent ledger repair).
        chat.addRow("第一行", outgoing = false)
        assertNull(ui.snapshot())
    }

    @Test
    fun `tracked row text change breaks the session`() {
        val chat = world()
        chat.addRow("原始文本", outgoing = false)
        val (driver, _) = driverOf(chat)
        val ui = AccessibilityTrustedTextUi(driver, profile(), scope())
        assertNotNull(ui.snapshot())
        (chat.list.children.single().children[0] as cn.worktool.open.feature.executor.fake.FakeExecutorNode).textValue = "改写文本"
        assertNull(ui.snapshot())
    }

    // ---- row states ----

    @Test
    fun `calibrated failure indicator mints LOCAL_FAILED only after stable observations`() {
        // W8 A2：一次性铸造被稳定门取代——W7 轨迹实证失败指示槽在成功路径也瞬态出现，
        // 单次命中即永判 LOCAL_FAILED 会误伤健康发送。首拍=OBSERVED，连续第 2 拍才铸。
        val chat = world()
        chat.addRow("失败的历史消息", outgoing = true, failed = true)
        val (driver, _) = driverOf(chat)
        val ui = AccessibilityTrustedTextUi(driver, profile(), scope())
        val first = ui.snapshot()
        assertNotNull(first)
        assertEquals("首次失败观察不得直接铸造 LOCAL_FAILED（瞬态防护）",
            SendRowStateV2.OBSERVED, first!!.rows.single().state)
        val second = ui.snapshot()
        assertNotNull(second)
        assertEquals("连续第二次失败观察铸造 LOCAL_FAILED（稳定门=stableObservations）",
            SendRowStateV2.LOCAL_FAILED, second!!.rows.single().state)
        val third = ui.snapshot()
        assertEquals("LOCAL_FAILED 一经铸造保持永久", SendRowStateV2.LOCAL_FAILED, third!!.rows.single().state)
    }

    @Test
    fun `failure indicator blip on success path never mints LOCAL_FAILED`() {
        // W8 A2 反例：失败指示瞬态出现一拍后消失（成功路径 t+2s 状态槽实证形态）——
        // 不得误判；随后照常 RENDERED。
        val chat = world()
        chat.addRow("历史", outgoing = true)
        val (driver, _) = driverOf(chat)
        val ui = AccessibilityTrustedTextUi(driver, profile(), scope())
        assertNotNull(ui.snapshot()) // 第 1 拍：正常
        val row = chat.list.children.last()
        row.add(fakeNode(resId = res("fail"), cls = VIEW_GROUP, bounds = NodeRect(1000, 110, 1070, 190)))
        val blip = ui.snapshot() // 第 2 拍：失败槽瞬态出现
        assertNotNull(blip)
        assertEquals("瞬态单拍失败指示不得铸造 LOCAL_FAILED", SendRowStateV2.OBSERVED, blip!!.rows.single().state)
        (row.children.lastOrNull { it.viewIdResourceName == res("fail") })?.detachFromParent()
        val after = ui.snapshot()
        assertNotNull(after)
        assertEquals("瞬态消失后恢复观察计数", SendRowStateV2.OBSERVED, after!!.rows.single().state)
        val stabilized = ui.snapshot()
        assertEquals("随后照常 RENDERED（失败从未铸造）", SendRowStateV2.RENDERED, stabilized!!.rows.single().state)
    }

    @Test
    fun `LOCAL_FAILED stays permanent when the indicator later disappears`() {
        // W8 审计 R3：铸造后偶现非 failed 拍不得回退（applyContinuity :412 守卫的回归锁）。
        val chat = world()
        val row = fakeNode(resId = res("row"), cls = VIEW_GROUP, bounds = NodeRect(0, 110, 1080, 200))
        row.add(fakeNode(text = "先失败后消失", resId = res("text"), cls = TEXT_VIEW, bounds = NodeRect(10, 118, 880, 192)))
        val failNode = fakeNode(resId = res("fail"), cls = VIEW_GROUP, bounds = NodeRect(1000, 118, 1070, 192))
        row.add(failNode)
        chat.list.add(row)
        val (driver, _) = driverOf(chat)
        val ui = AccessibilityTrustedTextUi(driver, profile(), scope())
        assertNotNull(ui.snapshot()) // 第 1 拍 failed
        val second = ui.snapshot() // 第 2 拍 failed → 铸造
        assertEquals(SendRowStateV2.LOCAL_FAILED, second!!.rows.single().state)
        failNode.detachFromParent() // 指示消失（偶现非 failed 拍）
        val third = ui.snapshot()
        val fourth = ui.snapshot()
        assertEquals("LOCAL_FAILED 铸造后不随指示消失回退（永久性）",
            SendRowStateV2.LOCAL_FAILED, third!!.rows.single().state)
        assertEquals(SendRowStateV2.LOCAL_FAILED, fourth!!.rows.single().state)
    }

    // ---- outgoing geometry post-filter (W8 A1) ----

    @Test
    fun `outgoing geometry rule rejects marker on the wrong side of the row`() {
        // 出向=头像标记在行右半；标记出现在左半（入向形态）不得判出向——方向永不猜。
        val chat = world()
        chat.addRow("出向行-右侧标记", outgoing = true)
        val incoming = fakeNode(resId = res("row"), cls = VIEW_GROUP, bounds = NodeRect(0, 400, 1080, 490))
        incoming.add(fakeNode(text = "入向行", resId = res("text"), cls = TEXT_VIEW, bounds = NodeRect(200, 408, 900, 482)))
        incoming.add(fakeNode(resId = res("out_marker"), cls = VIEW_GROUP, bounds = NodeRect(30, 408, 120, 482)))
        chat.list.add(incoming)
        val (driver, _) = driverOf(chat)
        val ui = AccessibilityTrustedTextUi(driver, profile().copy(
            outgoingGeometry = OutgoingGeometryRule(markerCenterInRightHalf = true)), scope())
        val snap = ui.snapshot()
        assertNotNull(snap)
        assertEquals("右侧标记判出向", true, snap!!.rows[0].outgoing)
        assertEquals("左侧标记（入向形态）不判出向", false, snap.rows[1].outgoing)
    }

    @Test
    fun `outgoing geometry rule treats empty bounds as no match`() {
        val chat = world()
        val row = fakeNode(resId = res("row"), cls = VIEW_GROUP, bounds = NodeRect(0, 110, 1080, 200))
        row.add(fakeNode(text = "空bounds标记行", resId = res("text"), cls = TEXT_VIEW, bounds = NodeRect(10, 118, 880, 192)))
        row.add(fakeNode(resId = res("out_marker"), cls = VIEW_GROUP, bounds = NodeRect(0, 0, 0, 0)))
        chat.list.add(row)
        val (driver, _) = driverOf(chat)
        val ui = AccessibilityTrustedTextUi(driver, profile().copy(
            outgoingGeometry = OutgoingGeometryRule(markerCenterInRightHalf = true)), scope())
        val snap = ui.snapshot()
        assertNotNull(snap)
        assertEquals("空 bounds 标记不得判出向（fail-safe）", false, snap!!.rows.single().outgoing)
    }

    @Test
    fun `null geometry rule keeps legacy presence semantics`() {
        val chat = world()
        val row = fakeNode(resId = res("row"), cls = VIEW_GROUP, bounds = NodeRect(0, 110, 1080, 200))
        row.add(fakeNode(text = "左侧标记但无几何规则", resId = res("text"), cls = TEXT_VIEW, bounds = NodeRect(200, 118, 900, 192)))
        row.add(fakeNode(resId = res("out_marker"), cls = VIEW_GROUP, bounds = NodeRect(30, 118, 120, 192)))
        chat.list.add(row)
        val (driver, _) = driverOf(chat)
        val ui = AccessibilityTrustedTextUi(driver, profile().copy(outgoingGeometry = null), scope())
        val snap = ui.snapshot()
        assertNotNull(snap)
        assertEquals("无几何规则=标记存在即出向（旧语义保留）", true, snap!!.rows.single().outgoing)
    }

    @Test
    fun `profile without failure indicator never renders rows`() {
        val chat = world()
        chat.addRow("历史", outgoing = true)
        val (driver, _) = driverOf(chat)
        val ui = AccessibilityTrustedTextUi(driver, profile(withFailureIndicator = false), scope())
        repeat(3) { assertNotNull(ui.snapshot()) }
        repeat(3) {
            val snap = ui.snapshot()
            assertTrue(snap!!.rows.all { it.state == SendRowStateV2.OBSERVED })
        }
    }

    // ---- guarded mutations ----

    @Test
    fun `input if unchanged sets draft text only on a matching gate`() {
        val chat = world()
        chat.addRow("历史", outgoing = false)
        val (driver, _) = driverOf(chat)
        val ui = AccessibilityTrustedTextUi(driver, profile(), scope())
        val before = ui.snapshot()!!
        assertTrue(ui.inputIfUnchanged(before, "hello"))
        assertEquals("hello", chat.input.textValue)
        // A drifted world (draft edited externally) refuses without touching the field.
        val before2 = ui.snapshot()!!
        chat.input.textValue = "user typed"
        chat.title.textValue = "另一个会话"
        assertTrue(!ui.inputIfUnchanged(before2, "again"))
        assertEquals("user typed", chat.input.textValue)
    }

    @Test
    fun `send if unchanged clicks only on a matching gate`() {
        val chat = world()
        chat.addRow("历史", outgoing = false)
        val (driver, base) = driverOf(chat)
        val ui = AccessibilityTrustedTextUi(driver, profile(), scope())
        val before = ui.snapshot()!!
        assertTrue(ui.inputIfUnchanged(before, intent.content))
        val gate = ui.snapshot()!!
        assertTrue(gate.draft == intent.content)
        assertTrue(ui.sendIfUnchanged(gate))
        // The registered world effect ran: new row, draft cleared.
        assertEquals("", ui.snapshot()!!.draft)
        assertEquals(2, ui.snapshot()!!.rows.size)
        assertTrue(base.actionLog.any { it.startsWith("click(") && it.contains(res("send")) })
        // After the world drifted, a stale gate is refused without a second click.
        val stale = ui.snapshot()!!
        chat.addRow("并发入站", outgoing = false)
        assertTrue(!ui.sendIfUnchanged(stale))
        assertEquals(1, base.actionLog.count { it.startsWith("click(") && it.contains(res("send")) })
    }

    // ---- registry discipline (production blocking at profile level) ----

    @Test
    fun `registry starts empty and lookup of uncalibrated versions fails`() {
        assertTrue(CalibratedChatEvidenceRegistry.registeredVersions().isEmpty())
        assertNull(CalibratedChatEvidenceRegistry.lookup("5.0.13(84802)"))
    }

    @Test
    fun `profile version mismatch fails fast`() {
        val chat = world()
        val (driver, _) = driverOf(chat)
        val wrongScope = SendScope("device-1", "account-1", "other-version", "$PKG#-1", "target-1")
        var threw = false
        try {
            AccessibilityTrustedTextUi(driver, profile(), wrongScope)
        } catch (expected: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    // ---- end to end with the v2 core ----

    /** Per-test one-shot durable claim fixture. */
    private class OneShotClaim : DurableSendAttempt {
        var used = false
        override fun claim(request: CommandIntent.SendText, scope: SendScope): Boolean {
            if (used) return false
            used = true
            return true
        }
    }

    @Test
    fun `end to end fresh chat confirms local send`() {
        val chat = world()
        val (driver, _) = driverOf(chat)
        val ui = AccessibilityTrustedTextUi(driver, profile(), scope())
        val core = TrustedTextSendV2(ui, OneShotClaim(), scope(), maxPolls = 6)
        val result = core.execute(intent)
        assertEquals(SendObservation.LOCAL_SENT, result.observation)
    }

    @Test
    fun `end to end old same-text row alone never confirms`() {
        val chat = world()
        chat.addRow(intent.content, outgoing = true) // history already contains the same text
        val (driver, base) = driverOf(chat)
        base.onAfterAction = null // send click accepted but produces no world effect
        val ui = AccessibilityTrustedTextUi(driver, profile(), scope())
        val core = TrustedTextSendV2(ui, OneShotClaim(), scope(), maxPolls = 3)
        val result = core.execute(intent)
        assertEquals(SendObservation.UNKNOWN, result.observation)
    }

    @Test
    fun `end to end old same-text row does not steal a real send confirmation`() {
        val chat = world()
        chat.addRow(intent.content, outgoing = true) // old row with exactly the same text
        val (driver, _) = driverOf(chat)
        val ui = AccessibilityTrustedTextUi(driver, profile(), scope())
        val core = TrustedTextSendV2(ui, OneShotClaim(), scope(), maxPolls = 6)
        val result = core.execute(intent)
        assertEquals(SendObservation.LOCAL_SENT, result.observation)
        // The confirmed row is the newly appended one (2 rows now), not the old one.
        assertEquals(2, ui.snapshot()!!.rows.size)
    }

    @Test
    fun `end to end incoming row with same text never confirms`() {
        val chat = world()
        val (driver, base) = driverOf(chat)
        val inboundEffect: () -> Unit = {
            val last = base.actionLog.lastOrNull()
            if (last != null && last.startsWith("click(") && last.contains(res("send"))) {
                chat.addRow(intent.content, outgoing = false) // inbound same text lands instead
                chat.input.textValue = null
            }
        }
        base.onAfterAction = inboundEffect
        val ui = AccessibilityTrustedTextUi(driver, profile(), scope())
        val core = TrustedTextSendV2(ui, OneShotClaim(), scope(), maxPolls = 3)
        assertEquals(SendObservation.UNKNOWN, core.execute(intent).observation)
    }
}
