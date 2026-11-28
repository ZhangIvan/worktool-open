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

    // ---- 2026-11-28：诊断的可信度（独立审计：af4a442 新增的产品路径逻辑此前零测试）----

    /** 第 n 次提取的脚本：1/3 = 非会话事件噪声；2 = 有意义的跳过；4 = 成功；其余 = 抛异常。 */
    private class Scripted {
        val skip = CaptureSkipReason()
        var n = 0
        val extractor = VerifiedMessageExtractor { _, _ ->
            n++
            when (n) {
                1, 3 -> { skip.set("event-shape: not a reviewed WeCom conversation window event"); null }
                2 -> { skip.set("not-approved (fingerprint/expiry differ from the local decision)"); null }
                4 -> testObservation(WeworkMessageBean(type=101))
                else -> if (n % 2 == 1) throw IllegalStateException("root-window-mismatch") else testObservation(WeworkMessageBean(type=101))
            }
        }
    }

    @Test fun diagnosticKeepsTheMeaningfulSkipWithEventTagAndIgnoresNoise() {
        val s = Scripted()
        val gate = ContinuousMessageCollection(extractor = s.extractor, generation = { 1 }, skipReason = s.skip)
        gate.onAccessibilityEvent(event())
        assertTrue(gate.diagnostic, gate.diagnostic.contains("事件=1") && !gate.diagnostic.contains("跳过（"))
        gate.onAccessibilityEvent(event())
        assertTrue(gate.diagnostic, gate.diagnostic.contains("跳过（not-approved") && gate.diagnostic.contains("[?/2048 #2]") && gate.diagnostic.contains("事件=2"))
        gate.onAccessibilityEvent(event())
        assertTrue("噪声不得覆盖有意义的原因: ${gate.diagnostic}", gate.diagnostic.contains("跳过（not-approved") && gate.diagnostic.contains("事件=3"))
        // 提取器返回空但没写原因：不算新的跳过（同一个 skip 槽、序号不变）
        val silent = ContinuousMessageCollection(extractor = VerifiedMessageExtractor { _, _ -> null }, generation = { 1 }, skipReason = s.skip)
        silent.onAccessibilityEvent(event())
        assertTrue(silent.diagnostic, !silent.diagnostic.contains("跳过（") && silent.diagnostic.contains("事件=1"))
    }

    @Test fun successClearsStaleReasonsAndExceptionCarriesTheMessageWithTag() {
        val s = Scripted()
        val gate = ContinuousMessageCollection(extractor = s.extractor, generation = { 1 }, skipReason = s.skip)
        repeat(3) { gate.onAccessibilityEvent(event()) }
        gate.onAccessibilityEvent(event()) // #4 成功
        assertEquals("本地发送通道已接纳；服务端持久接收未确认", gate.diagnostic)
        gate.onAccessibilityEvent(event()) // #5 异常
        assertTrue(gate.diagnostic, gate.diagnostic.contains("异常（[?/2048 #5] IllegalStateException: root-window-mismatch") && !gate.diagnostic.contains("跳过（"))
        gate.onAccessibilityEvent(event()) // #6 再次成功：历史异常不得再当作当前状态
        assertEquals("本地发送通道已接纳；服务端持久接收未确认", gate.diagnostic)
    }
}
