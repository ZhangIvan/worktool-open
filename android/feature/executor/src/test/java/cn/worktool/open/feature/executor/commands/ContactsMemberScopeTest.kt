package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.fixture.FriendListWorld
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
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
    private fun unreadable(root: UiNode, owner: UiNode, index: Int): UiNode = object : UiNode by root {
        override fun childAt(childIndex: Int): UiNode? =
            if (root === owner && childIndex == index) null
            else root.childAt(childIndex)?.let { unreadable(it, owner, index) }
    }
    @Test fun unreadableMemberDoesNotReturnRemainingMembers() {
        val page = captured()
        val memberRow = ContactsMemberScope.read(page)!!.first().parent!!
        val index = page.children.indexOf(memberRow)
        assertTrue(index >= 0)
        assertNull(ContactsMemberScope.read(unreadable(page, page, index)))
    }
    @Test fun unreadableRowChildDoesNotBecomeSingleLabelShape() {
        val page = captured()
        val row = ContactsMemberScope.read(page)!!.first().parent as FakeExecutorNode
        row.add(fakeNode(text = "unavailable"))
        assertNull(ContactsMemberScope.read(unreadable(page, row, 1)))
    }
    @Test fun incompleteTreeInNormalPlanFailsWithoutScrollingOrEmittingResults() {
        for (missingMember in listOf(true, false)) {
            val world = FriendListWorld(friendPages = listOf(emptyList()))
            val region = world.contacts.friendList!!
            region.children.clear()
            captured().children.toList().forEach { region.add(it) }
            val row = ContactsMemberScope.read(region)!!.first().parent as FakeExecutorNode
            val owner: UiNode
            val index: Int
            if (missingMember) {
                owner = region
                index = region.children.indexOf(row)
            } else {
                row.add(fakeNode(text = "unavailable"))
                owner = row
                index = 1
            }
            val driver = object : UiDriver by world.driver {
                override fun currentRoot(): UiNode? = world.driver.currentRoot()?.let {
                    if (it === world.contacts.screen.root) unreadable(it, owner, index) else it
                }
            }
            val sink = RecordingQuerySink()
            val report = CommandRunner(driver, world.gate).execute(CommandIntent.GetFriendList(), ExecutorRegistry.of(GetFriendListExecutor(sink)))
            assertEquals(ExecutionStatus.FAILED, report.status)
            assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
            assertTrue(sink.results.isEmpty())
            assertEquals(0, world.driver.actionLog.count { it.startsWith("scroll(") })
        }
    }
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

    // —— 富行形状(WeCom 5.0.13(84802) 通讯录首屏实证,session21 uitree-contacts.xml):
    //    lqg[kh5 头像, ic0>ich>hlo 名字, hlp 箭头];名字锚在子树内而非行内唯一直接孩子 ——

    private fun richRow(name: String): FakeExecutorNode = fakeNode(resId="com.tencent.wework:id/lqg",cls=VIEW_GROUP) {
        add(fakeNode(resId="com.tencent.wework:id/kh5",cls="android.widget.ImageView"))
        add(fakeNode(resId="com.tencent.wework:id/ic0",cls=VIEW_GROUP) {
            add(fakeNode(resId="com.tencent.wework:id/ich",cls="android.widget.LinearLayout") {
                add(fakeNode(text=name,resId="com.tencent.wework:id/hlo",cls="android.widget.TextView"))
            })
        })
        add(fakeNode(resId="com.tencent.wework:id/hlp",cls="android.widget.ImageView"))
    }

    @Test fun richRowsReadNamesFromSubtreeAnchor() {
        val page=fakeNode(resId="com.tencent.wework:id/l_8",cls="androidx.recyclerview.widget.RecyclerView") {
            add(fakeNode(text="企业通讯录",cls="android.widget.TextView"))
            add(richRow("哒哒哒"))
            add(richRow("ovan"))
            add(fakeNode(resId="",cls=VIEW_GROUP) {
                add(fakeNode(text="邀请同事",resId="com.tencent.wework:id/mid1Txt",cls="android.widget.TextView"))
            })
        }
        assertEquals(listOf("哒哒哒","ovan"),ContactsMemberScope.read(page)!!.map { it.text })
    }

    @Test fun richRowWithAmbiguousSecondAnchorIsRejected() {
        val page=fakeNode(resId="com.tencent.wework:id/l_8",cls="androidx.recyclerview.widget.RecyclerView") {
            add(fakeNode(text="企业通讯录",cls="android.widget.TextView"))
            add(richRow("哒哒哒"))
            add(fakeNode(resId="com.tencent.wework:id/lqg",cls=VIEW_GROUP) {
                add(fakeNode(resId="com.tencent.wework:id/kh5",cls="android.widget.ImageView"))
                add(fakeNode(resId="com.tencent.wework:id/ic0",cls=VIEW_GROUP) {
                    add(fakeNode(resId="com.tencent.wework:id/ich",cls="android.widget.LinearLayout") {
                        add(fakeNode(text="ova",resId="com.tencent.wework:id/hlo",cls="android.widget.TextView"))
                        add(fakeNode(text="n",resId="com.tencent.wework:id/hlo",cls="android.widget.TextView"))
                    })
                })
            })
        }
        assertNull(ContactsMemberScope.read(page))
    }

    @Test fun richRowWithForeignDirectChildIsRejected() {
        val row=richRow("哒哒哒")
        row.add(fakeNode(text="unknown",cls="android.widget.TextView"))
        val page=fakeNode(resId="com.tencent.wework:id/l_8",cls="androidx.recyclerview.widget.RecyclerView") {
            add(fakeNode(text="企业通讯录",cls="android.widget.TextView"))
            add(row)
        }
        assertNull(ContactsMemberScope.read(page))
    }
}
