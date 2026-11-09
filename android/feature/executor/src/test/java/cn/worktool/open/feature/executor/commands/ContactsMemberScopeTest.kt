package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.FriendListWorld
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.query.QueryResult
import cn.worktool.open.feature.executor.runtime.*
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

class ContactsMemberScopeTest {
    private fun captured(): FakeExecutorNode {
        fun convert(e: Element): FakeExecutorNode = fakeNode(
            text=e.getAttribute("text"), resId=e.getAttribute("resource-id"),
            cls=e.getAttribute("class"), clickable=e.getAttribute("clickable")=="true",
            scrollable=e.getAttribute("scrollable")=="true",
        ) {
            for (i in 0 until e.childNodes.length) {
                (e.childNodes.item(i) as? Element)?.let { add(convert(it)) }
            }
        }
        return javaClass.getResourceAsStream("/contacts-5.0.13-important-only.xml")!!.use {
            convert(DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it).documentElement)
        }
    }
    private fun names(root: FakeExecutorNode) = WeworkScreenRules().findAll(root, WeworkSelectorIds.CONTACT_LIST_ITEM)
    @Test fun capturedPageExcludesShortcutsThroughNormal502Plan() {
        val world=FriendListWorld(friendPages=listOf(emptyList()))
        val region=world.contacts.friendList!!
        region.children.clear()
        captured().children.toList().forEach { region.add(it) }
        val sink=RecordingQuerySink()
        val report=CommandRunner(world.driver,world.gate).execute(CommandIntent.GetFriendList(),ExecutorRegistry.of(GetFriendListExecutor(sink)))
        assertEquals(ExecutionStatus.SUCCEEDED,report.status)
        assertEquals(listOf("member-1","member-2","member-3"),(sink.results.single().second as QueryResult.FriendList).friends)
        assertEquals(1,world.driver.actionLog.count { it.startsWith("scroll(") })
    }
    @Test fun sameNamesAndShortcutLikePersonNamesArePreserved() {
        val page=captured()
        ContactsMemberScope.read(page)!!.forEach { (it as FakeExecutorNode).textValue="添加客户" }
        assertEquals(listOf("添加客户","添加客户","添加客户"),ContactsMemberScope.read(page)!!.map { it.text })
    }
    @Test fun missingOrDuplicateSectionFailsInsteadOfReturningEmpty() {
        val page=captured()
        val header=page.children.single { it.text=="企业通讯录" }
        header.detachFromParent()
        assertNull(ContactsMemberScope.read(page))
        page.add(header); page.add(fakeNode(text="企业通讯录"))
        assertNull(ContactsMemberScope.read(page))
    }
    @Test fun malformedMemberIsNotSilentlyDropped() {
        val page=captured(); val member=names(page)[2]
        (member.parent as FakeExecutorNode).add(fakeNode(text="extra",resId="com.tencent.wework:id/hlo"))
        assertNull(ContactsMemberScope.read(page))
    }
    @Test fun rowsAfterInviteAreOutsideSection() {
        val page=captured()
        page.add(fakeNode(resId="com.tencent.wework:id/lqg",cls=VIEW_GROUP) {
            add(fakeNode(text="outside",resId="com.tencent.wework:id/hlo"))
        })
        assertEquals(3,ContactsMemberScope.read(page)!!.size)
    }
    @Test fun missingSectionInNormalPlanFailsWithoutQueryResult() {
        val world=FriendListWorld(friendPages=listOf(listOf("person")))
        world.contacts.friendList!!.children.first().detachFromParent()
        val sink=RecordingQuerySink()
        val report=CommandRunner(world.driver,world.gate).execute(CommandIntent.GetFriendList(),ExecutorRegistry.of(GetFriendListExecutor(sink)))
        assertEquals(ExecutionStatus.FAILED,report.status)
        assertTrue(sink.results.isEmpty())
        assertEquals(0,world.driver.actionLog.count { it.startsWith("scroll(") })
    }
}
