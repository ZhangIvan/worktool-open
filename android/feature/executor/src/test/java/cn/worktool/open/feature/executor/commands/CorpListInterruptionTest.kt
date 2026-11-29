package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.CorpDrawerFixture
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.*
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

/** Synthetic scope fixtures only. Exercise the real 506 executor and runner, not a copied wait. */
class CorpListInterruptionTest {
    private fun corpRoot(vararg names: String) = fakeNode(cls = VIEW_GROUP) {
        add(fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(text = "\u6211\u7684\u4f01\u4e1a"))
            add(fakeNode(cls = "androidx.recyclerview.widget.RecyclerView") {
                names.forEach { name ->
                    add(fakeNode(text = name, resId = "com.tencent.wework:id/ick"))
                }
            })
        })
    }

    private fun exercise(interruptDuringWait: Boolean) {
        // Never let a deliberately interrupted JUnit worker contaminate another test.
        assertFalse("test must start without interruption", Thread.currentThread().isInterrupted)
        try {
            val home = HomeFixture(conversations = listOf("Synthetic nickname"))
            val drawer = CorpDrawerFixture(emptyList(), "Synthetic")
            home.screen.root.add(drawer.drawerEntry!!)
            val empty = corpRoot()
            val ready = corpRoot("Synthetic corporation")
            val driver = FakeUiDriver().apply {
                show(home.screen)
                onClick(home.screen, drawer.drawerEntry!!) { push(FakeScreen("synthetic-corp-wait", empty)) }
            }
            var waited = false
            var drawerSleeps = 0
            var observationsAfterWait = 0
            var returningHome = false
            var servedReady = false
            val sink = RecordingStructuredSink()
            val observedDriver = object : UiDriver by driver {
                override fun goBack(): Boolean {
                    // 读完后、推送前的归位（2026-11-29：收抽屉）从这里开始；之后的等待/观测不属于读取步的「等待后轮询」。
                    returningHome = true
                    return driver.goBack()
                }
                override fun sleep(ms: Long) {
                    driver.sleep(ms)
                    if (driver.current?.name == "synthetic-corp-wait") {
                        waited = true
                        if (!returningHome) drawerSleeps++
                        if (interruptDuringWait) Thread.currentThread().interrupt()
                    }
                }
                // Kotlin delegation would otherwise call FakeUiDriver's inherited default.
                override fun awaitNode(timeoutMs: Long, pollIntervalMs: Long, what: String,
                    condition: (UiNode) -> UiNode?): UiNode? =
                    super<UiDriver>.awaitNode(timeoutMs, pollIntervalMs, what, condition)
                override fun currentRoot(): UiNode? {
                    val current = driver.currentRoot() ?: return null
                    if (driver.current?.name == "synthetic-corp-wait" && waited) {
                        // 等待后的第一次观测即读到就绪根；此后读取步不得再轮询。读完后、推送前的归位（2026-11-29：收抽屉）
                        // 为了判断是否在首页也会读根节点——那不是「等待后的继续轮询」，不计。
                        if (!servedReady) { observationsAfterWait++; servedReady = true }
                        return ready
                    }
                    return current
                }
            }
            val report = CommandRunner(observedDriver, FakePauseGate()).execute(
                CommandIntent.GetCorpList(),
                ExecutorRegistry.of(GetCorpListExecutor(sink, timeouts = StepTimeouts(20, 5))))
            assertEquals(1, drawerSleeps)
            if (interruptDuringWait) {
                assertEquals(ExecutionStatus.FAILED, report.status)
                assertEquals(ExecutorErrorCodes.STEP_ERROR, report.errorCode)
                assertEquals("read-and-push", report.errorStepId)
                assertTrue("cancellation must not emit a corporation result", sink.results.isEmpty())
                assertEquals("no continued poll or null-return fallback after interruption", 0, observationsAfterWait)
                assertTrue("interrupt flag must survive the runner", Thread.currentThread().isInterrupted)
            } else {
                assertEquals(ExecutionStatus.SUCCEEDED, report.status)
                assertEquals(1, observationsAfterWait)
                assertEquals(1, sink.results.size)
                assertEquals(JsonArray(listOf(JsonPrimitive("Synthetic corporation"))), sink.results.single().second["corpList"])
                assertFalse(Thread.currentThread().isInterrupted)
            }
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun interruptionStops506BeforeFurtherObservationOrFallbackEmission() = exercise(true)
    @Test fun identicalWaitWithoutInterruptionCanReadAndEmit() = exercise(false)
}
