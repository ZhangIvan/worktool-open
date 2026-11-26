package cn.worktool.open.app.lab

import org.junit.Assert.*
import org.junit.Test

class LabStructureProbeCoreTest {
    private class Node(
        override val packageName:String?="com.tencent.wework",override val windowId:Int=7,
        override val className:String?="android.widget.TextView",override val resourceId:String?="com.tencent.wework:id/row",
        val children:MutableList<Node> = mutableListOf(),private val length:Int=9,
    ):StructureProbeNode {
        var textReads=0
        override val bounds=listOf(0,0,20,30)
        override val childCount get()=children.size
        override val clickable=false;override val checked=true;override val editable=false
        override val textLength get():Int {textReads++;return length}
        override fun child(index:Int)=children.getOrNull(index)
    }
    private fun snapshot(node:Node,clock:()->Long={0},current:()->Boolean={true})=LabStructureProbeCore.snapshot(node,7,clock,current,0)
    private fun rejected(code:String,run:()->Unit) {
        val error=runCatching(run).exceptionOrNull();assertTrue(error is StructureProbeRejected)
        assertEquals(code,(error as StructureProbeRejected).code)
    }
    @Test fun onlyStructuralMetadataAndLengthAreReturnedWithoutTextOrHashPort() {
        val root=Node(children= mutableListOf(Node(length=3)))
        val result=snapshot(root)
        assertEquals(2,result.lines().filter { it.isNotEmpty() }.size)
        assertTrue(result.contains("|false|true|false|9"))
        assertTrue(snapshot(Node(resourceId="android:id/content")).contains("android:id/content"))
        assertFalse(result.contains("sha"));assertFalse(result.contains("description"))
        val accessors=StructureProbeNode::class.java.methods.map { it.name }
        assertFalse(accessors.contains("getText"));assertFalse(accessors.contains("getContentDescription"));assertFalse(accessors.contains("performAction"))
    }
    @Test fun foreignPackageWindowAndUnsafeMetadataFailBeforeTextLength() {
        for(node in listOf(Node(packageName="synthetic.other"),Node(windowId=8))) {
            rejected("WINDOW_CHANGED"){snapshot(node)};assertEquals(0,node.textReads)
        }
        val unsafe=Node(resourceId="private message text")
        rejected("UNSAFE_METADATA"){snapshot(unsafe)};assertEquals(0,unsafe.textReads)
    }
    @Test fun depthCountBytesAndElapsedBudgetsRejectRatherThanTruncate() {
        // 真实群聊页深度 21（根=0）：必须能走完（2026-11-26 真机实证，旧上限 20 一进会话页就拒绝）
        val real=Node();var realAt=real;repeat(21){val next=Node();realAt.children+=next;realAt=next}
        org.junit.Assert.assertEquals(22,snapshot(real).lineSequence().count{it.isNotEmpty()})
        val deep=Node();var at=deep;repeat(LabStructureProbeCore.MAX_DEPTH + 1){val next=Node();at.children+=next;at=next}
        rejected("TREE_BUDGET"){snapshot(deep)}
        val wide=Node(children=MutableList(6){Node(children=MutableList(200){Node()})})
        rejected("TREE_BUDGET"){snapshot(wide)}
        val huge=Node(children=MutableList(4){Node(children=MutableList(200){
            Node(className="A".repeat(160),resourceId="com.tencent.wework:id/"+"a".repeat(128))
        })})
        rejected("BYTE_BUDGET"){snapshot(huge)}
        rejected("TIME_BUDGET"){snapshot(Node(),{2001})}
        rejected("TEXT_LENGTH_BUDGET"){snapshot(Node(length=1048577))}
    }
    @Test fun finishDeadlineDoesNotDependOnWatchdogScheduling() {
        assertFalse(structureProbeDeadlineExpired(100,2100))
        assertTrue(structureProbeDeadlineExpired(100,2101))
        assertTrue(structureProbeDeadlineExpired(100,99))
    }
    @Test fun generationChangeStopsTraversalAndCannotReturnPartialSuccess() {
        var checks=0;val root=Node(children=mutableListOf(Node(),Node()))
        rejected("SUPERSEDED"){snapshot(root,current={++checks<4})}
    }
    @Test fun cooldownSurvivesSameBootRestoreAndBusyTimeoutDoesNotReleaseBlockedWorker() {
        var clock=100L;val gate=StructureProbeGate({clock})
        val first=gate.begin(true);assertTrue(first.accepted)
        val busy=gate.begin(true);assertFalse(busy.accepted);assertEquals("BUSY",busy.code);assertFalse(gate.current(first))
        gate.finish(first);assertEquals("COOLDOWN",gate.begin(true).code)
        clock=30100;val next=gate.begin(true);assertTrue(next.accepted)
        gate.expire(next);assertFalse(gate.current(next));clock+=30000
        assertEquals("BUSY",gate.begin(true).code) // timeout does not imply Binder stopped
        gate.finish(next);assertTrue(gate.begin(true).accepted)
        val restored=StructureProbeGate({1000},100)
        assertEquals("COOLDOWN",restored.begin(true).code)
        val invalid=StructureProbeGate({0}).begin(false);assertEquals("INVALID_REQUEST",invalid.code)
    }
}
