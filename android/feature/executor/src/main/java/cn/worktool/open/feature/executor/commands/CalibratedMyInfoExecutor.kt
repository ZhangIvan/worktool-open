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
 * 2026-11-15 W6C2 recalibration (live raw dumps, flagIncludeNotImportantViews tree):
 * tab clickable unit = nearest clickable RelativeLayout ancestor (direct parent is not clickable);
 * field row = nearest ancestor carrying the expected row id (alias/gender labels sit inside a cx9
 * wrapper; job row is j_e RelativeLayout); value = unique cxt in the row subtree right of the label.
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
                PlanStep("profile-message-tab", "Click the observed clickable tab ancestor, never its text node") { driver ->
                    val root = safeRoot(driver) ?: return@PlanStep failure()
                    if (matches(root, "contacts").size != 1) return@PlanStep failure()
                    val label = matches(root, "message").singleOrNull() ?: return@PlanStep failure()
                    val a = label.bounds
                    if (a.isEmpty) return@PlanStep failure()
                    val target = generateSequence(label.parent) { it.parent }.take(ANCESTRY_LIMIT)
                        .filter { it.className == "android.widget.RelativeLayout" && !it.bounds.isEmpty }
                        .firstOrNull {
                            it.isClickable && it.bounds.left == a.left && it.bounds.right == a.right &&
                                it.bounds.top <= a.top && it.bounds.bottom >= a.bottom
                        } ?: return@PlanStep failure()
                    click(driver, target)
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
                        if (key == "showName" && label.text?.startsWith("对外信息显示") != true) return@PlanStep failure()
                        val box = label.bounds
                        if (box.isEmpty) return@PlanStep failure()
                        val row = generateSequence(label.parent) { it.parent }.take(ANCESTRY_LIMIT)
                            .firstOrNull { it.viewIdResourceName == "com.tencent.wework:id/" + ROW_IDS.getValue(key) }
                            ?: return@PlanStep failure()
                        // Full trees wrap the value in cxi/cxk containers: search the row subtree
                        // for value nodes right of the label with vertical overlap; rows are
                        // disjoint so neighbouring rows never contribute candidates.
                        val candidates = matches(row, "value").filter {
                            !it.bounds.isEmpty && it.bounds.left >= box.right &&
                                it.bounds.top < box.bottom && it.bounds.bottom > box.top }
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
                // 2026-11-24 真机实证:成功读取后界面停在「个人信息」页;由此一次 Back 落到企微
                // 设置页、两次 Back 回到「抽屉打开」的主界面——下一发 503 的 home-once 前置
                // 无法满足(实测 S-F-F-S 节律,3/7)。归位只做有界 Back、零点击;结果已发出,
                // 任何失败都不改变本发回执。
                // 2026-11-25 审计修正:①企微把抽屉视图以隐藏态常驻树中(截图证实的关闭态仍有「我的名片」
                // /mfv),「抽屉标记消失」在本构建永不满足 → 会白按 4 次 Back(有退出企微风险);到家标记
                // 统一为「消息」Tab + 「通讯录」Tab(与 201 一致)。②本步异常安全:已读字段在结果提交前
                // 只存在于 pending(非 SUCCEEDED 即丢弃),守卫观测抛 QueryWindowRejected 若漏出本步会被
                // runner 记 STEP_ERROR → 7 字段被丢、回执失败(真机 18:04:34 的 201099 同签名)。
                PlanStep("profile-return-home", "Best-effort cleanup: bounded Backs to the calibrated home markers; never fails the command", bestEffort = true) { driver ->
                    try {
                        repeat(RETURN_HOME_MAX_BACKS) {
                            val root = safeRoot(driver) ?: return@PlanStep StepOutcome.Success
                            if (matches(root, "message").size == 1 && matches(root, "contacts").size == 1) return@PlanStep StepOutcome.Success
                            // 与链内动作节奏一致:每个动作(含 Back)之后固定 ≥800ms 再观测/判定。
                            val left = driver.goBack()
                            driver.sleep(800)
                            if (!left) return@PlanStep StepOutcome.Success
                        }
                        StepOutcome.Success
                    } catch (_: Throwable) {
                        // 归位是尽力而为的清理:任何观测/动作异常都不得影响已提交前的结果。
                        StepOutcome.Success
                    }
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
        /** 归位步(profile-return-home)的最大 Back 次数——测试据此把归位与进入阶段的 Back 计数分离。 */
        const val RETURN_HOME_MAX_BACKS = 4
        const val PREFIX = "wework.profile503."
        private const val PACKAGE = "com.tencent.wework"
        private const val ANCESTRY_LIMIT = 6
        val FIELDS = listOf("name", "alias", "gender", "showName", "workSign", "corporation", "job")
        private val ROW_IDS = mapOf("name" to "j_f", "alias" to "j_g", "gender" to "j_c",
            "showName" to "j_a", "workSign" to "jkq", "corporation" to "jk9", "job" to "j_e")
        val SELECTORS = (listOf("message", "contacts", "menu", "drawer", "nameEntry", "card", "fields", "title", "value") + FIELDS)
            .map { PREFIX + it }.toSet()
    }
}
