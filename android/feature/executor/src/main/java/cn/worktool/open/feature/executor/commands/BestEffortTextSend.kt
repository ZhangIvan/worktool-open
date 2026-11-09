package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.NodeAction
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.UiDriver
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds

/** Experimental observations only. NONE of these are delivery or LOCAL_SENT evidence. */
enum class BestEffortPhase { NOT_ATTEMPTED, INPUT_ATTEMPTED, SEND_ATTEMPTED }
data class BestEffortObservation(val phase: BestEffortPhase, val reason: String,
    val draftEmptyObserved: Boolean? = null, val matchingVisibleTexts: Int? = null)

/** Implemented only by the loop's fresh durable-CAS capability, never by reading STARTED. */
interface BestEffortAuthority {
    fun consume(intent: CommandIntent.SendText): Boolean
    fun active(): Boolean
    /** Session/stop guard only, NOT atomic with the external app's UI or account changes. */
    fun withAction(action: () -> Unit): Boolean
}

/**
 * Bounded already-open-chat experiment. No navigation, identity proof, retries, fallback,
 * delivery inference, history watermark, or success result. Production does not provision it.
 * Exact visible title is ONLY a label: an unseen same-name chat or account can still be wrong.
 */
class BestEffortTextSend(private val driver: UiDriver, private val authority: BestEffortAuthority,
    private val rules: WeworkScreenRules = WeworkScreenRules(),
    private val expectedPackage: String = "com.tencent.wework", private val budgetMs: Long = 5_000) {
    init { require(budgetMs in 1..5_000) }
    private var used = false
    private data class View(val window: Int, val title: String, val input: UiNode, val send: UiNode,
        val draft: String, val matchingTexts: Int)

    @Synchronized fun execute(intent: CommandIntent.SendText): BestEffortObservation {
        var phase = BestEffortPhase.NOT_ATTEMPTED
        fun result(reason: String) = BestEffortObservation(phase, reason)
        if (used) return result("one-shot capability already used; earlier outcome not assessed")
        used = true
        if (intent.atList.isNotEmpty() || intent.targetRoom.isBlank() || intent.content.isBlank())
            return result("unsupported target, content or mentions")
        try {
            val start = driver.nowMillis()
            fun live() = authority.active() && driver.nowMillis() - start in 0..budgetMs
            fun read(): View? {
                if (!live() || !driver.ensureTargetForeground()) return null
                val root = driver.currentActiveRoot() ?: return null
                val window = root.windowId?.takeIf { it >= 0 } ?: return null
                if (root.packageName != expectedPackage || root.isVisibleToUser != true) return null
                // Bound traversal before using the existing selector engine; reject incomplete trees.
                val nodes = ArrayList<UiNode>()
                val pending = java.util.ArrayDeque<Pair<UiNode, Int>>()
                pending.add(root to 0)
                while (pending.isNotEmpty()) {
                    val (node, depth) = pending.removeFirst()
                    if (!live() || nodes.size >= 512 || depth > 32 || node.childCount !in 0..512) return null
                    nodes.add(node)
                    val children = node.childCount
                    if (nodes.size + pending.size + children > 512) return null
                    repeat(children) { pending.add((node.childAt(it) ?: return null) to depth + 1) }
                }
                fun single(id: String): UiNode? {
                    val selector = rules.def(id)
                    // This narrow experiment supports direct selectors, never navigation/chains.
                    if (selector.chain.isNotEmpty()) return null
                    return nodes.filter { selector.match.matches(it) }.singleOrNull()
                }
                val title = single(WeworkSelectorIds.CHAT_TITLE) ?: return null
                val input = single(WeworkSelectorIds.CHAT_INPUT) ?: return null
                val send = single(WeworkSelectorIds.CHAT_SEND) ?: return null
                if (listOf(title, input, send).any { it.packageName != expectedPackage || it.windowId != window }) return null
                if (listOf(title, input, send).any { it.isVisibleToUser != true }) return null
                if (input.isEnabled != true || send.isEnabled != true) return null
                if (title.text != intent.targetRoom || !input.isEditable || !send.isClickable) return null
                return View(window, title.text!!, input, send, input.text ?: return null,
                    nodes.count { it !== input && it.isVisibleToUser == true && it.text == intent.content })
            }
            val before = read() ?: return result("missing or ambiguous visible target/package/window")
            if (before.draft.isNotEmpty()) return result("existing draft preserved")
            if (!authority.consume(intent)) return result("no fresh durable claim authority")
            fun matches(view: View?) = view != null && view.window == before.window && view.title == before.title
            val inputGate = read()
            if (!matches(inputGate) || inputGate!!.draft.isNotEmpty()) return result("input gate changed")
            var inputAccepted = false
            if (!live() || !authority.withAction {
                    phase = BestEffortPhase.INPUT_ATTEMPTED
                    inputAccepted = inputGate.input.performAction(NodeAction.SET_TEXT, intent.content)
                } || !inputAccepted) return result("input not accepted or authority expired; no retry")
            val sendGate = read()
            if (!matches(sendGate) || sendGate!!.draft != intent.content) return result("send gate changed; draft preserved")
            var sendAccepted = false
            if (!live() || !authority.withAction {
                    phase = BestEffortPhase.SEND_ATTEMPTED
                    sendAccepted = sendGate.send.performAction(NodeAction.CLICK)
                } || !sendAccepted) return result("send not accepted or authority expired; outcome unknown; no retry")
            val after = read()
            return if (matches(after)) BestEffortObservation(phase,
                "UI observations only; target/account correctness and recipient delivery UNKNOWN; no retry",
                after!!.draft.isEmpty(), after.matchingTexts)
            else result("post-action view unavailable or changed; outcome unknown; no retry")
        } catch (_: Throwable) {
            // Even Error/timeout after a side effect cannot authorize another attempt.
            return result("action/read interrupted; outcome unknown; no retry")
        }
    }
}
