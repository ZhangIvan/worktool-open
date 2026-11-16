package cn.worktool.open.app
import cn.worktool.open.core.accessibility.event.AccessibilityEventSnapshot
import cn.worktool.open.core.accessibility.WorkToolAccessibilityService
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
        val gate=ContinuousMessageCollection(VerifiedMessageExtractor { _, _ -> extracts++;testObservation(WeworkMessageBean(type=101)) },{connection},{_,_->sends++;true})
        gate.onAccessibilityEvent(event());assertEquals(0,extracts)
        connection=2;assertEquals(0,sends) // no queue or reconnect flush
        gate.onAccessibilityEvent(event());assertEquals(1,sends)
        gate.close();gate.onAccessibilityEvent(event());assertEquals(1,sends)
    }
    @Test fun connectionChangeDuringExtractionDiscardsObservation() {
        var connection:Long?=1;var sends=0
        val gate=ContinuousMessageCollection(VerifiedMessageExtractor { _, _ -> connection=2;testObservation(WeworkMessageBean(type=101)) },{connection},{_,_->sends++;true})
        gate.onAccessibilityEvent(event());assertEquals(0,sends)
    }
    @Test fun productionRuntimeAndServiceActuallyRegisterOnlyClosedProfilePath() {
        val runtime=java.io.File("src/main/java/cn/worktool/open/app/SessionRuntime.kt").readText()
        assertTrue(runtime.contains("messageCollection = MessageCollectionSubscription"))
        assertTrue(runtime.contains("createRuntimeCaptureConsumer("))
        assertTrue(runtime.contains("windowSource = AndroidWindowCaptureSource(service)"))
        assertFalse(runtime.contains("service.rootNode()"))
        assertTrue(runtime.contains("BundledCaptureProfiles.load(appContext, clock)"))
        val capture = java.io.File("src/main/java/cn/worktool/open/app/MessageCaptureWindow.kt").readText()
        assertTrue(capture.contains("profile?.extractor("))
        assertTrue(capture.contains("return ContinuousMessageCollection("))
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


    @Test fun retiredServiceWorkerCannotReadReplacementOrInheritConsent() {
        val a = WorkToolAccessibilityService()
        val b = WorkToolAccessibilityService()
        var active: WorkToolAccessibilityService? = a
        lateinit var listener: (WorkToolAccessibilityService?) -> Unit
        lateinit var switchService: () -> Unit
        val consumers = mutableMapOf<WorkToolAccessibilityService, ContinuousMessageCollection>()
        val guards = mutableMapOf<WorkToolAccessibilityService, () -> Boolean>()
        val pending = ArrayDeque<() -> Unit>()
        var allowed = true
        var retired = 0
        var replacementReads = 0
        var published = 0
        val subscription = MessageCollectionSubscription(
            currentService = { active },
            subscribe = { callback -> listener = callback; callback(active) },
            unsubscribe = {},
            onServiceRetired = { retired++; allowed = false },
        ) { service, current ->
            guards[service] = current
            ContinuousMessageCollection(
                VerifiedMessageExtractor { _, _ ->
                    if (service === a) switchService()
                    if (!current() || !allowed) return@VerifiedMessageExtractor null
                    if (service === b) replacementReads++
                    testObservation(WeworkMessageBean(type = 101))
                },
                { if (current()) 1L else null },
                { _, _ -> published++; true },
                { pending.addLast(it) },
            ).also { consumers[service] = it }
        }
        switchService = { active = b; listener(b) }
        subscription.start()
        consumers.getValue(a).onAccessibilityEvent(event())
        pending.removeFirst().invoke() // old extraction starts, then the service is replaced in flight
        assertFalse(guards.getValue(a).invoke())
        assertEquals(1, retired)
        assertEquals(0, replacementReads)
        assertEquals(0, published)

        listener(b) // duplicate bind callback must not revoke another time
        consumers.getValue(b).onAccessibilityEvent(event())
        pending.removeFirst().invoke()
        assertEquals(1, retired)
        assertEquals(0, replacementReads)
        allowed = true // new explicit test consent
        consumers.getValue(b).onAccessibilityEvent(event())
        pending.removeFirst().invoke()
        assertEquals(1, replacementReads)
        assertEquals(1, published)

        val old = guards.getValue(b)
        subscription.stop()
        subscription.start() // same instance, but a different lifecycle token
        assertFalse(old())
        assertTrue(guards.getValue(b).invoke())
        subscription.stop()
    }

}
