package cn.worktool.open.core.accessibility.rules

import cn.worktool.open.core.accessibility.fake.FakeUiNode
import org.junit.Assert.*
import org.junit.Test

class UniqueChainSelectorTest {
    private val engine = SelectorEngine()
    private fun selector(relation: ChainRelation) = SelectorDef(id = "synthetic",
        match = MatchSpec(text = "anchor"),
        chain = listOf(ChainStep(relation = relation, match = MatchSpec(text = "value"))))

    @Test fun `both child and sibling matching reject two equal valued nodes`() {
        for (relation in listOf(ChainRelation.CHILD, ChainRelation.SIBLING)) {
            val root = FakeUiNode()
            val anchor = FakeUiNode(text = "anchor")
            root.add(anchor)
            val parent = if (relation == ChainRelation.CHILD) anchor else root
            parent.add(FakeUiNode(text = "value"))
            assertEquals(1, engine.resolveAllUniqueChains(root, selector(relation))!!.size)
            parent.add(FakeUiNode(text = "value"))
            assertNull(engine.resolveAllUniqueChains(root, selector(relation)))
            assertEquals("existing default unchanged", 1, engine.resolveAll(root, selector(relation)).size)
        }
    }

    @Test fun `depth children and total node budget reject instead of partial match`() {
        val selector = SelectorDef(id = "all", match = MatchSpec(text = "anchor"))
        val root = FakeUiNode(text = "anchor")
        var node = root
        repeat(65) { val child = FakeUiNode(); node.add(child); node = child }
        assertNull(engine.resolveAllUniqueChains(root, selector))
        val wide = FakeUiNode(text = "anchor")
        repeat(501) { wide.add(FakeUiNode()) }
        assertNull(engine.resolveAllUniqueChains(wide, selector))
        val large = FakeUiNode(text = "anchor")
        repeat(50) { val branch = FakeUiNode(); large.add(branch); repeat(100) { branch.add(FakeUiNode()) } }
        assertNull(engine.resolveAllUniqueChains(large, selector))
    }
}
