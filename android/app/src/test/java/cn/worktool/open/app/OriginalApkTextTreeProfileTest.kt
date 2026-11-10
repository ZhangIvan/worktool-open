package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.core.accessibility.tree.NodeRect
import cn.worktool.open.core.accessibility.event.AccessibilityEventSnapshot
import org.junit.Assert.*
import org.junit.Test

class OriginalApkTextTreeProfileTest {
    private class Node(override val className:String,override val text:String?=null,val children:MutableList<Node> = mutableListOf()):UiNode {
        override val packageName="com.tencent.wework"
        override val windowId=7
        override val contentDescription:String?=null
        override val viewIdResourceName:String?=null
        override val isClickable=false;override val isScrollable=false;override val isEditable=false
        override val childCount get()=children.size
        override val bounds=NodeRect(0,0,10,10)
        override val parent:UiNode?=null
        override fun childAt(index:Int):UiNode?=children.getOrNull(index)
        override fun performAction(action:Int,textArgument:String?):Boolean=error("Parser must never act")
    }
    private fun node(cls:String,vararg children:Node)=Node(cls,children=children.toMutableList())
    private fun tree(content:String="synthetic-text",loading:Boolean=false,outgoing:Boolean=false):Node {
        val sender=node("android.view.ViewGroup",Node("android.widget.TextView","synthetic-sender"))
        val body=node("android.widget.RelativeLayout",Node("android.widget.TextView",content))
        if(loading)body.children+=Node("android.widget.ProgressBar")
        val outer=node("android.widget.RelativeLayout",Node(if(outgoing)"android.widget.TextView" else "android.widget.ImageView"),node("android.widget.FrameLayout",body))
        val row=node("android.widget.FrameLayout",sender,outer)
        return node("android.widget.FrameLayout",node("android.widget.ListView",row))
    }
    private fun event()=AccessibilityEventSnapshot(2048,"com.tencent.wework","MessageListActivity",listOf("ignored-notification-text"),1,7)
    private val identity=MessageCalibrationIdentity("synthetic",1,"a".repeat(64))
    @Test fun emptyPageCannotGenerateEmpty101() {
        val factory=MessageCollectionProfiles(listOf(ApprovedMessageTextProfile(identity) { VerifiedRoom("synthetic-room",1) }))
        val extractor=factory.create(identity) { node("android.widget.FrameLayout",node("android.widget.ListView")) }!!
        var sent=0
        val gate=ContinuousMessageCollection(extractor,{1},{_,_->sent++;true})
        gate.onAccessibilityEvent(event())
        assertEquals(0,sent)
    }
    @Test fun receivedPureTextUsesOriginalFieldDirectionAndFeatures() {
        val result=OriginalApkTextTreeProfile.parse(tree()).single()
        assertEquals(0,result.sender);assertEquals(1,result.textType)
        assertEquals(listOf("synthetic-sender"),result.nameList)
        assertEquals(2,result.itemMessageList!!.single().feature)
        assertEquals("synthetic-text",result.itemMessageList!!.single().text)
    }
    @Test fun loadingOutgoingAndUnparsedBodyAreRejectedWithoutActions() {
        for(root in listOf(tree(loading=true),tree(outgoing=true),tree(content="解析中")))
            assertTrue(runCatching { OriginalApkTextTreeProfile.parse(root) }.isFailure)
    }
    @Test fun actualFactoryClosedProfileDoesNotCaptureAndExactApprovedFixtureUsesSameConsumer() {
        var captures=0
        assertNull(MessageCollectionProfiles(emptyList()).create(identity) { captures++;tree() })
        assertEquals(0,captures)
        val factory=MessageCollectionProfiles(listOf(ApprovedMessageTextProfile(identity) { VerifiedRoom("synthetic-room",1) }))
        assertNull(factory.create(identity.copy(versionCode=2)) { captures++;tree() })
        assertNull(factory.create(identity.copy(assetSha256="b".repeat(64))) { captures++;tree() })
        val extractor=factory.create(identity) { captures++;tree() }!!
        var sent=0
        val gate=ContinuousMessageCollection(extractor,{1},{_,bean ->
            sent++;assertEquals(101,bean.type);assertEquals("synthetic-text",bean.subMessageList!!.single().itemMessageList!!.single().text);true
        })
        gate.onAccessibilityEvent(event());assertEquals(1,sent);assertEquals(2,captures)
        gate.close();gate.onAccessibilityEvent(event());assertEquals(1,sent)
    }
    @Test fun eventOriginWindowAndChangedRoomRejectBody() {
        val factory=MessageCollectionProfiles(listOf(ApprovedMessageTextProfile(identity) { VerifiedRoom("synthetic-room",1) }))
        val extractor=factory.create(identity) { tree() }!!
        assertTrue(runCatching { extractor.extract(event().copy(windowId=8)) }.isFailure)
        var read=0
        val changed=MessageCollectionProfiles(listOf(ApprovedMessageTextProfile(identity) { VerifiedRoom("room-${read++}",1) })).create(identity) { tree() }!!
        assertTrue(runCatching { changed.extract(event()) }.isFailure)
    }
}
