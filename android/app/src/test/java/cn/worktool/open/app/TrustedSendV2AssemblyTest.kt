/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.accessibility.rules.MatchSpec
import cn.worktool.open.core.accessibility.rules.SelectorDef
import cn.worktool.open.core.accessibility.tree.NodeRect
import cn.worktool.open.core.accessibility.tree.ScrollDirection
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.commands.CalibratedChatEvidenceProfile
import cn.worktool.open.feature.executor.commands.CalibratedChatEvidenceRegistry
import cn.worktool.open.feature.executor.commands.SendScope
import cn.worktool.open.feature.executor.runtime.UiDriver
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        override fun currentActiveRoot(): UiNode = root
        override fun currentRoot(): UiNode = root
        override fun click(node: UiNode) = true
        override fun inputText(node: UiNode, text: String) = true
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
            watchProvider = { AccessibilityForeignWindowWatch() },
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

    @Test
    fun `mount registers lifecycle listener at assembly and attaches when the service connects later`() {
        val watch = RecordingWatch("com.example.synth")
        val listeners = mutableListOf<(cn.worktool.open.core.accessibility.WorkToolAccessibilityService?) -> Unit>()
        val attached = mutableListOf<Pair<cn.worktool.open.core.accessibility.WorkToolAccessibilityService,
            cn.worktool.open.core.accessibility.event.AccessibilityEventSink>>()
        val addListener: (((cn.worktool.open.core.accessibility.WorkToolAccessibilityService?) -> Unit) -> Unit) =
            { listener -> listeners += listener }
        val registerSink: ((cn.worktool.open.core.accessibility.WorkToolAccessibilityService,
            cn.worktool.open.core.accessibility.event.AccessibilityEventSink) -> Unit) =
            { service, sink -> attached += service to sink }
        fun mountOnce() = AccessibilityForeignWindowWatchMount.mount(watch, addListener, registerSink)

        // assembly frame: NO service yet — a listener is registered (not a silent no-op),
        // nothing attaches, nothing throws.
        mountOnce()
        assertEquals(1, listeners.size)
        listeners.single().invoke(null)
        assertTrue(attached.isEmpty())

        // repeated mount of the same watch registers no second listener
        mountOnce()
        assertEquals(1, listeners.size)

        // the service connects LATER: the watch attaches and takes effect on events
        val serviceA = cn.worktool.open.core.accessibility.WorkToolAccessibilityService()
        listeners.single().invoke(serviceA)
        assertEquals(1, attached.size)
        assertEquals(serviceA, attached.single().first)
        val sink = attached.single().second
        sink.onAccessibilityEvent(windowEvent("com.other.foreign.app"))
        sink.onAccessibilityEvent(windowEvent("com.example.synth"))
        assertEquals(listOf("com.other.foreign.app", "com.example.synth"), watch.dispatched)

        // duplicate connect frames for the same instance never double-attach
        listeners.single().invoke(serviceA)
        assertEquals(1, attached.size)

        // disconnect destroys the registration; a NEW service instance remounts once
        listeners.single().invoke(null)
        val serviceB = cn.worktool.open.core.accessibility.WorkToolAccessibilityService()
        listeners.single().invoke(serviceB)
        assertEquals(2, attached.size)
        listeners.single().invoke(serviceB)
        assertEquals(2, attached.size)
        // the fresh mount also dispatches (late reconnect keeps the watch effective)
        attached.last().second.onAccessibilityEvent(windowEvent("com.other.foreign.app"))
        assertEquals(3, watch.dispatched.size)
    }
}
