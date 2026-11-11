package cn.worktool.open.app

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

class BackgroundPreparationTest {
    @Test fun blockedStorageDoesNotBlockCallerOrDuplicatePreparation() {
        val worker=Executors.newSingleThreadExecutor()
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val dispatched=CountDownLatch(1)
        var callback:(()->Unit)?=null
        var value:String?=null
        val loader=BackgroundPreparation<String>(worker) { callback=it;dispatched.countDown() }
        try {
            val caller=Thread.currentThread()
            assertTrue(loader.start({assertNotSame(caller,Thread.currentThread());entered.countDown();release.await();"ready"}) {value=it.getOrThrow()})
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            assertFalse(loader.start({error("duplicate read")}) {error("duplicate callback")})
            assertNull(value)
            release.countDown();assertTrue(dispatched.await(2,TimeUnit.SECONDS))
            assertNull(value);callback!!();assertEquals("ready",value)
        } finally { release.countDown();worker.shutdownNow() }
    }
    @Test fun storageFailureAndExecutorRejectionRemainExplicitlyRetryable() {
        var rejected=true
        val executor=Executor { if(rejected)throw RejectedExecutionException() else it.run() }
        val loader=BackgroundPreparation<String>(executor) {it()}
        var last:Result<String>?=null
        assertTrue(loader.start({"not read"}) {last=it})
        assertTrue(last!!.exceptionOrNull() is RejectedExecutionException)
        rejected=false
        loader.start({error("storage corrupt")}) {last=it}
        assertTrue(last!!.isFailure)
        loader.start({"original settings"}) {last=it}
        assertEquals("original settings",last!!.getOrThrow())
    }
    @Test fun destroyedActivityCannotConsumeAlreadyDispatchedResult() {
        var callback:(()->Unit)?=null
        val loader=BackgroundPreparation<String>(Executor {it.run()}) {callback=it}
        loader.start({"ready"}) {error("destroyed Activity must not bind or route")}
        loader.close();callback!!()
        assertFalse(loader.start({"new"}) {error("closed")})
    }
}
