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
    private fun item(name: String) = fakeNode(text = name, resId = "com.tencent.wework:id/ick")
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

    // ---- 5.0.13(84802) 实测抽屉结构（2026-11-24 真机校准）：容器 d88 > 行 > 企业名 ick ----
    // 合成树按 local-private/evidence/2026-11-24 抽屉 dump 形态建模；仍非任何版本的验收证据。
    private fun corpRow(name: String, extra: FakeExecutorNode? = null) = fakeNode(cls = "android.widget.LinearLayout") {
        add(fakeNode(text = name, resId = "com.tencent.wework:id/ick", cls = TEXT_VIEW))
        add(fakeNode(cls = "android.widget.ImageView"))
        extra?.let { add(it) }
    }
    private fun calibrated(vararg rows: FakeExecutorNode) = fakeNode(cls = VIEW_GROUP) {
        add(fakeNode(text = "哒哒哒", cls = TEXT_VIEW)) // 页眉用户名（非企业行）
        add(fakeNode(text = "斗金金", resId = "com.tencent.wework:id/deq", cls = TEXT_VIEW)) // 页眉当前企业名
        add(fakeNode(resId = "com.tencent.wework:id/d88", cls = "android.widget.RelativeLayout") { rows.forEach { add(it) } })
    }
    @Test fun calibratedSingleEnterprise() = run(calibrated(corpRow("斗金金")), listOf("斗金金"))
    @Test fun calibratedMultipleEnterprises() = run(calibrated(corpRow("A"), corpRow("B")), listOf("A", "B"))
    @Test fun calibratedRowWithExtraTextIsRejected() = run(calibrated(corpRow("A", extra = fakeNode(text = "Unknown"))), null)
    @Test fun calibratedTwoContainersAreAmbiguous() = run(fakeNode(cls = VIEW_GROUP) { add(calibrated(corpRow("A"))); add(calibrated(corpRow("B"))) }, null)
    @Test fun calibratedBlankNameIsRejected() = run(calibrated(fakeNode(cls = "android.widget.LinearLayout") { add(fakeNode(text = "", resId = "com.tencent.wework:id/ick", cls = TEXT_VIEW)) }), null)
    @Test fun calibratedContainerIsRootIsRejected() = run(fakeNode(resId = "com.tencent.wework:id/d88", cls = "android.widget.RelativeLayout") { add(corpRow("A")) }, null)
    // 实测形态：容器内除企业行外还有独立勾选标记容器（mmu，仅 ImageView）——必须接受。
    private fun checkMark(extra: FakeExecutorNode? = null) = fakeNode(cls = "android.widget.LinearLayout") {
        add(fakeNode(cls = "android.widget.ImageView"))
        extra?.let { add(it) }
    }
    @Test fun calibratedSiblingCheckMarkIsAccepted() = run(fakeNode(cls = VIEW_GROUP) {
        add(fakeNode(resId = "com.tencent.wework:id/d88", cls = "android.widget.RelativeLayout") { add(corpRow("A")); add(checkMark()) })
    }, listOf("A"))
    @Test fun calibratedSiblingWithTextIsRejected() = run(fakeNode(cls = VIEW_GROUP) {
        add(fakeNode(resId = "com.tencent.wework:id/d88", cls = "android.widget.RelativeLayout") { add(corpRow("A")); add(checkMark(fakeNode(text = "Unknown"))) })
    }, null)
    @Test fun calibratedChildWithoutItemIsNotARow() = run(fakeNode(cls = VIEW_GROUP) {
        add(fakeNode(resId = "com.tencent.wework:id/d88", cls = "android.widget.RelativeLayout") { add(corpRow("A")); add(fakeNode(cls = "android.widget.LinearLayout")) })
    }, listOf("A"))
}
