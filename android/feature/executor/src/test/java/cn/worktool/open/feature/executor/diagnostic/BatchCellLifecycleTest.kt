package cn.worktool.open.feature.executor.diagnostic

import cn.worktool.open.feature.executor.commands.*
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.*
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.diagnostic.TerminalDetailsCandidate as C
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class BatchCellLifecycleTest {
    private val intent = CommandIntent.SendBatchText(listOf("A"),listOf("t1","t2"))
    private fun collector() = BatchCellCollector(C.plan(intent)!!)
    private fun registry(plan: ExecutionPlan) = ExecutorRegistry.of(object : CommandExecutor {
        override val commandType=238
        override fun riskLevel(intent: CommandIntent)=RiskLevel.L1
        override fun buildPlan(intent: CommandIntent)=plan
    })
    private fun plan(c: BatchCellCollector, action: () -> StepOutcome, cleanup: (() -> Unit)?=null) =
        ExecutionPlan(238,RiskLevel.L1,"","",listOf(PlanStep("cell",""){action()}),cleanup=cleanup,batchCellCollector=c)
    private fun state(snapshot: BatchCellSnapshot?, index: Int=0) = snapshot!!.observations[index].state
    private fun driver(): FakeUiDriver {
        val home=HomeFixture(conversations=listOf("A")); val chat=ChatFixture(title="A")
        return FakeUiDriver().apply {
            show(home.screen)
            onClick(home.screen,home.conversationNodes.getValue("A")){push(chat.screen)}
            onClick(chat.screen,chat.sendNode!!){chat.commitInputAsMessage()}
        }
    }
    @Test fun sameExecutorRepeatedExecuteUsesFreshPlanAndImmutableSnapshots() {
        val sink=RecordingBatchSink(); val reg=ExecutorRegistry.of(SendBatchTextExecutor(sink))
        val first=CommandRunner(driver(),FakePauseGate()).execute(intent,reg).batchCellSnapshot!!
        val before=first.toCandidateDetails().toString()
        val second=CommandRunner(driver(),FakePauseGate(paused=true)).execute(intent,reg).batchCellSnapshot!!
        assertEquals(C.State.LOCAL_COMPLETED,state(first)); assertEquals(C.State.UNKNOWN,state(second))
        assertNotSame(first,second);assertEquals(before,first.toCandidateDetails().toString())
        try { (first.observations as MutableList).clear(); fail("must be immutable") } catch (_: UnsupportedOperationException) {}
    }
    @Test fun sameActualPlanReuseDoesNotReturnOldSnapshotOrSkipOriginalActions() {
        val sink=RecordingBatchSink();val original=SendBatchTextExecutor(sink).buildPlan(intent);val reg=registry(original)
        val one=driver();val first=CommandRunner(one,FakePauseGate()).execute(intent,reg)
        val before=first.batchCellSnapshot!!.toCandidateDetails().toString()
        val two=driver();val second=CommandRunner(two,FakePauseGate()).execute(intent,reg)
        assertNull(second.batchCellSnapshot);assertEquals(one.actionLog,two.actionLog)
        assertEquals(before,first.batchCellSnapshot!!.toCandidateDetails().toString())
    }
    @Test fun reentrantSamePlanCannotWriteIntoOuterLease() {
        val c=collector();var nested=false;var calls=0;var inner:ExecutionReport?=null
        lateinit var reg:ExecutorRegistry
        val p=plan(c,{
            calls++
            if (!nested) { nested=true;inner=CommandRunner(FakeUiDriver(),FakePauseGate()).execute(intent,reg)
                c.enter(0,0);c.returned(0,0,StepOutcome.Success)
            } else {c.enter(0,1);c.returned(0,1,StepOutcome.Success)}
            StepOutcome.Success
        });reg=registry(p)
        val outer=CommandRunner(FakeUiDriver(),FakePauseGate()).execute(intent,reg)
        assertEquals(2,calls);assertNull(inner!!.batchCellSnapshot)
        assertEquals(C.State.LOCAL_COMPLETED,state(outer.batchCellSnapshot));assertEquals(C.State.UNKNOWN,state(outer.batchCellSnapshot,1))
    }
    @Test fun concurrentSamePlanAndLateDifferentThreadCannotBorrowLease() {
        val c=collector();val started=CountDownLatch(1);val finish=CountDownLatch(1)
        val p=plan(c,{
            if(Thread.currentThread().name=="observer-owner") {
                started.countDown();assertTrue(finish.await(5,TimeUnit.SECONDS))
                c.enter(0,0);c.returned(0,0,StepOutcome.Success)
            } else { c.enter(0,1);c.returned(0,1,StepOutcome.Success) }
            StepOutcome.Success
        });val reg=registry(p);val result=AtomicReference<ExecutionReport>();val failure=AtomicReference<Throwable>()
        val thread=Thread({try{result.set(CommandRunner(FakeUiDriver(),FakePauseGate()).execute(intent,reg))}catch(t:Throwable){failure.set(t)}},"observer-owner")
        thread.start();assertTrue(started.await(5,TimeUnit.SECONDS))
        try {assertNull(CommandRunner(FakeUiDriver(),FakePauseGate()).execute(intent,reg).batchCellSnapshot)} finally {finish.countDown()}
        thread.join(5000);assertFalse(thread.isAlive);assertNull(failure.get())
        val snapshot=result.get().batchCellSnapshot!!;val before=snapshot.toCandidateDetails().toString()
        val late=Thread{c.enter(0,1);c.returned(0,1,StepOutcome.Success)};late.start();late.join(5000)
        assertEquals(C.State.LOCAL_COMPLETED,state(snapshot));assertEquals(C.State.UNKNOWN,state(snapshot,1))
        assertEquals(before,snapshot.toCandidateDetails().toString())
    }
    @Test fun observerFaultBeforeOrAfterOperationNeverChangesActionOrResult() {
        for (fault in listOf("enter","returned","skip","seal","claim")) {
            val c=object:BatchCellCollector(C.plan(intent)!!) {
                override fun enter(target:Int,unit:Int){if(fault=="enter")error("observer");super.enter(target,unit)}
                override fun returned(target:Int,unit:Int,outcome:StepOutcome){if(fault=="returned")error("observer");super.returned(target,unit,outcome)}
                override fun skipped(target:Int,unit:Int,errorCode:Int){if(fault=="skip")error("observer");super.skipped(target,unit,errorCode)}
                override fun seal(lease:Lease?):BatchCellSnapshot?{if(fault=="seal")error("observer");return super.seal(lease)}
                override fun claim():Lease?{if(fault=="claim")error("observer");return super.claim()}
            }
            var calls=0;val flow=TargetFlow(238,RecordingBatchSink(),c)
            val p=plan(c,{flow.skipObservedCell(0,1,1);flow.observeCell(0,0){calls++;StepOutcome.Success}})
            val report=CommandRunner(FakeUiDriver(),FakePauseGate()).execute(intent,registry(p))
            assertEquals(fault,1,calls);assertEquals(fault,ExecutionStatus.SUCCEEDED,report.status);assertNull(fault,report.batchCellSnapshot)
        }
    }
    @Test fun observerFailureDoesNotMaskOriginalCleanupException() {
        val c=object:BatchCellCollector(C.plan(intent)!!){override fun seal(lease:Lease?):BatchCellSnapshot?=error("observer")}
        val original=IllegalStateException("original cleanup");var cleanups=0
        val p=plan(c,{StepOutcome.Success},{cleanups++;throw original})
        try {CommandRunner(FakeUiDriver(),FakePauseGate()).execute(intent,registry(p));fail("throw expected")}
        catch(t:Throwable){assertSame(original,t)}
        assertEquals(1,cleanups)
    }
    @Test fun earlyExceptionsSealOwnershipAndPreserveOriginalException() {
        for(boundary in listOf("pause","foreground","clock")) {
            val c=collector();var cleanups=0;val p=plan(c,{StepOutcome.Success},{cleanups++})
            val original=IllegalStateException(boundary);val fake=FakeUiDriver();var clockCalls=0
            val driver=object:UiDriver by fake {
                override fun ensureTargetForeground():Boolean {if(boundary=="foreground")throw original;return true}
                override fun nowMillis():Long {clockCalls++;if(boundary=="clock" && clockCalls>1)throw original;return 0}
            }
            val gate=object:PauseManager {
                override fun isPaused():Boolean {if(boundary=="pause")throw original;return false}
                override fun pauseSource():String?=null
            }
            try{CommandRunner(driver,gate).execute(intent,registry(p));fail("throw expected")}
            catch(t:Throwable){assertSame(original,t)}
            assertNull(c.claim());assertEquals(if(boundary=="clock")1 else 0,cleanups)
        }
    }
    @Test fun exceptionClearsScopeAndMissingReturnedObservationIsUnknown() {
        val c=collector();val lease=c.claim()!!
        val original=IllegalArgumentException("action")
        try{c.inScope(lease){c.enter(0,0);throw original}}catch(t:Throwable){assertSame(original,t)}
        c.returned(0,0,StepOutcome.Success) // Out of scope: ignored.
        val snapshot=c.seal(lease)!!;assertEquals(C.State.UNKNOWN,state(snapshot))
        c.inScope(lease){c.returned(0,0,StepOutcome.Success)}
        assertEquals(C.State.UNKNOWN,state(snapshot))
    }
    @Test fun invalidCoordinatesAndInvalidFailureCodeCannotChangeActionOutcome() {
        val c=collector();val lease=c.claim()!!
        c.inScope(lease){c.enter(-1,0);c.skipped(999,0,1);c.enter(0,0);c.returned(0,0,StepOutcome.Failure(-9,"private"))}
        val snapshot=c.seal(lease)!!;assertEquals(2,snapshot.observations.size)
        assertEquals(C.State.UNKNOWN,state(snapshot));assertEquals(0,snapshot.observations[0].errorCode)
    }
    @Test fun overLimitStillExecutesOriginalPlanWithoutObservations() {
        val huge=CommandIntent.SendBatchText(List(257){"A"},listOf("x"))
        val plan=SendBatchTextExecutor(RecordingBatchSink()).buildPlan(huge)
        assertNull(plan.batchCellCollector);assertEquals(257*3+1,plan.steps.size)
    }
    @Test fun scopeSetupAndRestoreFaultsNeverInterceptOrRepeatAction() {
        for (fault in listOf("get","set","restore")) {
            val scope=object:BatchCellCollector.ScopeAccess {
                var value:BatchCellCollector.Lease?=null
                override fun get():BatchCellCollector.Lease? {if(fault=="get")error("scope");return value}
                override fun set(lease:BatchCellCollector.Lease?) {value=lease;if(fault=="set")error("scope")}
                override fun remove(){value=null;if(fault=="restore")error("scope")}
            }
            val c=BatchCellCollector(C.plan(intent)!!,scope);val lease=c.claim()!!;var calls=0
            assertSame(StepOutcome.Success,c.inScope(lease){calls++;StepOutcome.Success})
            assertEquals(1,calls);assertNull(scope.value);assertNull(c.safely{c.seal(lease)})
            val original=IllegalArgumentException("original action")
            try{c.inScope(lease){calls++;throw original};fail("throw expected")}
            catch(t:Throwable){assertSame(original,t)}
            assertEquals(2,calls)
        }
    }
    @Test fun sameExecutorConcurrentNewPlansHaveIndependentRealObservations() {
        val reg=ExecutorRegistry.of(SendBatchTextExecutor(RecordingBatchSink()))
        val go=CountDownLatch(1);val done=CountDownLatch(2);val failure=AtomicReference<Throwable>()
        val results=java.util.Collections.synchronizedList(mutableListOf<ExecutionReport>())
        val workers=(0..1).map { i->Thread {
            try{assertTrue(go.await(5,TimeUnit.SECONDS));results.add(CommandRunner(driver(),FakePauseGate(paused=i==1)).execute(intent,reg))}
            catch(t:Throwable){failure.set(t)}finally{done.countDown()}
        }.also{it.start()} }
        go.countDown();assertTrue(done.await(5,TimeUnit.SECONDS));workers.forEach{it.join(5000)};assertNull(failure.get())
        assertEquals(2,results.size)
        val successful=results.single{it.status==ExecutionStatus.SUCCEEDED}.batchCellSnapshot!!
        val paused=results.single{it.status==ExecutionStatus.PAUSED}.batchCellSnapshot!!
        assertEquals(C.State.LOCAL_COMPLETED,state(successful));assertEquals(C.State.UNKNOWN,state(paused));assertNotSame(successful,paused)
    }

    @Test fun freshScopeRestoreFaultCannotMaskSameInvocationActionException() {
        val original=IllegalArgumentException("original action")
        var restores=0;var calls=0
        val scope=object:BatchCellCollector.ScopeAccess {
            var value:BatchCellCollector.Lease?=null
            override fun get()=value
            override fun set(lease:BatchCellCollector.Lease?){value=lease}
            override fun remove(){restores++;value=null;error("restore fault")}
        }
        val c=BatchCellCollector(C.plan(intent)!!,scope);val lease=c.claim()!!
        try{c.inScope(lease){calls++;throw original};fail("throw expected")}
        catch(t:Throwable){assertSame(original,t)}
        assertEquals(1,calls);assertEquals(1,restores);assertNull(scope.value)
        assertNull(c.safely{c.seal(lease)})
    }

}
