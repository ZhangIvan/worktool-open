package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.rules.*
import cn.worktool.open.core.accessibility.tree.*
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Synthetic selector wiring contract, not a device/version calibration or production loader test. */
class QueryRuleWiringTest {
    private class Observed(private val fake: FakeUiDriver) : UiDriver by fake, QueryWindowDriverFactory {
        var observations = 0
        private val windows = mutableMapOf<String, Int>()
        private fun window() = windows.getOrPut(fake.current!!.name) { windows.size + 1 }
        private inner class ApiNode(private val node: UiNode, override val windowId: Int) : UiNode by node {
            override val packageName = "com.tencent.wework"
            // 底层节点显式给了可见性就沿用（511 的 ViewPager 离屏页 visible=false），否则按可见处理以通过守卫动作检查
            override val isVisibleToUser: Boolean? get() = node.isVisibleToUser ?: true
            override val isEnabled = true
            override fun childAt(index: Int) = node.childAt(index)?.let { ApiNode(it, windowId) }
            override val parent get() = node.parent?.let { ApiNode(it, windowId) }
            override fun performAction(action: Int, textArgument: String?): Boolean = when (action) {
                NodeAction.CLICK -> fake.click(node)
                NodeAction.SCROLL_FORWARD -> fake.scroll(node, ScrollDirection.FORWARD)
                NodeAction.SCROLL_BACKWARD -> fake.scroll(node, ScrollDirection.BACKWARD)
                else -> false
            }
        }
        override fun openQueryWindowDriver() = QueryWindowGuard(fake, {
            observations++
            fake.currentRoot()?.let { QueryWindowObservation(ApiNode(it, window()), window()) }
        }, { fake.goBack() })
    }

    private fun rules(type: Int, missing: Boolean = false): WeworkScreenRules {
        val selectors = if (missing) listOf(when (type) {
            503 -> WeworkSelectorIds.ME_NAME
            506 -> WeworkSelectorIds.DRAWER_ENTRY
            507 -> WeworkSelectorIds.MY_CUSTOMERS_LIST_CONTAINER
            else -> error("unsupported")
        } to "synthetic:never-present") else when (type) {
            503 -> listOf(WeworkSelectorIds.ME_NAME to "synthetic:name", WeworkSelectorIds.ME_CORP to "synthetic:corp")
            506 -> listOf(WeworkSelectorIds.CORP_LIST_ITEM to "synthetic:corp-item")
            507 -> listOf(WeworkSelectorIds.MY_CUSTOMERS_LIST_CONTAINER to "synthetic:customers", WeworkSelectorIds.MY_CUSTOMERS_LIST_ITEM to "synthetic:customer-item")
            else -> error("unsupported")
        }
        return WeworkScreenRules(RuleConfig(1, selectors.map { (id, resource) -> SelectorDef(id, MatchSpec(resourceId = resource)) }))
    }

    private fun world(type: Int, custom: Boolean): Pair<FakeUiDriver, CommandIntent> {
        val home = HomeFixture(conversations = listOf("synthetic-home"))
        val d = FakeUiDriver().apply { show(home.screen) }
        when (type) {
            503 -> {
                val me = MePageFixture(name = "synthetic-person", corp = "synthetic-corp")
                if (custom) {
                    me.nameNode.detachFromParent(); me.corpNode.detachFromParent()
                    me.screen.root.add(fakeNode(text = "synthetic-person", resId = "synthetic:name"))
                    me.screen.root.add(fakeNode(text = "synthetic-corp", resId = "synthetic:corp"))
                    assertNull(WeworkScreenRules().find(me.screen.root, WeworkSelectorIds.ME_NAME))
                    assertNull(WeworkScreenRules().find(me.screen.root, WeworkSelectorIds.ME_CORP))
                }
                home.screen.root.children.last().add(me.meTab)
                d.onClick(home.screen, me.meTab) { push(me.screen) }
                return d to CommandIntent.GetMyInfo()
            }
            506 -> {
                val drawer = CorpDrawerFixture(listOf("synthetic-corp"), "synthetic-corp")
                drawer.drawerScreen.root.children.toList().forEach { it.detachFromParent() }
                val item = if (custom) fakeNode(text = "synthetic-corp", resId = "synthetic:corp-item") else drawer.corpNodes.getValue("synthetic-corp")
                val section = fakeNode(cls = VIEW_GROUP) {
                    add(fakeNode(text = "\u6211\u7684\u4f01\u4e1a"))
                    add(fakeNode(cls = "androidx.recyclerview.widget.RecyclerView") { add(item) })
                }
                drawer.drawerScreen.root.add(section)
                // Matching outside names must remain outside the mandatory local section.
                drawer.drawerScreen.root.add(fakeNode(text = "outside-corp", resId = item.viewIdResourceName))
                home.screen.root.add(drawer.drawerEntry!!)
                d.onClick(home.screen, drawer.drawerEntry!!) { push(drawer.drawerScreen) }
                return d to CommandIntent.GetCorpList()
            }
            507 -> {
                val contacts = ContactsFixture(withNewFriendsEntry = false)
                val fixture = MyCustomersFixture(names = listOf("synthetic-first"))
                val itemId = if (custom) "synthetic:customer-item" else "com.tencent.wework:id/hlo"
                val container = if (custom) {
                    fixture.listContainer!!.detachFromParent()
                    fakeNode(resId = "synthetic:customers", cls = VIEW_GROUP, scrollable = true) {
                        add(fakeNode(text = "synthetic-first", resId = itemId))
                    }.also { fixture.screen.root.add(it) }
                } else fixture.listContainer!!
                fixture.screen.root.add(fakeNode(text = "outside-customer", resId = itemId))
                if (custom) assertNull(WeworkScreenRules().find(fixture.screen.root, WeworkSelectorIds.MY_CUSTOMERS_LIST_CONTAINER))
                contacts.screen.root.add(fixture.entryNode!!)
                d.onClick(home.screen, home.contactsTab!!) { push(contacts.screen) }
                d.onClick(contacts.screen, fixture.entryNode!!) { push(fixture.screen) }
                var next = true
                d.onScrollResult(fixture.screen, container) {
                    if (next) {
                        next = false
                        container.children.toList().forEach { it.detachFromParent() }
                        container.add(fakeNode(text = "synthetic-second", resId = itemId))
                        assertEquals(listOf("synthetic-second"), container.children.map { it.text })
                        true
                    } else false
                }
                return d to CommandIntent.GetAllFriendInfo()
            }
            else -> error("unsupported")
        }
    }

    private data class Outcome(val status: ExecutionStatus, val code: Int, val rows: List<Pair<Int, JsonObject>>, val actions: List<String>)
    private fun run(type: Int, custom: Boolean, rules: WeworkScreenRules?, direct: Boolean = false): Outcome {
        val (fake, intent) = world(type, custom)
        val sink = RecordingStructuredSink()
        val observed = Observed(fake)
        val registry = if (!direct) ExecutorRegistry.defaultFullBatch(testBindings(structured = sink), rules) else {
            val r = requireNotNull(rules)
            ExecutorRegistry.of(when (type) {
                503 -> GetMyInfoExecutor(sink, r)
                506 -> GetCorpListExecutor(sink, r)
                507 -> GetAllFriendInfoExecutor(sink, r)
                else -> error("unsupported")
            })
        }
        val report = CommandRunner(observed, FakePauseGate()).execute(intent, registry)
        assertTrue(observed.observations > 0)
        println("RULE_WIRING type=$type custom=$custom direct=$direct status=${report.status} code=${report.errorCode} step=${report.errorStepId} rows=${sink.results} actions=${fake.actionLog}")
        return Outcome(report.status, report.errorCode, sink.results.toList(), fake.actionLog.toList())
    }

    private fun expected(type: Int): JsonObject = when (type) {
        503 -> buildJsonObject {
            put("name", "synthetic-person"); put("corporation", "synthetic-corp")
            put("alias", ""); put("gender", ""); put("job", ""); put("phone", "")
            put("showName", "synthetic-person"); put("sumInfo", "synthetic-person synthetic-corp"); put("workSign", "")
        }
        506 -> buildJsonObject { put("corpList", JsonArray(listOf(JsonPrimitive("synthetic-corp")))) }
        507 -> buildJsonObject { put("nameList", JsonArray(listOf("synthetic-first", "synthetic-second").map(::JsonPrimitive))) }
        else -> error("unsupported")
    }
    private fun assertDefault(type: Int) {
        val implicit = run(type, false, null)
        assertEquals(ExecutionStatus.SUCCEEDED, implicit.status)
        assertEquals(listOf(type to expected(type)), implicit.rows)
        assertEquals(implicit, run(type, false, WeworkScreenRules()))
    }
    private fun assertCustom(type: Int) {
        val direct = run(type, true, rules(type), direct = true)
        assertEquals(ExecutionStatus.SUCCEEDED, direct.status)
        assertEquals(listOf(type to expected(type)), direct.rows)
        val actual = run(type, true, rules(type))
        assertEquals("Actual factory must preserve custom selectors for $type", direct, actual)
    }
    private fun assertMissing(type: Int) {
        assertEquals(ExecutionStatus.SUCCEEDED, run(type, false, null).status)
        val direct = run(type, false, rules(type, missing = true), direct = true)
        assertEquals(ExecutionStatus.FAILED, direct.status)
        assertTrue(direct.rows.isEmpty())
        val actual = run(type, false, rules(type, missing = true))
        assertEquals("Actual factory must not silently fall back for $type", direct, actual)
    }
    @Test fun myInfoNullAndDefaultRulesEquivalent() = assertDefault(503)
    @Test fun corpListNullAndDefaultRulesEquivalent() = assertDefault(506)
    @Test fun allFriendsNullAndDefaultRulesEquivalent() = assertDefault(507)
    @Test fun myInfoCustomRulesReachRegistryExecutor() = assertCustom(503)
    @Test fun corpListCustomRulesReachRegistryExecutor() = assertCustom(506)
    @Test fun allFriendsCustomRulesReachRegistryExecutor() = assertCustom(507)
    @Test fun myInfoMissingRequiredSelectorIsRefused() = assertMissing(503)
    @Test fun corpListMissingRequiredSelectorIsRefused() = assertMissing(506)
    @Test fun allFriendsMissingRequiredSelectorIsRefused() = assertMissing(507)
}
