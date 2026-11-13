package cn.worktool.open.app
import cn.worktool.open.core.accessibility.event.AccessibilityEventSnapshot
import cn.worktool.open.core.protocol.WeworkMessageBean
import org.junit.Assert.*
import org.junit.Test

class ContinuousMessageCollectionTest {
    private fun event()=AccessibilityEventSnapshot(2048,"com.tencent.wework",null,listOf("synthetic-private-text"),1)
    @Test fun uncalibratedProductionGateSendsNothingAndDoesNotInspectText() {
        var sends=0;var sessions=0
        val gate=ContinuousMessageCollection(null,{sessions++;1},{_,_->sends++;true})
        repeat(100) { gate.onAccessibilityEvent(event()) }
        assertEquals(0,sends);assertEquals(0,sessions);assertTrue(gate.diagnostic.contains("尚未校准"))
    }
    @Test fun noSessionNoExtractionAndOldObservationNeverReplayedAfterReconnect() {
        var connection: Long?=null;var extracts=0;var sends=0
        val gate=ContinuousMessageCollection(VerifiedMessageExtractor { extracts++;listOf(WeworkMessageBean(type=101)) },{connection},{_,_->sends++;true})
        gate.onAccessibilityEvent(event());assertEquals(0,extracts)
        connection=2;assertEquals(0,sends) // no queue or reconnect flush
        gate.onAccessibilityEvent(event());assertEquals(1,sends)
        gate.close();gate.onAccessibilityEvent(event());assertEquals(1,sends)
    }
    @Test fun connectionChangeDuringExtractionDiscardsObservation() {
        var connection:Long?=1;var sends=0
        val gate=ContinuousMessageCollection(VerifiedMessageExtractor { connection=2;listOf(WeworkMessageBean(type=101)) },{connection},{_,_->sends++;true})
        gate.onAccessibilityEvent(event());assertEquals(0,sends)
    }
    @Test fun productionRuntimeAndServiceActuallyRegisterOnlyClosedProfilePath() {
        val runtime=java.io.File("src/main/java/cn/worktool/open/app/SessionRuntime.kt").readText()
        assertTrue(runtime.contains("messageCollection = MessageCollectionSubscription"))
        assertTrue(runtime.contains("ContinuousMessageCollection(extractor = calibratedExtractor"))
        assertTrue(runtime.contains("MessageCollectionProfiles.production(appContext, authorization=controller::allowed)"))
        val profiles=java.io.File("src/main/java/cn/worktool/open/app/MessageCollectionProfiles.kt").readText()
        assertTrue(profiles.contains("PRODUCTION_APPROVALS=emptyList<ApprovedMessageTextProfile>()"))
        assertTrue(runtime.contains("messageCollection?.stop()"))
        val subscription=java.io.File("src/main/java/cn/worktool/open/app/MessageCollectionSubscription.kt").readText()
        assertTrue(subscription.contains("current.addEventSink(it)"))
        assertTrue(subscription.contains("service?.removeEventSink(it)"))
    }

    // ---- W2G-6：会话在跑时的无障碍失绑用户提示（注入 fake 回调断言事件行）----

    @Test fun unbindNoticeFiresOncePerConnectedToNullTransitionOnly() {
        val notice=A11yUnbindNotice()
        assertFalse("从未连接→空：非失绑，不提示",notice.onConnection(false))
        assertFalse("连接",notice.onConnection(true))
        assertTrue("失绑（非空→空）：一次提示",notice.onConnection(false))
        assertFalse("仍空：不重复提示",notice.onConnection(false))
        assertFalse("重连",notice.onConnection(true))
        assertTrue("再次失绑：新的一次提示",notice.onConnection(false))
    }

    @Test fun runtimeAppendsEventLineOnServiceLostViaConstructorInjection() {
        val runtime=java.io.File("src/main/java/cn/worktool/open/app/SessionRuntime.kt").readText()
        assertTrue("装配点须构造注入 onServiceLost（不触 service API）",runtime.contains("onServiceLost = { appendEvent(A11yUnbindNotice.MESSAGE) }"))
    }

    @Test fun serviceLostCallbackRunsOutsideSubscriptionLock() {
        val subscription=java.io.File("src/main/java/cn/worktool/open/app/MessageCollectionSubscription.kt").readText()
        val listener=subscription.substringAfter("private val listener").substringBefore("fun start()")
        val callSite="if (lost) onServiceLost()"
        assertTrue("失绑提示调用点须存在",listener.contains(callSite))
        val beforeCall=listener.substringBefore(callSite)
        assertTrue(beforeCall.contains("synchronized(lock) {"))
        assertFalse(
            "提示回调不得在 synchronized 块内执行（appendEvent 走 Runtime 锁，锁内回调构成逆序死锁面）",
            beforeCall.substringAfter("synchronized(lock) {").substringBeforeLast("}").contains("onServiceLost()"),
        )
    }
}
