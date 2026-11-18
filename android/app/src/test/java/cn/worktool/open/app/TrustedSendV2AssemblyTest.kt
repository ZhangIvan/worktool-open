/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.accessibility.WorkToolAccessibilityService
import cn.worktool.open.core.accessibility.rules.MatchSpec
import cn.worktool.open.core.accessibility.rules.SelectorDef
import cn.worktool.open.core.accessibility.tree.NodeRect
import cn.worktool.open.core.accessibility.tree.ScrollDirection
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.commands.AccessibilityTrustedTextUi
import cn.worktool.open.feature.executor.commands.CalibratedChatEvidenceProfile
import cn.worktool.open.feature.executor.commands.CalibratedChatEvidenceRegistry
import cn.worktool.open.feature.executor.commands.SendFaultKind
import cn.worktool.open.feature.executor.commands.SendScope
import cn.worktool.open.feature.executor.commands.SendWindowWatch
import cn.worktool.open.feature.executor.runtime.UiDriver
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1 block 1c — TrustedSend V2 生产装配面（三重门：用户裁决开关 + 校准 profile 注册表 +
 * 块 1a 身份证据链）。合成树/选择器；不宣称任何企微校准；203 关闭语义在开关关闭时
 * 逐字保持。
 */
class TrustedSendV2AssemblyTest {

    private companion object {
        const val PKG = "com.example.synth"
        const val VERSION = "5.0.13-assembly-synth"
        fun res(id: String) = "$PKG:id/$id"
    }

    private class Node(
        override val text: String? = null,
        override val viewIdResourceName: String? = null,
        override val className: String = "android.view.View",
        boundsRect: NodeRect = NodeRect(0, 0, 100, 100),
    ) : UiNode {
        override val packageName: String? = PKG
        override val windowId: Int? = 5
        val children = mutableListOf<Node>()
        override val contentDescription: String? = null
        override val isVisibleToUser: Boolean? = true
        override val isEnabled: Boolean? = true
        override val isClickable = true
        override val isScrollable = false
        override val isEditable = false
        override val childCount get() = children.size
        override val bounds = boundsRect
        override val parent: UiNode? = null
        override fun childAt(index: Int): UiNode? = children.getOrNull(index)
        override fun performAction(action: Int, textArgument: String?): Boolean = true
    }

    private class StubDriver(private val root: Node) : UiDriver {
        var rootReads = 0
        override fun currentActiveRoot(): UiNode { rootReads++; return root }
        override fun currentRoot(): UiNode { rootReads++; return root }
        override fun click(node: UiNode) = true
        var inputs = 0
        override fun inputText(node: UiNode, text: String): Boolean { inputs++; return true }
        override fun scroll(node: UiNode, direction: ScrollDirection) = true
        override fun goBack() = true
        override fun sleep(ms: Long) {}
        override fun nowMillis(): Long = 0L
    }

    private fun sel(id: String, resId: String) = SelectorDef(id, MatchSpec(resourceId = resId))

    /** Registers under a per-test version key (the registry is process-global in JVM tests). */
    private fun registerSyntheticProfile(version: String = VERSION): CalibratedChatEvidenceProfile {
        val profile = CalibratedChatEvidenceProfile(
            appVersion = version,
            chatTitle = sel("title", res("title")),
            messageList = sel("list", res("list")),
            messageRow = sel("row", res("row")),
            rowTextNode = sel("rowtext", res("text")),
            outgoingMarker = sel("out", res("out_marker")),
            failureIndicator = sel("fail", res("fail")),
            chatInput = sel("input", res("input")),
            sendButton = sel("send", res("send")),
            evidenceRef = "synthetic-assembly-only",
        )
        CalibratedChatEvidenceRegistry.register(profile)
        return profile
    }

    private fun boundTree(title: String = "synthetic-room"): Node {
        val root = Node(className = "android.view.ViewGroup", boundsRect = NodeRect(0, 0, 1080, 2400))
        root.children += Node(viewIdResourceName = res("title"), className = "android.widget.TextView", text = title)
        root.children += Node(viewIdResourceName = res("list"), className = "android.view.ViewGroup")
        root.children += Node(viewIdResourceName = res("input"), className = "android.widget.EditText")
        root.children += Node(viewIdResourceName = res("send"), className = "android.widget.TextView")
        return root
    }

    private fun template(targetRoom: String) = SendScope(
        device = "device-1", account = "device-1", appVersion = VERSION,
        windowGeneration = "", targetId = targetRoom,
    )

    @After
    fun tearDown() {
        TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication = false
    }

    @Test
    fun `switch off keeps 203 blocked exactly as today`() {
        registerSyntheticProfile()
        TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication = false
        var blocked: TrustedSendV2BlockedReason? = null
        val assembly = TrustedSendV2Assembly(StubDriver(boundTree()), windowWatch = null, targetPackage = PKG)
        assertNull(assembly.assemble(template("synthetic-room"), "synthetic-room", VERSION) { blocked = it })
        assertEquals(TrustedSendV2BlockedReason.NOT_ADJUDICATED, blocked)
        // the session-level helper is the SessionRuntime seam: null when off, no side effects
        assertNull(trustedSendV2SessionConfiguration(
            driverProvider = { StubDriver(boundTree()) },
            scopeFor = { room, version -> template(room).copy(appVersion = version) },
            installedTargetVersion = { VERSION },
            watchProvider = { error("disabled switch must not create a watch") },
        ))
    }

    @Test
    fun `switch on still refuses without a calibrated profile`() {
        var blocked: TrustedSendV2BlockedReason? = null
        TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication = true
        // no profile registered for this version key (registry is process-global in JVM tests)
        val absentVersion = "$VERSION-absent"
        val assembly = TrustedSendV2Assembly(StubDriver(boundTree()), windowWatch = null, targetPackage = PKG)
        assertNull(assembly.assemble(template("synthetic-room").copy(appVersion = absentVersion),
            "synthetic-room", absentVersion, TrustedSendEvidenceRequirement.WINDOW_AND_DISPLAY_TITLE) { blocked = it })
        assertEquals(TrustedSendV2BlockedReason.NO_CALIBRATED_PROFILE, blocked)
    }

    @Test
    fun `offline observation refuses a different display title`() {
        registerSyntheticProfile()
        TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication = true
        var blocked: TrustedSendV2BlockedReason? = null
        // tree shows a DIFFERENT room title: evidence chain cannot bind the target
        val assembly = TrustedSendV2Assembly(StubDriver(boundTree(title = "another-room")), windowWatch = null, targetPackage = PKG)
        assertNull(assembly.assemble(template("synthetic-room"), "synthetic-room", VERSION, TrustedSendEvidenceRequirement.WINDOW_AND_DISPLAY_TITLE) { blocked = it })
        assertEquals(TrustedSendV2BlockedReason.TITLE_WINDOW_EVIDENCE_UNBOUND, blocked)
    }

    @Test
    fun `offline observation provisions a structural window and title adapter`() {
        val profile = registerSyntheticProfile()
        TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication = true
        var blocked: TrustedSendV2BlockedReason? = null
        val assembly = TrustedSendV2Assembly(StubDriver(boundTree()), windowWatch = null, targetPackage = PKG)
        val provision = assembly.assemble(template("synthetic-room"), "synthetic-room", VERSION, TrustedSendEvidenceRequirement.WINDOW_AND_DISPLAY_TITLE) { blocked = it }
        assertNull(blocked)
        assertNotNull(provision)
        assertEquals("$PKG#5", provision!!.scope.windowGeneration)
        assertTrue(provision.scope.valid())
        assertEquals(profile.evidenceRef, provision.profileEvidenceRef)
        // the provisioned adapter can produce a trusted snapshot over the synthetic tree
        val snapshot = provision.ui.snapshot()
        assertNotNull(snapshot)
        assertEquals("synthetic-room", snapshot!!.exactTarget)
        assertEquals("$PKG#5", snapshot.scope.windowGeneration)
        // watch-armed snapshot fails closed in JVM (no accessibility service): honest refusal
        val armed = TrustedSendV2Assembly(StubDriver(boundTree()), windowWatch = AccessibilityForeignWindowWatch(), targetPackage = PKG)
        val armedProvision = armed.assemble(template("synthetic-room"), "synthetic-room", VERSION, TrustedSendEvidenceRequirement.WINDOW_AND_DISPLAY_TITLE) { }
        assertNotNull(armedProvision)
        assertNull(armedProvision!!.ui.snapshot()) // fail-closed: watch unobservable off-device
    }

    @Test fun configuredIdentityAndMatchingTitleNeverBecomeRuntimeIdentityEvidence() {
        registerSyntheticProfile()
        TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication = true
        // Deliberately identical display titles across distinct administrative identities.
        // Neither a stable-looking configured ID nor a prior window token is observation.
        val scopes = listOf(
            template("synthetic-room"),
            template("synthetic-room").copy(account = "other-account"),
            template("synthetic-room").copy(targetId = "stable-looking-conversation-id"),
            template("synthetic-room").copy(windowGeneration = "$PKG#5"),
        )
        for (scope in scopes) {
            var reads = 0
            val driver = object : UiDriver {
                override fun currentActiveRoot(): UiNode { reads++; return boundTree() }
                override fun currentRoot(): UiNode = error("no fallback root permitted")
                override fun click(node: UiNode): Boolean = error("no click permitted")
                override fun inputText(node: UiNode, text: String): Boolean = error("no input permitted")
                override fun scroll(node: UiNode, direction: ScrollDirection): Boolean = error("no navigation permitted")
                override fun goBack(): Boolean = error("no navigation permitted")
                override fun sleep(ms: Long) = error("no polling permitted")
                override fun nowMillis(): Long = 0L
            }
            val reasons = mutableListOf<TrustedSendV2BlockedReason>()
            val assembly = TrustedSendV2Assembly(driver, windowWatch = null, targetPackage = PKG)
            assertNull(assembly.assemble(scope, "synthetic-room", VERSION) { reasons += it })
            assertEquals(listOf(TrustedSendV2BlockedReason.ACCOUNT_AND_TARGET_EVIDENCE_UNAVAILABLE), reasons)
            assertEquals(0, reads)
        }
    }

    @Test fun explicitStrictRequirementNeverFallsBackToStructuralProfile() {
        registerSyntheticProfile()
        TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication = true
        val driver = StubDriver(boundTree())
        val assembly = TrustedSendV2Assembly(driver, windowWatch = null, targetPackage = PKG)
        var reason: TrustedSendV2BlockedReason? = null
        assertNull(assembly.assemble(template("synthetic-room"), "synthetic-room", VERSION,
            TrustedSendEvidenceRequirement.ACCOUNT_AND_CONVERSATION) { reason = it })
        assertEquals(TrustedSendV2BlockedReason.ACCOUNT_AND_TARGET_EVIDENCE_UNAVAILABLE, reason)
        assertEquals(0, driver.inputs)
        assertEquals(0, driver.rootReads)
        // This control proves a structural profile exists, not that it is trusted identity.
        assertNotNull(assembly.assemble(template("synthetic-room"), "synthetic-room", VERSION,
            TrustedSendEvidenceRequirement.WINDOW_AND_DISPLAY_TITLE))
    }

    // ---- W6 LOW-1: window-watch mount survives a service that connects AFTER assembly ----

    /** Observes the event facet without touching the (unavailable off-device) counter accessor. */
    private class RecordingWatch(targetPackage: String) : AccessibilityForeignWindowWatch(targetPackage) {
        val dispatched = mutableListOf<String?>()
        override fun onEvent(event: cn.worktool.open.core.accessibility.event.AccessibilityEventSnapshot) {
            dispatched += event.packageName
            super.onEvent(event)
        }
    }

    private fun windowEvent(packageName: String?) = cn.worktool.open.core.accessibility.event.AccessibilityEventSnapshot(
        eventType = 0x00000020, // TYPE_WINDOW_STATE_CHANGED
        packageName = packageName, className = null, texts = emptyList(), eventTimeMillis = 1L, windowId = 1,
    )

    @Test
    fun unknownPackageStillCountsAsWindowIntrusion() {
        val watch = AccessibilityForeignWindowWatch(PKG)
        watch.onEvent(windowEvent(PKG))
        assertEquals(0L, watch.observedIntrusions)
        watch.onEvent(windowEvent(null))
        assertEquals(1L, watch.observedIntrusions)
        watch.onEvent(windowEvent("other-package"))
        assertEquals(2L, watch.observedIntrusions)
    }

    private val foreground = listOf(SendWindowWatch.ForegroundWindowFacts(PKG, 5, active = true, focused = true))

    @Test fun lateConnectionReplacementAndStopOwnExactlyOneCurrentListenerAndSink() {
        val watch = RecordingWatch(PKG)
        val connections = SendWatchTestConnections()
        val binding = connections.createBinding(watch)
        binding.start()
        binding.start()
        val callback = connections.listeners.single()
        assertEquals(1, connections.listenerAdds)
        assertNull(watch.foreignIntrusionCount())
        assertNull(watch.foregroundWindows())

        val first = WorkToolAccessibilityService()
        val second = WorkToolAccessibilityService()
        connections.connection(first)
        connections.connection(first)
        assertEquals(1, connections.sinkAdds)
        val oldSink = connections.sinks.single().second
        oldSink.onAccessibilityEvent(windowEvent("com.other.foreign.app"))
        assertEquals(1L, watch.foreignIntrusionCount())

        connections.connection(second) // No intermediate null frame is required.
        assertSame(second, connections.sinks.single().first)
        assertEquals(1, connections.sinkRemoves)
        assertEquals(2L, watch.foreignIntrusionCount())
        callback(first)
        oldSink.onAccessibilityEvent(windowEvent("late.other.app"))
        assertEquals(2L, watch.foreignIntrusionCount())
        assertEquals(listOf("com.other.foreign.app"), watch.dispatched)

        val newSink = connections.sinks.single().second
        newSink.onAccessibilityEvent(windowEvent("current.other.app"))
        assertEquals(3L, watch.foreignIntrusionCount())
        binding.close()
        binding.close()
        callback(second)
        newSink.onAccessibilityEvent(windowEvent("late.again.app"))
        binding.start()
        assertEquals(1, connections.listenerRemoves)
        assertEquals(2, connections.sinkRemoves)
        assertTrue(connections.listeners.isEmpty() && connections.sinks.isEmpty())
        assertNull(watch.foreignIntrusionCount())
        assertNull(watch.foregroundWindows())
        assertEquals(listOf("com.other.foreign.app", "current.other.app"), watch.dispatched)
    }

    @Test fun failedPartialRegistrationNeverPublishesHealthyZeroAndWaitsForNewConnection() {
        val first = WorkToolAccessibilityService()
        val second = WorkToolAccessibilityService()
        val connections = SendWatchTestConnections(first)
        val watch = AccessibilityForeignWindowWatch(PKG, readForeground = { foreground })
        connections.onSinkAdded = { if (it === first) error("synthetic registration failure") }
        val binding = connections.createBinding(watch)
        try {
            binding.start()
            assertNull(watch.foreignIntrusionCount())
            assertNull(watch.foregroundWindows())
            assertTrue(connections.sinks.isEmpty())
            assertEquals(1, connections.sinkRemoves)
            connections.connection(first)
            assertEquals(1, connections.sinkAdds)
            connections.connection(second)
            assertEquals(0L, watch.foreignIntrusionCount())
            assertEquals(foreground, watch.foregroundWindows())
            assertSame(second, connections.sinks.single().first)
        } finally {
            binding.close()
        }
    }

    @Test fun stopAndReplacementDuringRegisterRollbackOnlyTheStaleAttachment() {
        for (closeDuringAttach in listOf(true, false)) {
            val first = WorkToolAccessibilityService()
            val second = WorkToolAccessibilityService()
            val connections = SendWatchTestConnections(first)
            val watch = AccessibilityForeignWindowWatch(PKG, readForeground = { foreground })
            val binding = connections.createBinding(watch)
            connections.onSinkAdded = {
                if (it === first) {
                    if (closeDuringAttach) binding.close() else connections.connection(second)
                }
            }
            binding.start()
            assertEquals(1, connections.sinkRemoves)
            if (closeDuringAttach) {
                assertNull(watch.foreignIntrusionCount())
                assertTrue(connections.sinks.isEmpty())
                assertEquals(1, connections.listenerRemoves)
            } else {
                assertSame(second, connections.sinks.single().first)
                assertEquals(foreground, watch.foregroundWindows())
                assertEquals(0L, watch.foreignIntrusionCount())
            }
            binding.close()
            assertTrue(connections.sinks.isEmpty() && connections.listeners.isEmpty())
            assertEquals(1, connections.listenerRemoves)
        }
    }

    @Test fun listenerFailureAfterSynchronousAttachCleansListenerAndSink() {
        val service = WorkToolAccessibilityService()
        val connections = SendWatchTestConnections(service)
        val watch = AccessibilityForeignWindowWatch(PKG, readForeground = { foreground })
        val binding = connections.createBinding(watch)
        connections.onListenerAdded = { error("synthetic listener registration failure") }
        assertThrows(IllegalStateException::class.java) { binding.start() }
        assertEquals(1, connections.sinkAdds)
        assertEquals(1, connections.sinkRemoves)
        assertEquals(1, connections.listenerRemoves)
        assertTrue(connections.listeners.isEmpty() && connections.sinks.isEmpty())
        assertNull(watch.foreignIntrusionCount())
        assertNull(watch.foregroundWindows())
        binding.start()
        binding.close()
        assertEquals(1, connections.listenerAdds)
        assertEquals(1, connections.listenerRemoves)
    }

    @Test fun foregroundReadFailsClosedOnReplacementOrPlatformError() {
        for (replace in listOf(true, false)) {
            val first = WorkToolAccessibilityService()
            val second = WorkToolAccessibilityService()
            val connections = SendWatchTestConnections(first)
            var disrupt = false
            val watch = AccessibilityForeignWindowWatch(PKG, readForeground = {
                if (disrupt) {
                    disrupt = false
                    if (replace) connections.connection(second)
                    else error("synthetic foreground read failure")
                }
                foreground
            })
            val binding = connections.createBinding(watch)
            try {
                binding.start()
                assertEquals(foreground, watch.foregroundWindows())
                disrupt = true
                assertNull(watch.foregroundWindows())
                assertEquals(foreground, watch.foregroundWindows())
                assertEquals(if (replace) 1L else 0L, watch.foreignIntrusionCount())
            } finally {
                binding.close()
            }
        }
    }

    @Test fun actionGateRefusesReplacementBetweenCounterAndIdenticalForegroundFacts() {
        val first = WorkToolAccessibilityService()
        val second = WorkToolAccessibilityService()
        val connections = SendWatchTestConnections(first)
        val watch = AccessibilityForeignWindowWatch(PKG, readForeground = { foreground })
        val binding = connections.createBinding(watch)
        binding.start()
        try {
            var replaceAfterCounter = false
            val switching = object : SendWindowWatch by watch {
                override fun foreignIntrusionCount(): Long? {
                    val count = watch.foreignIntrusionCount()
                    if (replaceAfterCounter) {
                        replaceAfterCounter = false
                        connections.connection(second)
                    }
                    return count
                }
            }
            val driver = StubDriver(boundTree())
            val ui = AccessibilityTrustedTextUi(driver, registerSyntheticProfile(),
                template("synthetic-room").copy(windowGeneration = "$PKG#5"), windowWatch = switching)
            val before = checkNotNull(ui.snapshot())
            replaceAfterCounter = true
            assertFalse(ui.inputIfUnchanged(before, "synthetic text"))
            assertEquals(0, driver.inputs)
            assertSame(second, connections.sinks.single().first)
            assertEquals(foreground, watch.foregroundWindows())
            assertEquals(SendFaultKind.FOREIGN_WINDOW, ui.lastObservationFailure()?.kind)
        } finally {
            binding.close()
        }
    }
}
