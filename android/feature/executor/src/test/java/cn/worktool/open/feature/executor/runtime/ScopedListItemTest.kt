package cn.worktool.open.feature.executor.runtime

import cn.worktool.open.core.accessibility.rules.*
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.fake.*
import org.junit.Assert.*
import org.junit.Test

class ScopedListItemTest {
    private fun node(id: String, text: String? = null) = fakeNode(resId = id, text = text)
    private fun rules(item: SelectorDef = SelectorDef("item", MatchSpec(resourceId = "item"))) =
        WeworkScreenRules(RuleConfig(1, listOf(SelectorDef("container", MatchSpec(resourceId = "container")), item)))
    private fun find(root: UiNode, rules: WeworkScreenRules = rules()) =
        findUniqueListItem(root, rules, "container", "item", "target")

    @Test fun returnsOriginalNotWrapper() {
        val target = node("item", "target")
        val region = node("container").apply { add(target) }
        val root = node("root").apply { add(node("item", "target")); add(region) }
        assertSame(target, find(root))
        assertSame(root, region.parent)
    }
    @Test fun missingContainerRefuses() { assertNull(find(node("item", "target"))) }
    @Test fun sameValueContainersAreStillAmbiguous() {
        val root = node("root")
        repeat(2) { root.add(node("container").apply { add(node("item", "target")) }) }
        assertNull(find(root))
    }
    @Test fun sameValueItemsAreStillAmbiguous() {
        val root = node("container")
        repeat(2) { root.add(node("item", "target")) }
        assertNull(find(root))
    }
    @Test fun textOnlyInsideRegionDoesNotQualify() {
        assertNull(find(node("container").apply { add(node("ordinary", "target")) }))
    }
    @Test fun regionRootSiblingChainCannotEscape() {
        val root = node("root").apply { add(node("container")); add(node("item", "target")) }
        val rule = SelectorDef("item", MatchSpec(resourceId = "container"), listOf(ChainStep(ChainRelation.SIBLING, offset = 1)))
        assertNull(find(root, rules(rule)))
    }
    @Test fun regionRootSiblingMatchCannotEscape() {
        val root = node("root").apply { add(node("container")); add(node("item", "target")) }
        val rule = SelectorDef("item", MatchSpec(resourceId = "container"), listOf(ChainStep(ChainRelation.SIBLING, match = MatchSpec(resourceId = "item"))))
        assertNull(find(root, rules(rule)))
    }
    @Test fun inRegionSiblingKeepsOriginalNode() {
        val target = node("item", "target")
        val root = node("container").apply { add(node("anchor")); add(target) }
        val rule = SelectorDef("item", MatchSpec(resourceId = "anchor"), listOf(ChainStep(ChainRelation.SIBLING, offset = 1)))
        assertSame(target, find(root, rules(rule)))
    }
    @Test fun identicalSiblingValuesDoNotHideSecondCandidate() {
        val root = node("container")
        repeat(3) { root.add(node("item", "target")) }
        val rule = SelectorDef("item", MatchSpec(resourceId = "item"), listOf(ChainStep(ChainRelation.SIBLING, offset = 1)))
        assertNull(find(root, rules(rule)))
    }
    @Test fun childChainUsesActualSelectedNode() {
        val target = node("item", "target")
        val root = node("container").apply { add(node("anchor").apply { add(target) }) }
        val rule = SelectorDef("item", MatchSpec(resourceId = "anchor"), listOf(ChainStep(ChainRelation.CHILD, index = 0)))
        assertSame(target, find(root, rules(rule)))
    }
    @Test fun trimmedTextMatchesCollectionContract() {
        val target = node("item", " target ")
        assertSame(target, find(node("container").apply { add(target) }))
    }
    @Test fun exactlyFullBudgetCanSelect() {
        val target = node("item", "target")
        val root = node("container").apply { add(target); repeat(4998) { add(node("filler")) } }
        assertSame(target, find(root))
    }
    @Test fun rootBudgetCannotHideSecondContainer() {
        val root = node("root").apply {
            add(node("container").apply { add(node("item", "target")) })
            repeat(4997) { add(node("filler")) }
            add(node("container"))
        }
        assertNull(find(root))
    }
    @Test fun regionBudgetCannotHideSecondItem() {
        val root = node("container").apply {
            add(node("item", "target")); repeat(4998) { add(node("filler")) }; add(node("item", "target"))
        }
        assertNull(find(root))
    }
    @Test fun incompleteChildEnumerationRefuses() {
        val original = node("container").apply { add(node("item", "target")) }
        val incomplete = object : UiNode by original {
            override val childCount = 2
            override fun childAt(index: Int) = if (index == 0) original.childAt(index) else null
        }
        assertNull(find(incomplete))
    }
    @Test fun excessiveDepthRefuses() {
        val root = node("container").apply { add(node("item", "target")) }
        var cursor = root
        repeat(128) { val next = node("deep"); cursor.add(next); cursor = next }
        assertNull(find(root))
    }
}
