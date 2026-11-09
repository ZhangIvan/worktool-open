package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.ports.StructuredResultSink
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Reviewed 5.0.13/84802 drawer route. Only the product asset admission enables this plan.
 * Values are observed row values, not identities. No edits, scrolling, or phone inference.
 */
class CalibratedMyInfoExecutor(
    private val sink: StructuredResultSink,
    private val rules: WeworkScreenRules,
) : TypedCommandExecutor<CommandIntent.GetMyInfo>() {
    override val commandType = MessageTypes.GET_MY_INFO
    override fun riskLevel(intent: CommandIntent) = RiskLevel.L0

    override fun buildTypedPlan(intent: CommandIntent.GetMyInfo): ExecutionPlan {
        var backRan = false
        fun pace(id: String, needed: () -> Boolean = { true }) = PlanStep(id, "Wait at least 800 ms before the next observation/action") { driver ->
            if (needed()) driver.sleep(800)
            if (Thread.currentThread().isInterrupted) failure() else StepOutcome.Success
        }
        return ExecutionPlan(commandType, RiskLevel.L0, intent.targetDescription,
            "visibleFields=name,alias,gender,showName,workSign,corporation,job;phone=unobserved;sumInfo=derived", listOf(
                PlanStep("profile-home-once", "Require the calibrated home markers, or one Back only") { driver ->
                    val root = safeRoot(driver) ?: return@PlanStep failure()
                    val messages = matches(root, "message")
                    val contacts = matches(root, "contacts")
                    if (messages.size > 1 || contacts.size > 1) return@PlanStep failure()
                    if (messages.size == 1 && contacts.size == 1) StepOutcome.Success
                    else if (driver.goBack()) { backRan = true; StepOutcome.Success } else failure()
                },
                pace("profile-pace-back") { backRan },
                PlanStep("profile-message-tab", "Click the observed message tab parent, never its text node") { driver ->
                    val root = safeRoot(driver) ?: return@PlanStep failure()
                    if (matches(root, "contacts").size != 1) return@PlanStep failure()
                    val label = matches(root, "message").singleOrNull() ?: return@PlanStep failure()
                    val parent = label.parent ?: return@PlanStep failure()
                    val a = label.bounds; val b = parent.bounds
                    if (parent.className != "android.widget.RelativeLayout" || a.isEmpty || b.isEmpty ||
                        a.left != b.left || a.right != b.right || b.top > a.top || b.bottom < a.bottom)
                        return@PlanStep failure()
                    click(driver, parent)
                },
                pace("profile-pace-message"),
                PlanStep("profile-menu", "Open the observed menu from the message home") { driver ->
                    val root = safeRoot(driver) ?: return@PlanStep failure()
                    if (matches(root, "message").size != 1 || matches(root, "contacts").size != 1) return@PlanStep failure()
                    click(driver, matches(root, "menu").singleOrNull())
                },
                pace("profile-pace-menu"),
                PlanStep("profile-drawer-name", "Open own card from the observed drawer") { driver ->
                    val root = safeRoot(driver) ?: return@PlanStep failure()
                    if (matches(root, "drawer").size != 1 || matches(root, "card").isNotEmpty()) return@PlanStep failure()
                    click(driver, matches(root, "nameEntry").singleOrNull())
                },
                pace("profile-pace-drawer"),
                PlanStep("profile-card-name", "Open personal information from the observed card") { driver ->
                    val root = safeRoot(driver) ?: return@PlanStep failure()
                    val card = matches(root, "card").singleOrNull() ?: return@PlanStep failure()
                    if (matches(root, "drawer").isNotEmpty()) return@PlanStep failure()
                    click(driver, matches(card, "nameEntry").singleOrNull())
                },
                pace("profile-pace-card"),
                PlanStep("profile-read-visible-fields", "Read unique labelled rows; emit only after all calibrated fields validate") { driver ->
                    val root = safeRoot(driver) ?: return@PlanStep failure()
                    if (matches(root, "title").size != 1) return@PlanStep failure()
                    val list = matches(root, "fields").singleOrNull() ?: return@PlanStep failure()
                    val values = linkedMapOf<String, String>()
                    val used = mutableSetOf<String>()
                    for (key in FIELDS) {
                        val label = matches(list, key).singleOrNull() ?: return@PlanStep failure()
                        val row = label.parent ?: return@PlanStep failure()
                        if (key == "job") {
                            if (row.className != "android.widget.LinearLayout" || !row.viewIdResourceName.isNullOrEmpty()) return@PlanStep failure()
                        } else if (row.viewIdResourceName != "com.tencent.wework:id/" + ROW_IDS.getValue(key)) return@PlanStep failure()
                        if (key == "showName" && label.text?.startsWith("对外信息显示") != true) return@PlanStep failure()
                        val box = label.bounds
                        if (box.isEmpty) return@PlanStep failure()
                        // Important-only trees flatten the job row. Same parent + overlapping
                        // vertical row and right-of-label prevents taking the first shared cxt.
                        val candidates = (0 until row.childCount).map { row.childAt(it) ?: return@PlanStep failure() }
                            .filter { child -> matches(child, "value").any { it.identityKey() == child.identityKey() } &&
                                !child.bounds.isEmpty && child.bounds.left >= box.right &&
                                child.bounds.top < box.bottom && child.bounds.bottom > box.top }
                        val value = candidates.singleOrNull() ?: return@PlanStep failure()
                        if (!used.add(value.identityKey())) return@PlanStep failure()
                        val text = value.text?.takeIf { it.isNotBlank() } ?: return@PlanStep failure()
                        values[key] = text
                    }
                    (driver as? QueryWindowGuard)?.verifyWindow()
                    sink.onStructuredResult(commandType, buildJsonObject {
                        values.forEach { (key, value) -> put(key, value) }
                        put("phone", "") // No phone row observed; landline/email are not substitutes.
                        put("sumInfo", "${values.getValue("name")} ${values.getValue("corporation")}") // Existing compatible derived summary.
                    })
                    StepOutcome.Success
                },
            ))
    }

    private fun click(driver: UiDriver, node: UiNode?): StepOutcome =
        if (node == null || node.packageName != PACKAGE || node.isVisibleToUser != true ||
            node.isEnabled != true || !node.isClickable || node.bounds.isEmpty) failure()
        else if (driver.click(node)) StepOutcome.Success else failure()

    private fun matches(root: UiNode, key: String): List<UiNode> = rules.findAll(root, PREFIX + key)
        .filter { it.packageName == PACKAGE && it.isVisibleToUser == true && !it.bounds.isEmpty }

    private fun safeRoot(driver: UiDriver): UiNode? {
        val root = driver.currentRoot() ?: return null
        if (root.packageName != PACKAGE || root.isVisibleToUser != true) return null
        var budget = 4096
        fun readable(node: UiNode, depth: Int): Boolean {
            if (--budget < 0 || depth > 96 || node.childCount < 0) return false
            if (node.isVisibleToUser == true && (node.className == "android.widget.ProgressBar" ||
                    node.text?.trim() in setOf("加载中", "加载中...", "正在加载"))) return false
            return (0 until node.childCount).all { readable(node.childAt(it) ?: return false, depth + 1) }
        }
        return root.takeIf { readable(it, 0) }
    }

    private fun failure() = StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED,
        "503 calibrated page/row missing, ambiguous, loading, unreadable or action rejected; no result emitted")

    companion object {
        const val PREFIX = "wework.profile503."
        private const val PACKAGE = "com.tencent.wework"
        val FIELDS = listOf("name", "alias", "gender", "showName", "workSign", "corporation", "job")
        private val ROW_IDS = mapOf("name" to "j_f", "alias" to "j_g", "gender" to "j_c",
            "showName" to "j_a", "workSign" to "jkq", "corporation" to "jk9")
        val SELECTORS = (listOf("message", "contacts", "menu", "drawer", "nameEntry", "card", "fields", "title", "value") + FIELDS)
            .map { PREFIX + it }.toSet()
    }
}
