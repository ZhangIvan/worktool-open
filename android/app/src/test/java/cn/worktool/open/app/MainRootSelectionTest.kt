package cn.worktool.open.app
import cn.worktool.open.core.accessibility.tree.*
import cn.worktool.open.feature.executor.runtime.QueryWindowRejected
import org.junit.Assert.*
import org.junit.Test
class MainRootSelectionTest {
    private class N(
        override val text: String? = null,
        override val viewIdResourceName: String? = null,
        override val className: String? = "android.widget.TextView",
        private val rect: NodeRect = NodeRect(0, 0, 100, 100),
    ) : UiNode {
        val kids = mutableListOf<N>()
        fun add(child: N): N { kids += child; return this }
        fun addAll(children: List<N>): N { children.forEach { add(it) }; return this }
        override val packageName = "com.tencent.wework"
        override val windowId = 1
        override val isVisibleToUser = true
        override val isEnabled = true
        override val contentDescription: String? = null
        override val isClickable = false
        override val isScrollable = false
        override val isEditable = false
        override val childCount get() = kids.size
        override val bounds get() = rect
        override val parent: UiNode? = null
        override fun childAt(index: Int): UiNode? = kids.getOrNull(index)
        override fun performAction(action: Int, textArgument: String?) = false
    }


    private fun c(root: UiNode, id: Int = 1, target: Boolean = true) =
        MainRootSelection.Candidate(0, root, id, true, target)
    private fun rejected(block: () -> Unit) {
        try { block(); fail("untrusted binding accepted") } catch (_: QueryWindowRejected) { }
    }
    @Test fun separatelyWrappedSameWindowKeepsValidatedActiveRoot() {
        val active = N(); val observed = N()
        val choice = MainRootSelection.select(active, 1, listOf(c(observed)))
        assertSame(active, choice.root); assertFalse(choice.changedRoot)
    }
    @Test fun largerOrAnchoredOtherWindowCannotReplaceActiveRoot() {
        val active = N(); val other = N(viewIdResourceName="com.tencent.wework:id/ibe",
            rect=NodeRect(0,0,1080,2400))
        val choice = MainRootSelection.select(active, 1, listOf(c(N()), c(other,2)))
        assertSame(active, choice.root); assertEquals(1,choice.windowId)
    }
    @Test fun noMatchingWindowOrDuplicateBindingIsRejected() {
        rejected { MainRootSelection.select(N(),1,listOf(c(N(),2))) }
        rejected { MainRootSelection.select(N(),1,listOf(c(N()),c(N()))) }
    }
    @Test fun freshRootIdentityAndOwnerAreCheckedEveryTime() {
        rejected { MainRootSelection.select(N(),2,listOf(c(N(),2))) }
        rejected { MainRootSelection.select(N(),1,listOf(c(N(),target=false))) }
        val foreign = object: UiNode by N() { override val packageName="other" }
        rejected { MainRootSelection.select(N(),1,listOf(c(foreign))) }
    }
}
