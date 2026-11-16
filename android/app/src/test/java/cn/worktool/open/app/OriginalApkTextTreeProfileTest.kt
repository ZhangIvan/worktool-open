package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.core.accessibility.tree.NodeRect
import cn.worktool.open.core.accessibility.event.AccessibilityEventSnapshot
import org.junit.Assert.*
import org.junit.Test
import cn.worktool.open.core.protocol.WeworkMessageBeanSerializer
import kotlinx.serialization.json.*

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
    private fun tree(content:String="synthetic-text",loading:Boolean=false,outgoing:Boolean=false,senderText:String="synthetic-sender",headers:List<String> = emptyList()):Node {
        val sender=node("android.view.ViewGroup",Node("android.widget.TextView",senderText))
        val body=node("android.widget.RelativeLayout",Node("android.widget.TextView",content))
        if(loading)body.children+=Node("android.widget.ProgressBar")
        val outer=node("android.widget.RelativeLayout",Node(if(outgoing)"android.widget.TextView" else "android.widget.ImageView"),node("android.widget.FrameLayout",body))
        val row=node("android.widget.FrameLayout",sender,outer)
        if(headers.isNotEmpty())row.children+=Node("android.widget.LinearLayout",children=headers.map { Node("android.widget.TextView",it) }.toMutableList())
        return node("android.widget.FrameLayout",node("android.widget.ListView",row))
    }
    private fun event()=AccessibilityEventSnapshot(2048,"com.tencent.wework","MessageListActivity",listOf("ignored-notification-text"),1,7)
    private val review="synthetic-reviewed-page-and-room-evidence".toByteArray()
    private val identity=MessageCalibrationIdentity("synthetic",1,"a".repeat(64))
    private fun profile(room:()->VerifiedRoom={VerifiedRoom("synthetic-room",1)})=ApprovedMessageTextProfile(
        identity,MessageCaptureApproval("synthetic-profile",MessageCollectionProfiles.sha256(review),
            "b".repeat(64),"c".repeat(64),"synthetic-room",1,0,Long.MAX_VALUE,
            "display_title_class",true,true),{true}) { root ->
        val rows = (root as Node).children.singleOrNull()?.children.orEmpty().toList()
        RoomReadResult.Verified(room(), rows)
    }
    @Test fun emptyPageCannotGenerateEmpty101() {
        val factory=MessageCollectionProfiles(listOf(profile()))
        val extractor=factory.createWithTestRoots(identity,review) { node("android.widget.FrameLayout",node("android.widget.ListView")) }!!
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
        assertNull(MessageCollectionProfiles(emptyList()).createWithTestRoots(identity,review) { captures++;tree() })
        assertEquals(0,captures)
        val factory=MessageCollectionProfiles(listOf(profile()))
        assertNull(factory.createWithTestRoots(identity.copy(versionCode=2),review) { captures++;tree() })
        assertNull(factory.createWithTestRoots(identity.copy(assetSha256="b".repeat(64)),review) { captures++;tree() })
        val extractor=factory.createWithTestRoots(identity,review) { captures++;tree() }!!
        var sent=0
        val gate=ContinuousMessageCollection(extractor,{1},{_,bean ->
            sent++;assertEquals(101,bean.type);assertNull(bean.subMessageList);assertEquals("synthetic-text",bean.extras.getValue("messageList").jsonArray.single().jsonObject.getValue("itemMessageList").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content);true
        })
        gate.onAccessibilityEvent(event());assertEquals(1,sent);assertEquals(2,captures)
        gate.close();gate.onAccessibilityEvent(event());assertEquals(1,sent)
    }
    @Test fun eventOriginWindowAndChangedRoomRejectBody() {
        val factory=MessageCollectionProfiles(listOf(profile()))
        val extractor=factory.createWithTestRoots(identity,review) { tree() }!!
        assertTrue(runCatching { extractor.extract(event().copy(windowId=8)) }.isFailure)
        var read=0
        val changed=MessageCollectionProfiles(listOf(profile { VerifiedRoom(if(read++==0)"synthetic-room" else "changed-room",1) })).createWithTestRoots(identity,review) { tree() }!!
        assertTrue(runCatching { changed.extract(event()) }.isFailure)
    }
    internal fun actualProducerBean()=MessageCollectionProfiles(listOf(profile()),{1793664000000L})
        .createWithTestRoots(identity,review) { tree() }!!.extract(event()).single()
    @Test fun actualFactorySerializerFixtureMatchesOriginalOuterFieldsAndCaptureExtension() {
        val bean=actualProducerBean()
        val bytes=Json.encodeToString(WeworkMessageBeanSerializer,bean)
        assertEquals(459,bytes.toByteArray(Charsets.UTF_8).size)
        assertEquals("a6975aec32ca8249d8ab5c40adcb36313fcb56bbb149d16d6ade859fbbdf258b",
            MessageCollectionProfiles.sha256(bytes.toByteArray(Charsets.UTF_8)))
        val obj=Json.parseToJsonElement(bytes).jsonObject
        assertEquals(setOf("type","roomType","titleList","messageList","capture"),obj.keys)
        assertEquals("synthetic-room",obj.getValue("titleList").jsonArray.single().jsonPrimitive.content)
        assertEquals("display_title_class",obj.getValue("capture").jsonObject.getValue("scopeKind").jsonPrimitive.content)
        assertEquals("synthetic(1)",obj.getValue("capture").jsonObject.getValue("appVersion").jsonPrimitive.content)
        assertEquals(1793664000000L,obj.getValue("capture").jsonObject.getValue("observedAt").jsonPrimitive.long)
        assertEquals(0,obj.getValue("messageList").jsonArray.single().jsonObject.getValue("sender").jsonPrimitive.int)
        assertEquals(bytes,Json.encodeToString(WeworkMessageBeanSerializer,Json.decodeFromString(WeworkMessageBeanSerializer,bytes)))
        val file=java.io.File("build/contract-fixtures/capture101-actual-producer.json")
        file.parentFile.mkdirs();file.writeText(bytes,Charsets.UTF_8)
    }
    @Test fun missingEvidenceOrMissingScopeOptInCannotActivate() {
        val base=profile()
        var reads=0
        assertNull(MessageCollectionProfiles(listOf(base)).createWithTestRoots(identity) { reads++;tree() })
        assertNull(MessageCollectionProfiles(listOf(base)).createWithTestRoots(identity,"wrong".toByteArray()) { reads++;tree() })
        for(a in listOf(base.approval.copy(allowVisibleSnapshots=false),base.approval.copy(allowSameTitleRooms=false),
            base.approval.copy(scopeKind="unique_identity"),base.approval.copy(expiresAt=100))) {
            val ex=MessageCollectionProfiles(listOf(base.copy(approval=a)),{100L}).createWithTestRoots(identity,review) { reads++;tree() }!!
            assertTrue(ex.extract(event()).isEmpty())
        }
        assertEquals(0,reads)
    }
    @Test fun wrongTitleOrRevokedAuthorizationStopsBeforeBodyTraversal() {
        // A malformed root would throw in the parser; wrong title returns without traversing it.
        val base=profile { VerifiedRoom("another-title",1) }
        val ex=MessageCollectionProfiles(listOf(base)).createWithTestRoots(identity,review) { Node("unparseable") }!!
        assertTrue(ex.extract(event()).isEmpty())
        var current=true;var reads=0
        val revoked=MessageCollectionProfiles(listOf(profile().copy(authorizationCurrent={current})))
            .createWithTestRoots(identity,review) { reads++;tree() }!!
        current=false;assertTrue(revoked.extract(event()).isEmpty());assertEquals(0,reads)
    }

    @Test fun invalidRoomTypeAndOversizedUtf8ScopeRejectBeforeCapture() {
        val base=profile();var captures=0
        for(a in listOf(base.approval.copy(roomType=0),base.approval.copy(roomType=5),
            base.approval.copy(roomType=99),base.approval.copy(title="中".repeat(342)))) {
            assertNull(MessageCollectionProfiles(listOf(base.copy(approval=a))).createWithTestRoots(identity,review) { captures++;tree() })
        }
        val tooLong=identity.copy(versionName="中".repeat(43))
        assertNull(MessageCollectionProfiles(listOf(base.copy(identity=tooLong))).createWithTestRoots(tooLong,review) { captures++;tree() })
        assertEquals(0,captures)
        for(type in 1..4) {
            assertNotNull(MessageCollectionProfiles(listOf(base.copy(approval=base.approval.copy(roomType=type))))
                .createWithTestRoots(identity,review) { captures++;tree() })
        }
        assertEquals(0,captures)
    }
    @Test fun chineseNameBoundaryAndHeaderCountAreCheckedBeforeEmission() {
        fun output(root:Node)=MessageCollectionProfiles(listOf(profile())).createWithTestRoots(identity,review) { root }!!.extract(event())
        assertEquals(1,output(tree(senderText="中".repeat(1365))).size)
        assertTrue(runCatching { output(tree(senderText="中".repeat(1366))) }.isFailure)
        assertEquals(1,output(tree(headers=List(16){"header"})).size)
        assertTrue(runCatching { output(tree(headers=List(17){"header"})) }.isFailure)
        assertTrue(runCatching { output(tree(headers=listOf("中".repeat(10923)))) }.isFailure)
    }
    @Test fun totalWireAndCanonicalEscapingBudgetRejectWithoutPartialSending() {
        fun manyRows(content:String,count:Int):Node {
            val root=tree(content=content)
            val list=root.children.single()
            val row=list.children.single()
            repeat(count-1) { list.children+=row }
            return root
        }
        // Individually legal rows exceed either raw total, or Go canonical HTML escaping budget.
        for(root in listOf(manyRows("中".repeat(8192),6),manyRows("<".repeat(8192),3))) {
            var sent=0
            val extractor=MessageCollectionProfiles(listOf(profile())).createWithTestRoots(identity,review) { root }!!
            val gate=ContinuousMessageCollection(extractor,{1},{_,_->sent++;true})
            gate.onAccessibilityEvent(event());assertEquals(0,sent)
            assertTrue(runCatching { extractor.extract(event()) }.isFailure)
        }
    }

}
