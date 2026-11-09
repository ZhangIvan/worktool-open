package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.CorpDrawerFixture
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.*
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.core.accessibility.rules.*
import org.junit.Assert.*
import org.junit.Test

/** Synthetic layout contracts, NOT evidence of any supported WeCom version. */
class CorpListScopeTest {
    private fun item(name: String) = fakeNode(text = name, resId = "com.tencent.wework:id/corp_list_item_name")
    private fun list(vararg names: String) = fakeNode(cls = "androidx.recyclerview.widget.RecyclerView") {
        names.forEach { add(item(it)) }
    }
    private fun region(vararg lists: FakeExecutorNode) = fakeNode(cls = VIEW_GROUP) {
        add(fakeNode(text = "我的企业")); lists.forEach { add(it) }
    }
    private fun run(root: FakeExecutorNode?, expected: List<String>?, rules: WeworkScreenRules = WeworkScreenRules(), transform: ((UiNode) -> UiNode?)? = null, afterSleep: (() -> Unit)? = null) {
        val home = HomeFixture(conversations = listOf("Synthetic nickname"))
        val drawer = CorpDrawerFixture(emptyList(), "Synthetic")
        home.screen.root.add(drawer.drawerEntry!!)
        // A matching label on the old page must not make a no-op click successful.
        home.screen.root.add(item("Synthetic nickname"))
        val driver = FakeUiDriver().apply {
            show(home.screen)
            if (root != null) onClick(home.screen, drawer.drawerEntry!!) { push(FakeScreen("synthetic", root)) }
        }
        val sink = RecordingStructuredSink()
        val observedDriver = object : UiDriver by driver {
            override fun sleep(ms: Long) { driver.sleep(ms); afterSleep?.invoke() }
            override fun awaitNode(timeoutMs: Long, pollIntervalMs: Long, what: String,
                condition: (UiNode) -> UiNode?): UiNode? =
                super<UiDriver>.awaitNode(timeoutMs, pollIntervalMs, what, condition)
            override fun currentRoot(): UiNode? {
                val current = driver.currentRoot() ?: return null
                return if (driver.current?.name == "synthetic" && transform != null) transform(current) else current
            }
        }
        val report = CommandRunner(observedDriver, FakePauseGate()).execute(CommandIntent.GetCorpList(),
            ExecutorRegistry.of(GetCorpListExecutor(sink, rules = rules, timeouts = StepTimeouts(20, 5))))
        if (expected == null) {
            assertEquals(ExecutionStatus.FAILED, report.status)
            assertTrue(sink.results.isEmpty())
        } else {
            assertEquals(ExecutionStatus.SUCCEEDED, report.status)
            assertEquals(kotlinx.serialization.json.JsonArray(expected.map { kotlinx.serialization.json.JsonPrimitive(it) }), sink.results.single().second["corpList"])
        }
    }
    @Test fun clickAcceptedWithoutNavigation() = run(null, null)
    @Test fun missingContainerIsNotEmpty() = run(fakeNode(cls = VIEW_GROUP) { add(region(item("Synthetic wrong label"))) }, null)
    @Test fun twoContainersAreAmbiguous() = run(fakeNode(cls = VIEW_GROUP) { add(region(list("A"), list("B"))) }, null)
    @Test fun emptyEstablishedContainer() = run(fakeNode(cls = VIEW_GROUP) { add(region(list())) }, emptyList())
    @Test fun outsideLabelsAreExcluded() = run(fakeNode(cls = VIEW_GROUP) { add(item("Outside")); add(region(list("A", "B"))) }, listOf("A", "B"))
    @Test fun missingTitleIsRejected() = run(fakeNode(cls = VIEW_GROUP) { add(list("A")) }, null)
    @Test fun rootWideRegionIsRejected() = run(region(list("A")), null)
    @Test fun duplicateTitlesAreRejected() = run(fakeNode(cls = VIEW_GROUP) { add(region(list("A"))); add(region(list("B"))) }, null)
    @Test fun loadingIsNotEmpty() = run(fakeNode(cls = VIEW_GROUP) { add(region(list()).apply { add(fakeNode(cls = "android.widget.ProgressBar")) }) }, null)
    @Test fun failureTextIsNotEmpty() = run(fakeNode(cls = VIEW_GROUP) { add(region(list()).apply { add(fakeNode(text = "Synthetic query failed")) }) }, null)
    @Test fun unknownListContentIsNotEmpty() = run(fakeNode(cls = VIEW_GROUP) { add(region(list().apply { add(fakeNode(text = "Unknown row")) })) }, null)

    @Test fun actualMissingRootAfterNavigation() = run(fakeNode(), null, transform = { null })
    @Test fun titleHeaderAndSidePanelAreRejected() = run(fakeNode(cls = VIEW_GROUP) {
        add(fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(cls = VIEW_GROUP) { add(fakeNode(text = "我的企业")) })
            add(fakeNode(cls = VIEW_GROUP) { add(list("Unrelated contacts")) })
        })
    }, null)
    @Test fun nestedSidePanelIsRejected() = run(fakeNode(cls = VIEW_GROUP) {
        add(region(fakeNode(cls = VIEW_GROUP) { add(list("Unrelated contacts")) }))
    }, null)
    @Test fun additionalSectionTextIsRejected() = run(fakeNode(cls = VIEW_GROUP) {
        add(region(list("A")).apply { add(fakeNode(text = "Unrelated contacts")) })
    }, null)
    @Test fun nestedSecondListIsRejected() = run(fakeNode(cls = VIEW_GROUP) {
        add(region(list("A").apply { add(list("B")) }))
    }, null)
    @Test fun genericScrollableIsNotACalibratedFallback() = run(fakeNode(cls = VIEW_GROUP) {
        add(region(fakeNode(cls = VIEW_GROUP, scrollable = true) { add(item("A")) }))
    }, null)
    @Test fun legacyFrameworkListViewIsASyntheticContractOnly() = run(fakeNode(cls = VIEW_GROUP) {
        add(region(fakeNode(cls = "android.widget.ListView") { add(item("A")) }))
    }, listOf("A"))
    @Test fun oldSupportRecyclerIsASyntheticContractOnly() = run(fakeNode(cls = VIEW_GROUP) {
        add(region(fakeNode(cls = "android.support.v7.widget.RecyclerView") { add(item("A")) }))
    }, listOf("A"))
    private fun visibility(root: UiNode, hidden: UiNode): UiNode = object : UiNode by root {
        override val isVisibleToUser: Boolean? get() = if (root === hidden) false else null
        override fun childAt(index: Int): UiNode? = root.childAt(index)?.let { visibility(it, hidden) }
    }
    @Test fun hiddenSectionIsRejected() {
        val section = region(list("A")); val root = fakeNode(cls = VIEW_GROUP) { add(section) }
        run(root, null, transform = { visibility(it, section) })
    }
    @Test fun hiddenItemIsExcludedAndNullVisibilityRemainsCompatible() {
        val hidden = item("Hidden"); val container = list("A").apply { add(hidden) }
        run(fakeNode(cls = VIEW_GROUP) { add(region(container)) }, listOf("A"), transform = { visibility(it, hidden) })
    }
    @Test fun siblingSelectorCannotEscapeContainer() {
        val rules = WeworkScreenRules(RuleConfig(1, listOf(SelectorDef(WeworkSelectorIds.CORP_LIST_ITEM,
            MatchSpec(className = "androidx.recyclerview.widget.RecyclerView"),
            listOf(ChainStep(ChainRelation.SIBLING, match = MatchSpec(text = "我的企业")))))))
        run(fakeNode(cls = VIEW_GROUP) { add(region(list("A"))) }, null, rules)
    }
    @Test fun childSelectorStillWorksInsideContainer() {
        val rules = WeworkScreenRules(RuleConfig(1, listOf(SelectorDef(WeworkSelectorIds.CORP_LIST_ITEM,
            MatchSpec(className = "androidx.recyclerview.widget.RecyclerView"),
            listOf(ChainStep(ChainRelation.CHILD, index = 0))))))
        run(fakeNode(cls = VIEW_GROUP) { add(region(list("A"))) }, listOf("A"), rules)
    }
    @Test fun unreadableChildIsNotEmpty() = run(fakeNode(cls = VIEW_GROUP) { add(region(list())) }, null,
        transform = { root -> object : UiNode by root { override fun childAt(index: Int): UiNode? = null } })

    @Test fun descriptionOnlyFailureIsNotEmpty() = run(fakeNode(cls = VIEW_GROUP) {
        add(region(list()).apply { add(fakeNode(contentDesc = "Synthetic query failed")) })
    }, null)
    @Test fun descriptionOnlyFailureWithNamesIsRejected() = run(fakeNode(cls = VIEW_GROUP) {
        add(region(list("A")).apply { add(fakeNode(contentDesc = "Synthetic query failed")) })
    }, null)
    @Test fun mixedUnknownTextInListIsRejected() = run(fakeNode(cls = VIEW_GROUP) {
        add(region(list("A").apply { add(fakeNode(text = "Synthetic error")) }))
    }, null)
    @Test fun mixedUnknownDescriptionInListIsRejected() = run(fakeNode(cls = VIEW_GROUP) {
        add(region(list("A").apply { add(fakeNode(contentDesc = "Synthetic error")) }))
    }, null)

    @Test fun matchingButBlankRowIsNotEmpty() = run(fakeNode(cls = VIEW_GROUP) {
        add(region(list("   ")))
    }, null)
    @Test fun emptyStructureWaitsTheWholeBoundedWindow() {
        var polls = 0
        run(fakeNode(cls = VIEW_GROUP) { add(region(list())) }, emptyList(), afterSleep = { polls++ })
        assertEquals(4, polls)
    }
    @Test fun transientLoadingCanBecomeAValidObservedList() {
        val container = list()
        val progress = fakeNode(cls = "android.widget.ProgressBar")
        val section = region(container).apply { add(progress) }
        var loaded = false
        run(fakeNode(cls = VIEW_GROUP) { add(section) }, listOf("A"), afterSleep = {
            if (!loaded) { progress.detachFromParent(); container.add(item("A")); loaded = true }
        })
        assertTrue(loaded)
    }
}
