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
        return javaClass.getResourceAsStream("/contacts-5.0.13-redacted.xml")!!.use {
            convert(DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it).documentElement)
        }
    }
    private fun names(root: FakeExecutorNode) = WeworkScreenRules().findAll(root, WeworkSelectorIds.CONTACT_LIST_ITEM)
    @Test fun capturedPageExcludesShortcutsThroughNormal502Plan() {
        val world=FriendListWorld(friendPages=listOf(emptyList()))
        val region=world.contacts.friendList!!
        captured().children.toList().forEach { region.add(it) }
        val sink=RecordingQuerySink()
        val report=CommandRunner(world.driver,world.gate).execute(CommandIntent.GetFriendList(),ExecutorRegistry.of(GetFriendListExecutor(sink)))
        assertEquals(ExecutionStatus.SUCCEEDED,report.status)
        assertEquals(listOf("member-1","member-2","member-3"),(sink.results.single().second as QueryResult.FriendList).friends)
        assertEquals(1,world.driver.actionLog.count { it.startsWith("scroll(") })
    }
    @Test fun sameNamesAndShortcutLikePersonNamesArePreserved() {
        val page=captured()
        val members=names(page).filter(ContactsMemberScope::includes)
        members.forEach { (it as FakeExecutorNode).textValue="添加客户" }
        assertEquals(listOf("添加客户","添加客户","添加客户"),names(page).filter(ContactsMemberScope::includes).map { it.text })
    }
    @Test fun markerInAnotherRowOrNestedUnderWrongParentDoesNotQualify() {
        val page=captured()
        val all=names(page)
        assertEquals(5,all.size)
        assertFalse(ContactsMemberScope.includes(all[0]))
        assertFalse(ContactsMemberScope.includes(all[1]))
        val member=all[2]
        val body=member.parent!!.parent as FakeExecutorNode
        val marker=body.children.single { it.viewIdResourceName!!.endsWith("/hlp") }
        marker.detachFromParent()
        (member.parent as FakeExecutorNode).add(marker)
        assertFalse(ContactsMemberScope.includes(member))
    }
    @Test fun unknownOrAmbiguousShapeIsNotTreatedAsPerson() {
        val page=captured(); val member=names(page)[2]
        (member.parent as FakeExecutorNode).add(fakeNode(text="extra",resId="com.tencent.wework:id/hlo"))
        assertFalse(ContactsMemberScope.includes(member))
        val other=names(page).last()
        (other.parent!!.parent!!.parent as FakeExecutorNode).detachFromParent()
        assertFalse(ContactsMemberScope.includes(other))
    }
}
