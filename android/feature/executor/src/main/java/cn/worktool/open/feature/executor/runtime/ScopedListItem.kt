package cn.worktool.open.feature.executor.runtime

import cn.worktool.open.core.accessibility.tree.UiNode

/**
 * Reacquire a unique list region and actual item before each detail navigation. A back result
 * is not evidence of page identity. Missing/ambiguous/incomplete evidence refuses this item.
 * Names retain the reader's trim/dedup contract; this is not cross-page entity identification.
 */
internal fun findUniqueListItem(
    root: UiNode,
    rules: WeworkScreenRules,
    containerSelector: String,
    itemSelector: String,
    name: String,
): UiNode? {
    val tree = try { ScopedTree().copy(root) } catch (_: IncompleteScope) { return null }
    // Full-root completeness matters: an unseen second container must not become "unique".
    val container = rules.findAll(tree, containerSelector).singleOrNull() as? ScopedNode ?: return null
    container.parent = null // Cut sibling traversal out of the declared region, never the real tree.
    val item = rules.findAll(container, itemSelector)
        .filter { it.text?.trim() == name }.singleOrNull() as? ScopedNode ?: return null
    // QueryWindowGuard must receive its original owned node, never a region wrapper.
    return item.original
}

private class IncompleteScope : RuntimeException()

private class ScopedTree {
    private var count = 0

    fun copy(node: UiNode, parent: ScopedNode? = null, depth: Int = 0): ScopedNode {
        // SelectorEngine's DFS stops at 5000. Refuse before using any truncated selection.
        // Also bound recursion below the guarded node's own depth limit; never catch guard failure.
        if (++count > 5000 || depth >= 128) throw IncompleteScope()
        val result = ScopedNode(node, parent, count)
        val size = node.childCount
        if (size < 0 || size > 5000 - count) throw IncompleteScope()
        for (index in 0 until size) {
            val child = node.childAt(index) ?: throw IncompleteScope()
            result.children += copy(child, result, depth + 1)
        }
        return result
    }
}

private class ScopedNode(
    val original: UiNode,
    override var parent: UiNode?,
    private val position: Int,
) : UiNode by original {
    val children = mutableListOf<ScopedNode>()
    override val childCount get() = children.size
    override fun childAt(index: Int): UiNode? = children.getOrNull(index)
    // Only an ephemeral traversal position in this complete tree, never an external entity ID.
    // Sibling chains must not confuse two distinct, visually identical nodes via weak value keys.
    override fun identityKey(): String = "scoped-position:$position"
}

/** A transient page observation, never stable group identity. Nodes must be reacquired after navigation. */
internal data class ScopedListObservation(val signature:String,val names:List<String>,val container:UiNode)
internal fun observeScopedList(root:UiNode,rules:WeworkScreenRules,containerSelector:String,itemSelector:String):ScopedListObservation? {
    val tree=try { ScopedTree().copy(root) } catch (_:IncompleteScope) { return null }
    val container=rules.findAll(tree,containerSelector).singleOrNull() as? ScopedNode ?: return null
    container.parent=null
    val items=rules.findAll(container,itemSelector)
    if(items.size>500)return null
    val names=items.map {
        val text=it.text ?: return null
        if(text.length>8192)return null
        text.trim().takeIf(String::isNotEmpty) ?: return null
    }
    val signature=StringBuilder()
    fun field(value:String?) {
        val size=value?.length ?: 0
        if(size>8192 || signature.length+size+16>262144)throw IncompleteScope()
        signature.append(value?.length ?: -1).append(':').append(value.orEmpty()).append(';')
    }
    fun walk(node:UiNode) {
        field(node.className);field(node.viewIdResourceName);field(node.text);field(node.contentDescription)
        field(node.bounds.toString());field(node.childCount.toString());field(node.isClickable.toString())
        for(i in 0 until node.childCount)walk(node.childAt(i) ?: return)
    }
    try { field(root.packageName);field(root.windowId?.toString());walk(container) }
    catch (_:IncompleteScope) { return null }
    val digest=java.security.MessageDigest.getInstance("SHA-256").digest(signature.toString().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    return ScopedListObservation(digest,names,container.original)
}
