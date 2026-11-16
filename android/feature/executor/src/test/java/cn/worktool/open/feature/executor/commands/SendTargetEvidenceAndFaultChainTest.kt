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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1 blocks 1a/1b/1d JVM matrix: target identity evidence chain, explicit foreign-window
 * sentinel, and structured post-send fault classification. All trees/selectors are
 * SYNTHETIC (com.example.synth) — no WeCom calibration is claimed anywhere here.
 */
class SendTargetEvidenceAndFaultChainTest {

    private companion object {
        const val PKG = "com.example.synth"
        const val VERSION = "5.0.13-synth"
        fun res(id: String) = "$PKG:id/$id"
    }

    private fun sel(id: String, resId: String) = SelectorDef(id, MatchSpec(resourceId = resId))

    private fun profile() = CalibratedChatEvidenceProfile(
        appVersion = VERSION,
        chatTitle = sel("synth.title", res("title")),
        messageList = sel("synth.list", res("list")),
        messageRow = sel("synth.row", res("row")),
        rowTextNode = sel("synth.rowtext", res("text")),
        outgoingMarker = sel("synth.out", res("out_marker")),
        failureIndicator = sel("synth.fail", res("fail")),
        chatInput = sel("synth.input", res("input")),
        sendButton = sel("synth.send", res("send")),
        evidenceRef = "synthetic-test-only",
    )

    /** Windowed synthetic chat: unique title/list/input/send anchors + rows. */
    private class WindowedRoot(delegate: UiNode, override val packageName: String?, override val windowId: Int?) :
        UiNode by delegate

    private class SynthChat(val titleText: String = "synthetic-target-room") {
        val title = fakeNode(text = titleText, resId = res("title"), cls = TEXT_VIEW, bounds = NodeRect(0, 0, 1080, 96))
        val list = fakeNode(resId = res("list"), cls = VIEW_GROUP, scrollable = true, bounds = NodeRect(0, 96, 1080, 1900))
        val input = fakeNode(resId = res("input"), cls = EDIT_TEXT, editable = true, clickable = true, bounds = NodeRect(0, 1900, 1080, 2000))
        val send = fakeNode(resId = res("send"), cls = TEXT_VIEW, clickable = true, bounds = NodeRect(900, 1900, 1080, 2000))
        val root = fakeNode(cls = VIEW_GROUP, bounds = NodeRect(0, 0, 1080, 2400)) {
            add(fakeNode(cls = VIEW_GROUP, bounds = NodeRect(0, 0, 1080, 96)) { add(title) })
            add(list)
            add(fakeNode(cls = VIEW_GROUP, bounds = NodeRect(0, 1900, 1080, 2000)) { add(input); add(send) })
        }

        fun addRow(text: String, outgoing: Boolean, failed: Boolean = false) {
            val top = 100 + list.childCount * 90
            val row = fakeNode(resId = res("row"), cls = VIEW_GROUP, bounds = NodeRect(0, top, 1080, top + 90))
            row.add(fakeNode(text = text, resId = res("text"), cls = TEXT_VIEW, bounds = NodeRect(10, top + 8, 880, top + 82)))
            if (outgoing) row.add(fakeNode(resId = res("out_marker"), cls = VIEW_GROUP, bounds = NodeRect(900, top + 8, 990, top + 82)))
            if (failed) row.add(fakeNode(resId = res("fail"), cls = VIEW_GROUP, bounds = NodeRect(1000, top + 8, 1070, top + 82)))
            list.add(row)
        }
    }

    private class ActiveRootDriver(base: UiDriver, private val rootProvider: () -> UiNode?) : UiDriver by base {
        override fun currentActiveRoot(): UiNode? = rootProvider()
    }

    private fun driverOf(root: UiNode?): Pair<ActiveRootDriver, FakeUiDriver> {
        val base = FakeUiDriver()
        return ActiveRootDriver(base) { root } to base
    }

    private val intent = CommandIntent.SendText("synthetic-target-room", "synthetic-body")

    // ---- block 1a: evidence collector ----

    @Test
    fun `bound evidence captures window anchors title and structural digest`() {
        val chat = SynthChat()
        chat.addRow("历史入站", outgoing = false)
        chat.addRow("历史出站", outgoing = true)
        val (driver, _) = driverOf(WindowedRoot(chat.root, PKG, 7))
        val collector = AccessibilitySendTargetEvidenceCollector(driver, profile(), targetPackage = PKG)
        val evidence = collector.collect(intent.targetRoom)
        assertEquals(TargetIdentityVerdict.WINDOW_AND_DISPLAY_TITLE_BOUND, evidence.verdict)
        val binding = evidence.binding!!
        assertEquals(PKG, binding.windowPackage)
        assertEquals(7, binding.windowId)
        assertEquals(intent.targetRoom, binding.observedTitle)
        assertEquals(2, binding.observedRowCount)
        assertEquals("synthetic-test-only", binding.evidenceRef)
        assertTrue(binding.treeDigest.matches(Regex("[0-9a-f]{64}")))
        // Structural digest: a same-shape world with a different row count digests differently.
        val other = SynthChat()
        other.addRow("历史入站", outgoing = false)
        val (driver2, _) = driverOf(WindowedRoot(other.root, PKG, 7))
        val otherEvidence = AccessibilitySendTargetEvidenceCollector(driver2, profile(), targetPackage = PKG)
            .collect(intent.targetRoom)
        assertNotEquals(binding.treeDigest, otherEvidence.binding!!.treeDigest)
    }

    @Test
    fun `title mismatch anchor missing ambiguous and foreign window refuse with verdicts`() {
        // mismatch: unique anchor shows another room
        val mismatch = SynthChat(titleText = "another-room")
        val (d1, _) = driverOf(WindowedRoot(mismatch.root, PKG, 1))
        assertEquals(TargetIdentityVerdict.TITLE_MISMATCH,
            AccessibilitySendTargetEvidenceCollector(d1, profile(), PKG).collect(intent.targetRoom).verdict)
        // missing: no title node anywhere
        val noTitle = fakeNode(cls = VIEW_GROUP) { add(fakeNode(resId = res("list"), cls = VIEW_GROUP)) }
        val (d2, _) = driverOf(WindowedRoot(noTitle, PKG, 1))
        assertEquals(TargetIdentityVerdict.ANCHOR_MISSING,
            AccessibilitySendTargetEvidenceCollector(d2, profile(), PKG).collect(intent.targetRoom).verdict)
        // ambiguous: two distinct title nodes with the target text
        val ambiguous = SynthChat()
        ambiguous.root.add(fakeNode(text = intent.targetRoom, resId = res("title"), cls = TEXT_VIEW, bounds = NodeRect(0, 2200, 540, 2300)))
        val (d3, _) = driverOf(WindowedRoot(ambiguous.root, PKG, 1))
        assertEquals(TargetIdentityVerdict.ANCHOR_AMBIGUOUS,
            AccessibilitySendTargetEvidenceCollector(d3, profile(), PKG).collect(intent.targetRoom).verdict)
        // foreign window package
        val chat = SynthChat()
        val (d4, _) = driverOf(WindowedRoot(chat.root, "com.other.foreign", 1))
        assertEquals(TargetIdentityVerdict.WINDOW_FOREIGN,
            AccessibilitySendTargetEvidenceCollector(d4, profile(), PKG).collect(intent.targetRoom).verdict)
        val (unknown, _) = driverOf(WindowedRoot(chat.root, PKG, null))
        assertEquals(TargetIdentityVerdict.WINDOW_MISSING,
            AccessibilitySendTargetEvidenceCollector(unknown, profile(), PKG).collect(intent.targetRoom).verdict)
        // no active root at all
        val (d5, _) = driverOf(null)
        assertEquals(TargetIdentityVerdict.WINDOW_MISSING,
            AccessibilitySendTargetEvidenceCollector(d5, profile(), PKG).collect(intent.targetRoom).verdict)
    }

    /**
     * W1-LOW-2（W6 审计登记：仅 title 锚有零/多命中测试锚）补齐——messageList
     * 锚的零命中（ANCHOR_MISSING）/多命中（ANCHOR_AMBIGUOUS）分支直接测试锚：
     * title 锚唯一且文本匹配，仅 list 容器缺位/重复，各自拒绝且不产出 binding。
     */
    @Test
    fun `messageList anchor zero-hit and multi-hit refuse with verdicts and no binding`() {
        // 零命中：唯一 title 且文本匹配，但全树无 list 容器
        val noList = fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(text = intent.targetRoom, resId = res("title"), cls = TEXT_VIEW))
        }
        val (d1, _) = driverOf(WindowedRoot(noList, PKG, 1))
        val missing = AccessibilitySendTargetEvidenceCollector(d1, profile(), PKG).collect(intent.targetRoom)
        assertEquals(TargetIdentityVerdict.ANCHOR_MISSING, missing.verdict)
        assertNull(missing.binding)

        // 多命中：两个不同 list 容器（identityKey=class|id|text|desc|bounds 值语义，
        // 需 bounds 各异才是两个不同节点）同时存在
        val twoLists = fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(text = intent.targetRoom, resId = res("title"), cls = TEXT_VIEW))
            add(fakeNode(resId = res("list"), cls = VIEW_GROUP, scrollable = true, bounds = NodeRect(0, 96, 1080, 1000)))
            add(fakeNode(resId = res("list"), cls = VIEW_GROUP, scrollable = true, bounds = NodeRect(0, 1000, 1080, 1900)))
        }
        val (d2, _) = driverOf(WindowedRoot(twoLists, PKG, 1))
        val ambiguous = AccessibilitySendTargetEvidenceCollector(d2, profile(), PKG).collect(intent.targetRoom)
        assertEquals(TargetIdentityVerdict.ANCHOR_AMBIGUOUS, ambiguous.verdict)
        assertNull(ambiguous.binding)
    }

    @Test
    fun `scope provisioning only from bound evidence and unbound template`() {
        val chat = SynthChat()
        val (driver, _) = driverOf(WindowedRoot(chat.root, PKG, 7))
        val evidence = AccessibilitySendTargetEvidenceCollector(driver, profile(), PKG).collect(intent.targetRoom)
        val template = SendScope("device-1", "account-1", VERSION, "", intent.targetRoom)
        val scope = SendScopeIdentityChain.provisionScope(template, intent.targetRoom, evidence)
        assertNotNull(scope)
        assertEquals("$PKG#7", scope!!.windowGeneration)
        assertTrue(scope.valid())
        assertTrue(SendScopeIdentityChain.matchesEvidence(scope, evidence))
        // prefilled windowGeneration (config-copied identity) must never pass as evidence
        assertNull(SendScopeIdentityChain.provisionScope(
            template.copy(windowGeneration = "$PKG#7"), intent.targetRoom, evidence))
        // non-BOUND evidence never provisions
        assertNull(SendScopeIdentityChain.provisionScope(template, intent.targetRoom,
            TargetIdentityEvidence(TargetIdentityVerdict.TITLE_MISMATCH, null)))
        // blank administrative fields never provision
        assertNull(SendScopeIdentityChain.provisionScope(
            template.copy(account = ""), intent.targetRoom, evidence))
        // collecting for another room refuses (collector binds only the requested target)
        assertNull(AccessibilitySendTargetEvidenceCollector(driver, profile(), PKG).collect("another-room").binding)
    }

    // ---- block 1b: foreign window sentinel on the adapter ----

    private class CountingWatch(var intrusions: Long = 0L) : SendWindowWatch {
        var observable = true
        var foreign: List<SendWindowWatch.ForegroundWindowFacts> =
            listOf(SendWindowWatch.ForegroundWindowFacts(PKG, 3, active = true, focused = true))
        override fun foreignIntrusionCount(): Long? = if (observable) intrusions else null
        override fun foregroundWindows(): List<SendWindowWatch.ForegroundWindowFacts>? =
            if (observable) foreign else null
    }

    /** Armed adapter world; [afterSendAction] runs right after the send click commits. */
    private fun armedAdapter(
        watch: CountingWatch?,
        chat: SynthChat = SynthChat(),
        afterSendAction: () -> Unit = {},
    ): AccessibilityTrustedTextUi {
        val base = FakeUiDriver()
        val root = WindowedRoot(chat.root, PKG, 3)
        val driver = ActiveRootDriver(base) { root }
        base.onAfterAction = {
            val last = base.actionLog.lastOrNull()
            if (last != null && last.startsWith("click(") && last.contains(res("send"))) {
                val text = chat.input.textValue
                if (!text.isNullOrBlank()) {
                    chat.addRow(text, outgoing = true)
                    chat.input.textValue = null
                }
                afterSendAction()
            }
        }
        val scope = SendScope("device-1", "account-1", VERSION, "$PKG#3", intent.targetRoom)
        return if (watch == null) AccessibilityTrustedTextUi(driver, profile(), scope)
        else AccessibilityTrustedTextUi(driver, profile(), scope, windowWatch = watch)
    }

    private val armedScope = SendScope("device-1", "account-1", VERSION, "$PKG#3", intent.targetRoom)

    private fun alwaysClaim() = object : DurableSendAttempt {
        override fun claim(request: CommandIntent.SendText, scope: SendScope) = true
    }

    @Test
    fun `foreign window between send action and post-verification breaks session with FOREIGN_WINDOW`() {
        val watch = CountingWatch()
        val chat = SynthChat()
        chat.addRow("历史", outgoing = false)
        // The send click commits the new outgoing row; the foreign window intrudes right
        // after the action and disappears before the next tree poll — only the sentinel
        // counter catches it.
        val ui = armedAdapter(watch, chat, afterSendAction = { watch.intrusions += 1 })
        val result = TrustedTextSendV2(ui, alwaysClaim(), armedScope).execute(intent)
        assertEquals(SendObservation.UNKNOWN, result.observation)
        assertEquals(SendFaultKind.FOREIGN_WINDOW, result.fault)
        // The session is permanently broken: later snapshots stay null with the class.
        assertNull(ui.snapshot())
        assertEquals(SendFaultKind.FOREIGN_WINDOW, ui.lastObservationFailure()!!.kind)
    }

    @Test
    fun `unobservable watch arms fail-closed while stable armed world still reaches LOCAL_SENT`() {
        val unobservable = CountingWatch().apply { observable = false }
        val broken = armedAdapter(unobservable)
        assertNull(broken.snapshot()) // fail-closed arming
        assertEquals(SendFaultKind.FOREIGN_WINDOW, broken.lastObservationFailure()!!.kind)

        val stable = CountingWatch() // observable, zero intrusions, no foreign active window
        val chat = SynthChat()
        chat.addRow("历史", outgoing = false)
        val result = TrustedTextSendV2(armedAdapter(stable, chat), alwaysClaim(), armedScope).execute(intent)
        assertEquals(SendObservation.LOCAL_SENT, result.observation)
        assertEquals(SendFaultKind.LOCAL_SENT_EVIDENCE, result.fault)

        // no watch at all: unchanged legacy behavior on the same stable world
        val chat2 = SynthChat()
        chat2.addRow("历史", outgoing = false)
        assertEquals(SendObservation.LOCAL_SENT,
            TrustedTextSendV2(armedAdapter(null, chat2), alwaysClaim(), armedScope).execute(intent).observation)
    }

    @Test
    fun `foreign active window during verification breaks session`() {
        val watch = CountingWatch().apply {
            foreign = listOf(SendWindowWatch.ForegroundWindowFacts("com.other.app", 9, active = true, focused = false))
        }
        val ui = armedAdapter(watch)
        assertNull(ui.snapshot())
        assertEquals(SendFaultKind.FOREIGN_WINDOW, ui.lastObservationFailure()!!.kind)
    }

    @Test
    fun `unknown empty and ambiguous foreground inventories refuse trusted input`() {
        val bound = SendWindowWatch.ForegroundWindowFacts(PKG, 3, active = true, focused = true)
        for (windows in listOf(
            emptyList(),
            listOf(bound.copy(packageName = null)),
            listOf(bound.copy(windowId = null)),
            listOf(bound.copy(windowId = 4)),
            listOf(bound, bound.copy(windowId = 4)),
        )) {
            val ui = armedAdapter(CountingWatch().apply { foreign = windows })
            assertNull(ui.snapshot())
            assertEquals(SendFaultKind.FOREIGN_WINDOW, ui.lastObservationFailure()!!.kind)
        }
    }

    // ---- block 1d: fault classification through the core ----

    private open class StubUi(world: SendSnapshotV2) : TrustedTextUiV2 {
        var current = world
        var snapshots = 0
        override fun snapshot(): SendSnapshotV2? {
            snapshots += 1
            return current
        }
        override fun inputIfUnchanged(before: SendSnapshotV2, text: String): Boolean {
            current = current.copy(revision = current.revision + 1, draft = text)
            return true
        }
        override fun sendIfUnchanged(before: SendSnapshotV2): Boolean {
            current = current.copy(revision = current.revision + 1)
            return true
        }
        override fun pause() {}
    }

    private val coreScope = SendScope("d", "a", VERSION, "w", "t")
    private val coreIntent = CommandIntent.SendText("t", "body")

    private fun baseWorld() = SendSnapshotV2(coreScope, "t", true, 1, "", emptyList())

    private fun runCore(ui: TrustedTextUiV2, scope: SendScope = coreScope, claim: Boolean = true): TextSendResult =
        TrustedTextSendV2(ui, object : DurableSendAttempt {
            override fun claim(request: CommandIntent.SendText, s: SendScope) = claim
        }, scope).execute(coreIntent)

    @Test
    fun `fault kinds classify timeout ambiguity draft tree window and authority branches`() {
        // timeout: nothing ever confirms
        assertEquals(SendFaultKind.POSTVERIFY_TIMEOUT, runCore(object : StubUi(baseWorld()) {}).fault)
        // ambiguity: two identical outgoing rows appear at once
        val ambiguous = object : StubUi(baseWorld()) {
            override fun sendIfUnchanged(before: SendSnapshotV2): Boolean {
                current = current.copy(
                    revision = current.revision + 1,
                    rows = listOf(
                        SendRowV2("r1", 1, true, "body", SendRowStateV2.RENDERED),
                        SendRowV2("r2", 2, true, "body", SendRowStateV2.RENDERED),
                    ),
                )
                return true
            }
        }
        assertEquals(SendFaultKind.AMBIGUOUS_EVIDENCE, runCore(ambiguous).fault)
        // draft not cleared
        val draftWorld = object : StubUi(baseWorld()) {
            override fun sendIfUnchanged(before: SendSnapshotV2): Boolean {
                current = current.copy(
                    revision = current.revision + 1, draft = "body",
                    rows = listOf(SendRowV2("r1", 1, true, "body", SendRowStateV2.RENDERED)),
                )
                return true
            }
        }
        assertEquals(SendFaultKind.DRAFT_NOT_CLEARED, runCore(draftWorld).fault)
        // observation vanishes post-send with adapter diagnostics: classified, UNKNOWN
        val treeBroken = object : StubUi(baseWorld()), TrustedTextUiV2Diagnostics {
            override fun snapshot(): SendSnapshotV2? {
                val snap = super.snapshot()
                return if (snapshots > 3) null else snap
            }
            override fun lastObservationFailure() = SendObservationFailure(
                SendFaultKind.TREE_BROKEN, "tracked rows changed")
        }
        val brokenResult = runCore(treeBroken)
        assertEquals(SendObservation.UNKNOWN, brokenResult.observation)
        assertEquals(SendFaultKind.TREE_BROKEN, brokenResult.fault)
        // window drift: scope changes after the send action (scope-equality gate)
        val drift = object : StubUi(baseWorld()) {
            override fun sendIfUnchanged(before: SendSnapshotV2): Boolean {
                current = current.copy(scope = coreScope.copy(windowGeneration = "other-window"),
                    revision = current.revision + 1)
                return true
            }
        }
        assertEquals(SendFaultKind.WINDOW_DRIFT, runCore(drift).fault)
        // authority lost mid-flight: snapshots die after the send action with diagnostics
        val lost = object : StubUi(baseWorld()), TrustedTextUiV2Diagnostics {
            override fun snapshot(): SendSnapshotV2? {
                val snap = super.snapshot()
                return if (snapshots > 3) null else snap
            }
            override fun inputIfUnchanged(before: SendSnapshotV2, text: String): Boolean {
                current = current.copy(revision = current.revision + 1, draft = text)
                return true
            }
            override fun sendIfUnchanged(before: SendSnapshotV2): Boolean {
                current = current.copy(revision = current.revision + 1)
                return true
            }
            override fun lastObservationFailure() = SendObservationFailure(
                SendFaultKind.AUTHORITY_LOST, "session stopped mid-flight")
        }
        val lostResult = runCore(lost)
        assertEquals(SendObservation.UNKNOWN, lostResult.observation)
        assertEquals(SendFaultKind.AUTHORITY_LOST, lostResult.fault)
        // local failure indicator
        val failedRow = object : StubUi(baseWorld()) {
            override fun sendIfUnchanged(before: SendSnapshotV2): Boolean {
                current = current.copy(revision = current.revision + 1,
                    rows = listOf(SendRowV2("r1", 1, true, "body", SendRowStateV2.LOCAL_FAILED)))
                return true
            }
        }
        val failedResult = runCore(failedRow)
        assertEquals(SendObservation.LOCAL_FAILED, failedResult.observation)
        assertEquals(SendFaultKind.LOCAL_FAILURE_INDICATOR, failedResult.fault)
        // claim refused stays NOT_ATTEMPTED with its own kind
        val noClaim = runCore(object : StubUi(baseWorld()) {}, claim = false)
        assertEquals(SendObservation.NOT_ATTEMPTED, noClaim.observation)
        assertEquals(SendFaultKind.NOT_ATTEMPTED_NO_AUTHORITY, noClaim.fault)
        // unsupported shape
        val unsupported = TrustedTextSendV2(object : StubUi(baseWorld()) {}, alwaysClaim(), coreScope)
            .execute(coreIntent.copy(atList = listOf("x")))
        assertEquals(SendObservation.NOT_ATTEMPTED, unsupported.observation)
        assertEquals(SendFaultKind.NOT_ATTEMPTED_UNSUPPORTED, unsupported.fault)
        // evidence unavailable after the claim (exception post-claim)
        val throwing = object : StubUi(baseWorld()) {
            override fun snapshot(): SendSnapshotV2? {
                super.snapshot()
                if (snapshots > 1) throw IllegalStateException("synthetic observation failure")
                return current
            }
        }
        val thrown = runCore(throwing)
        assertEquals(SendObservation.UNKNOWN, thrown.observation)
        assertEquals(SendFaultKind.EVIDENCE_UNAVAILABLE, thrown.fault)
        // legacy v1 result keeps fault == null (no weakening, no invented classification)
        assertNull(TrustedTextSend(object : TrustedTextUi {
            override fun snapshot(): SendSnapshot? = null
            override fun inputIfUnchanged(before: SendSnapshot, text: String) = false
            override fun sendIfUnchanged(before: SendSnapshot): String? = null
            override fun pause() {}
        }, object : DurableSendAttempt {
            override fun claim(request: CommandIntent.SendText, scope: SendScope) = false
        }, coreScope).execute(coreIntent).fault)
    }

    @Test
    fun `receipt reason carries the machine-readable fault class`() {
        val sender = object : TextSendEvidence {
            override fun execute(intent: CommandIntent.SendText) =
                TextSendResult(SendObservation.UNKNOWN, "stale evidence", SendFaultKind.POSTVERIFY_TIMEOUT)
        }
        val registry = cn.worktool.open.feature.executor.exec.ExecutorRegistry.of(SendTextExecutor(trustedSend = sender))
        val report = cn.worktool.open.feature.executor.runtime.CommandRunner(FakeUiDriver(),
            cn.worktool.open.feature.executor.fake.FakePauseGate())
            .execute(CommandIntent.SendText("t", "body"), registry)
        assertEquals(cn.worktool.open.feature.executor.runtime.ExecutionStatus.FAILED, report.status)
        assertEquals(cn.worktool.open.feature.executor.exec.ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
        assertTrue(report.errorReason!!.startsWith("send_fault=POSTVERIFY_TIMEOUT:"))
        // legacy sender without a class keeps its historical reason verbatim
        val legacy = object : TextSendEvidence {
            override fun execute(intent: CommandIntent.SendText) =
                TextSendResult(SendObservation.UNKNOWN, "legacy-reason")
        }
        val legacyReport = cn.worktool.open.feature.executor.runtime.CommandRunner(FakeUiDriver(),
            cn.worktool.open.feature.executor.fake.FakePauseGate())
            .execute(CommandIntent.SendText("t", "body"),
                cn.worktool.open.feature.executor.exec.ExecutorRegistry.of(SendTextExecutor(trustedSend = legacy)))
        assertEquals("legacy-reason", legacyReport.errorReason)
    }
}
