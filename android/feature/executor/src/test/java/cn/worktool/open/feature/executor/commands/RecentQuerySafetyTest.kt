package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.core.accessibility.rules.*
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.*
import org.junit.Assert.*
import org.junit.Test

class RecentQuerySafetyTest {
    private fun home(custom: Boolean = false) = fakeNode(cls = VIEW_GROUP) {
        add(fakeNode(text = "消息", resId = "com.tencent.wework:id/o6j"))
        // G5 校准 2026-11-12：Tab 定位以底栏容器 ibe 限定（顶栏 o6j「消息」与 Tab 同文）。
        add(fakeNode(cls = "android.widget.LinearLayout", resId = "com.tencent.wework:id/ibe") {
            add(fakeNode(text = "消息", resId = "com.tencent.wework:id/ibi"))
            add(fakeNode(text = "通讯录"))
        })
        add(fakeNode(cls = "androidx.recyclerview.widget.RecyclerView", resId = if (custom) "synthetic:list" else "com.tencent.wework:id/db5") {
            add(fakeNode(text = "synthetic-a", resId = if (custom) "synthetic:item" else "com.tencent.wework:id/n45"))
        })
        add(fakeNode(text = "outside", resId = "synthetic:outside"))
    }
    private class Wrapped(val raw: UiNode, val hide: String? = null, val missing: Boolean = false) : UiNode by raw {
        override val isVisibleToUser get() = raw.viewIdResourceName != hide
        override fun childAt(index: Int): UiNode? = if (missing && index == 0) null else raw.childAt(index)?.let { Wrapped(it, hide, missing) }
    }
    private fun run(root: UiNode, rules: WeworkScreenRules = WeworkScreenRules(), mode: String = "plain"): Pair<ExecutionStatus, RecordingStructuredSink> {
        val fake = FakeUiDriver()
        val timing = object : UiDriver by fake { override fun currentRoot() = root }
        var reads = 0
        val observed = object : UiDriver by timing, QueryWindowDriverFactory {
            override fun openQueryWindowDriver() = QueryWindowGuard(timing, {
                reads++
                // Models the adapter's rejected observation contract, not a reimplementation of Android window APIs.
                if (mode in listOf("null", "foreign", "unfocused") || (mode == "lost" && reads > 4)) null
                else QueryWindowObservation(root, if (mode == "changed" && reads > 4) 2 else 1)
            }, { false })
        }
        val sink = RecordingStructuredSink()
        val report = CommandRunner(if (mode == "plain") timing else observed, FakePauseGate()).execute(
            CommandIntent.GetRecentList(), ExecutorRegistry.defaultFullBatch(testBindings(structured = sink), rules))
        if (mode != "plain") assertTrue("505 must request its own guarded observation", reads > 0)
        return report.status to sink
    }
    private fun refuses(root: UiNode, rules: WeworkScreenRules = WeworkScreenRules(), mode: String = "plain") {
        val (status, sink) = run(root, rules, mode)
        assertEquals(ExecutionStatus.FAILED, status); assertTrue(sink.results.isEmpty())
    }
    @Test fun injectedRegistryRulesReach505() {
        val rules = WeworkScreenRules(RuleConfig(1, listOf(
            SelectorDef("wework.conversation.list_container", MatchSpec(resourceId="synthetic:list")),
            SelectorDef(WeworkSelectorIds.CONVERSATION_ITEM_NAME, MatchSpec(resourceId="synthetic:item")))))
        val (status, sink) = run(home(true), rules)
        assertEquals(ExecutionStatus.SUCCEEDED, status)
        assertEquals("[\"synthetic-a\"]", sink.results.single().second["messageList"].toString())
    }
    @Test fun missingConfiguredContainerRefuses() = refuses(home(), WeworkScreenRules(RuleConfig(1, listOf(
        SelectorDef("wework.conversation.list_container", MatchSpec(resourceId="synthetic:missing"))))))
    @Test fun hiddenListRefuses() = refuses(Wrapped(home(), "com.tencent.wework:id/db5"))
    @Test fun hiddenTitleRefuses() = refuses(Wrapped(home(), "com.tencent.wework:id/o6j"))
    @Test fun hiddenNamesRefuse() = refuses(Wrapped(home(), "com.tencent.wework:id/n45"))
    @Test fun missingChildRefuses() = refuses(Wrapped(home(), missing=true))
    @Test fun excessiveDepthRefuses() {
        val root = home(); var node = root
        repeat(66) { val next = fakeNode(cls=VIEW_GROUP); node.add(next); node=next }
        refuses(root)
    }
    @Test fun excessiveNodesRefuse() { val root=home(); repeat(4100) { root.add(fakeNode()) }; refuses(root) }
    @Test fun siblingCannotEscapeList() = refuses(home(), WeworkScreenRules(RuleConfig(1, listOf(
        SelectorDef(WeworkSelectorIds.CONVERSATION_ITEM_NAME, MatchSpec(resourceId="com.tencent.wework:id/db5"),
            listOf(ChainStep(ChainRelation.SIBLING, offset=1)))))))
    @Test fun containerSelfIsNotAConversation() = refuses(home(), WeworkScreenRules(RuleConfig(1, listOf(
        SelectorDef(WeworkSelectorIds.CONVERSATION_ITEM_NAME, MatchSpec(resourceId="com.tencent.wework:id/db5"))))))
    @Test fun guarded505Positive() { val (status,sink)=run(home(),mode="guarded"); assertEquals(ExecutionStatus.SUCCEEDED,status); assertEquals(1,sink.results.size) }
    @Test fun noActiveWindowRefuses() = refuses(home(),mode="null")
    @Test fun foreignWindowObservationRefuses() = refuses(home(),mode="foreign")
    @Test fun unfocusedWindowObservationRefuses() = refuses(home(),mode="unfocused")
    @Test fun lostWindowDuringReadRefuses() = refuses(home(),mode="lost")
    @Test fun changedWindowDuringReadRefuses() = refuses(home(),mode="changed")
    @Test fun guardedNodeExceptionDoesNotExposePlatformDetails() {
        val raw = home()
        val root = object : UiNode by raw {
            override fun childAt(index: Int): UiNode? = throw IllegalStateException("PRIVATE-PLATFORM-SENTINEL")
        }
        val timing = FakeUiDriver()
        val driver = object : UiDriver by timing, QueryWindowDriverFactory {
            override fun openQueryWindowDriver() = QueryWindowGuard(timing,
                { QueryWindowObservation(root, 1) }, { false })
        }
        val sink = RecordingStructuredSink()
        val report = CommandRunner(driver, FakePauseGate()).execute(CommandIntent.GetRecentList(),
            ExecutorRegistry.defaultFullBatch(testBindings(structured=sink)))
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.STEP_ERROR, report.errorCode)
        assertFalse(report.errorReason.orEmpty().contains("PRIVATE-PLATFORM-SENTINEL"))
        assertTrue(sink.results.isEmpty())
    }
    @Test fun immediateResultIsNotRetractedAfterPostStepWindowLoss() {
        val root = home()
        val timing = FakeUiDriver()
        var trusted = true
        val driver = object : UiDriver by timing, QueryWindowDriverFactory {
            override fun openQueryWindowDriver() = QueryWindowGuard(timing,
                { if (trusted) QueryWindowObservation(root, 1) else null }, { false })
        }
        val recorded = RecordingStructuredSink()
        val sink = cn.worktool.open.feature.executor.ports.StructuredResultSink { type, body ->
            recorded.onStructuredResult(type, body)
            trusted = false
        }
        val report = CommandRunner(driver, FakePauseGate()).execute(CommandIntent.GetRecentList(),
            ExecutorRegistry.of(GetRecentListExecutor(sink)))
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.STEP_ERROR, report.errorCode)
        assertEquals("[\"synthetic-a\"]", recorded.results.single().second["messageList"].toString())
    }
}
