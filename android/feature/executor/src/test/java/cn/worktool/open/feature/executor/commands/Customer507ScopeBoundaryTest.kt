package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.*
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.*
import org.junit.Assert.*
import org.junit.Test

class Customer507ScopeBoundaryTest {
    @Test fun enterpriseRowsNeverBecomeCustomerResultsAfterUnprovenNavigation() {
        for (mode in listOf("absent", "not-clickable", "rejected", "throws", "unchanged")) {
            val home = HomeFixture(listOf("synthetic"))
            val contacts = ContactsFixture(withNewFriendsEntry = false)
            val list = fakeNode(cls = "androidx.recyclerview.widget.RecyclerView", scrollable = true) {
                add(fakeNode(text = "企业通讯录", cls = TEXT_VIEW))
                add(fakeNode(resId = "com.tencent.wework:id/lqg", cls = VIEW_GROUP) {
                    add(fakeNode(text = "synthetic-internal-colleague", resId = "com.tencent.wework:id/hlo"))
                })
            }
            contacts.screen.root.add(list)
            val entry = fakeNode(text = "我的客户", resId = "com.tencent.wework:id/mid1Txt", clickable = mode != "not-clickable")
            if (mode != "absent") contacts.screen.root.add(entry)
            val base = FakeUiDriver().apply {
                show(home.screen)
                onClick(home.screen, home.contactsTab!!) { push(contacts.screen) }
            }
            val driver = object : UiDriver by base {
                override fun click(node: UiNode): Boolean = if (node === entry) when (mode) {
                    "throws" -> error("synthetic navigation failure")
                    "rejected" -> false
                    else -> true // Accepted does not mean the page changed.
                } else base.click(node)
            }
            val sink = RecordingStructuredSink()
            val report = CommandRunner(driver, FakePauseGate()).execute(CommandIntent.GetAllFriendInfo(),
                ExecutorRegistry.of(GetAllFriendInfoExecutor(sink, timeouts = StepTimeouts(300, 100))))
            assertEquals(mode, ExecutionStatus.FAILED, report.status)
            assertTrue(mode, sink.results.isEmpty())
            assertFalse(mode, base.actionLog.any { it.startsWith("scroll(") })
        }
    }

    @Test fun enterpriseRegionAppearingAfterScrollDiscardsEarlierCustomerObservations() {
        val home = HomeFixture(listOf("synthetic"))
        val contacts = ContactsFixture(withNewFriendsEntry = false)
        val customers = MyCustomersFixture(listOf("synthetic-customer"))
        contacts.screen.root.add(customers.entryNode!!)
        val base = FakeUiDriver().apply {
            show(home.screen)
            onClick(home.screen, home.contactsTab!!) { push(contacts.screen) }
            onClick(contacts.screen, customers.entryNode!!) { push(customers.screen) }
            onScrollResult(customers.screen, customers.listContainer!!) {
                customers.listContainer!!.add(fakeNode(text = "企业通讯录", cls = TEXT_VIEW))
                customers.listContainer!!.add(fakeNode(text = "synthetic-colleague", resId = "com.tencent.wework:id/hlo"))
                true
            }
        }
        val sink = RecordingStructuredSink()
        val report = CommandRunner(base, FakePauseGate()).execute(CommandIntent.GetAllFriendInfo(),
            ExecutorRegistry.of(GetAllFriendInfoExecutor(sink, timeouts = StepTimeouts(300, 100))))
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertTrue(sink.results.isEmpty())
        assertEquals(1, base.actionLog.count { it.startsWith("scroll(") })
    }

    @Test fun realDeviceRowShape_nonClickableLabelInsideClickableRichRow_isClickedThroughTheAncestor() {
        // 2026-11-29 真机树：5.0.13 通讯录页的「我的客户」是富行 ViewGroup lqg（clickable=true），文字节点 mid1Txt 不可点。
        val home = HomeFixture(listOf("synthetic"))
        val contacts = ContactsFixture(withNewFriendsEntry = false)
        val label = fakeNode(text = "我的客户", resId = "com.tencent.wework:id/mid1Txt", cls = TEXT_VIEW, clickable = false)
        val richRow = fakeNode(resId = "com.tencent.wework:id/lqg", cls = VIEW_GROUP, clickable = true) { add(label) }
        contacts.screen.root.add(richRow)
        val base = FakeUiDriver().apply {
            show(home.screen)
            onClick(home.screen, home.contactsTab!!) { push(contacts.screen) }
            onClick(contacts.screen, richRow) { push(FakeScreen("customers-page", fakeNode(cls = VIEW_GROUP))) } // 进页后没有列表 → 如实失败于读取，而不是「入口不可点」
        }
        val sink = RecordingStructuredSink()
        val report = CommandRunner(base, FakePauseGate()).execute(CommandIntent.GetAllFriendInfo(),
            ExecutorRegistry.of(GetAllFriendInfoExecutor(sink, timeouts = StepTimeouts(300, 100))))
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertFalse("不得再报入口不可点", report.errorReason.orEmpty().contains("non-clickable customer section"))
        assertTrue("点的是可点富行", base.actionLog.any { it.startsWith("click(") && it.contains("lqg") })
        assertTrue(sink.results.isEmpty())
    }
}
