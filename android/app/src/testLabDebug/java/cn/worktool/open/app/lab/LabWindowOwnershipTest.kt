package cn.worktool.open.app.lab

import org.junit.Assert.*
import org.junit.Test

class LabWindowOwnershipTest {
    private class Window(var value:OwnershipWindowFacts, var root:OwnershipRootFacts? = OwnershipRootFacts(value.id,"com.tencent.wework")):OwnershipWindow {
        var roots=0;var fail=false;var after:OwnershipWindowFacts?=null;var metadataFail=false
        override fun facts():OwnershipWindowFacts { if(metadataFail)error("PRIVATE_METADATA"); return value }
        override fun currentFacts():OwnershipWindowFacts? = after ?: value
        override fun rootFacts():OwnershipRootFacts? { roots++;if(fail)error("PRIVATE_EXCEPTION");return root }
    }
    private fun window(id:Int,pkg:String?="com.tencent.wework",application:Boolean=true)=Window(OwnershipWindowFacts(id,application,id==1,id==1),OwnershipRootFacts(id,pkg))
    @Test fun observesExtraOwnerButNeverReadsNonApplicationRoots() {
        val a=window(1);val b=window(2,"com.example.overlay");val c=window(3,application=false).apply{fail=true};val d=window(4,application=false).apply{fail=true}
        val report=LabWindowOwnership.inspect(listOf(a,b,c,d),1,{})
        assertTrue(report.ownersComplete);assertEquals(4,report.sampled)
        assertEquals(OwnershipClass.TARGET,report.rows[0].owner);assertEquals(true,report.rows[0].matchesActiveRoot)
        assertEquals(OwnershipClass.OTHER,report.rows[1].owner);assertEquals("com.example.overlay",report.rows[1].privatePackageName)
        assertEquals(false,report.rows[1].matchesActiveRoot);assertEquals(0,c.roots+d.roots)
    }
    @Test fun secondTargetWindowRemainsASecondWindowNotAnAcceptanceDecision() {
        val report=LabWindowOwnership.inspect(listOf(window(1),window(2)),1,{})
        assertEquals(2,report.rows.count{it.owner==OwnershipClass.TARGET})
        assertEquals(2,report.rows.size)
    }
    @Test fun mismatchChangeAndDuplicateNeverPublishPackage() {
        val mismatch=window(1).apply{root=OwnershipRootFacts(8,"private.app")}
        val changed=window(2).apply{after=value.copy(focused=true)}
        val dup1=window(3);val dup2=window(3)
        val report=LabWindowOwnership.inspect(listOf(mismatch,changed,dup1,dup2),1,{})
        assertEquals(listOf(OwnershipState.ROOT_ID_MISMATCH,OwnershipState.WINDOW_CHANGED,OwnershipState.DUPLICATE_ID,OwnershipState.DUPLICATE_ID),report.rows.map{it.state})
        assertTrue(report.rows.all{it.privatePackageName==null});assertEquals(0,dup1.roots+dup2.roots);assertFalse(report.ownersComplete)
    }
    @Test fun rootFailuresMissingAndInvalidPackagesRemainDistinct() {
        val failed=window(1).apply{fail=true};val missing=window(2).apply{root=null};val noPackage=window(3,null)
        val invalid=window(4,"private\ntext");val oversized=window(5,"x".repeat(256));val unknownId=window(-1)
        val report=LabWindowOwnership.inspect(listOf(failed,missing,noPackage,invalid,oversized,unknownId),null,{})
        assertEquals(listOf(OwnershipState.ROOT_READ_FAILED,OwnershipState.ROOT_MISSING,OwnershipState.PACKAGE_MISSING,OwnershipState.PACKAGE_INVALID,OwnershipState.PACKAGE_INVALID,OwnershipState.UNKNOWN_ID),report.rows.map{it.state})
        assertTrue(report.rows.all{it.privatePackageName==null});assertFalse(report.toString().contains("PRIVATE_EXCEPTION"));assertEquals(0,unknownId.roots)
    }
    @Test fun rootAndWindowBudgetsAreExplicitAndNeverPretendComplete() {
        val windows=(1..40).map{window(it)};val report=LabWindowOwnership.inspect(windows,1,{})
        assertEquals(32,report.sampled);assertEquals(8,windows.sumOf{it.roots});assertFalse(report.enumerationComplete);assertFalse(report.ownersComplete)
        assertEquals(24,report.rows.count{it.state==OwnershipState.ROOT_LIMIT})
    }
    @Test fun deadlineAfterRootReadIsNotSwallowed() {
        val window=window(1);var budgets=0
        val result=runCatching { LabWindowOwnership.inspect(listOf(window),1,{if(++budgets==4)throw IllegalStateException("expired")}) }
        assertTrue(result.isFailure);assertEquals(1,window.roots)
    }
    @Test fun metadataFailureCannotClaimCompleteOwnership() {
        val w=window(1).apply{metadataFail=true};val report=LabWindowOwnership.inspect(listOf(w),1,{})
        assertEquals(OwnershipState.METADATA_UNAVAILABLE,report.rows.single().state);assertEquals(0,w.roots);assertFalse(report.enumerationComplete)
    }
    @Test fun movedOrRelayeredWindowDoesNotPublishOwnership() {
        val moved=window(1).apply { after=value.copy(bounds=listOf(0,0,20,20)) }
        val relayered=window(2).apply { after=value.copy(layer=9) }
        val report=LabWindowOwnership.inspect(listOf(moved,relayered),1,{})
        assertTrue(report.rows.all {it.state==OwnershipState.WINDOW_CHANGED && it.privatePackageName==null})
    }
    @Test fun knownOwnersAreClosedClassesNotApplicationTitles() {
        val report=LabWindowOwnership.inspect(listOf(window(1,"cn.worktool.open.lab"),window(2,"com.android.systemui")),1,{})
        assertEquals(listOf(OwnershipClass.THIS_LAB,OwnershipClass.SYSTEM_UI),report.rows.map{it.owner})
    }
}
