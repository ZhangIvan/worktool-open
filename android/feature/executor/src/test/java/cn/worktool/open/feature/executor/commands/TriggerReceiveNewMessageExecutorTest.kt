/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeReportSink
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.TEXT_VIEW
import cn.worktool.open.feature.executor.fake.fakeNode
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 283 DO_RECEIVE_NEW_MESSAGE 执行器场景：成功扫描上报（101 信封）/
 * 通道不可投递失败 / 空会话列表零事件空过 / 暂停拦截 / 干跑。
 */
class TriggerReceiveNewMessageExecutorTest {

    private val sink = FakeReportSink()
    private val clock = FakeClock()
    private val gate = FakePauseGate()

    // 授权通道已接入形态(走既有补拉链);默认 fail-closed 见文末门测试。
    private val registry = ExecutorRegistry.of(TriggerReceiveNewMessageExecutor(sink, captureChannelWired = true))

    private fun driverWith(conversations: List<String>): FakeUiDriver {
        val home = HomeFixture(conversations = conversations)
        return FakeUiDriver(clock).apply { show(home.screen) }
    }

    private fun runner(driver: FakeUiDriver) = CommandRunner(driver, gate)

    @Test
    fun `成功-扫描可见会话并以101信封上报`() {
        val driver = driverWith(listOf("外部群测试群", "工作群"))
        val report = runner(driver).execute(CommandIntent.TriggerReceiveNewMessage(), registry)

        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(
            listOf("go-home", "scan-conversations", "emit-report"),
            report.executedSteps.map { it.id },
        )
        val beans = sink.acceptedBeans()
        assertEquals("两会话各一条 101", 2, beans.size)
        assertTrue(beans.all { it.type == MessageTypes.TYPE_RECEIVE_MESSAGE_LIST })
        assertTrue(beans.any { it.extraString("targetRoom") == "外部群测试群" })
    }

    @Test
    fun `失败-上报通道不可投递`() {
        sink.accept = false
        val driver = driverWith(listOf("外部群测试群"))
        val report = runner(driver).execute(CommandIntent.TriggerReceiveNewMessage(), registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.ACTION_REJECTED, report.errorCode)
        assertEquals("emit-report", report.errorStepId)
        assertEquals("已尝试投递（含被拒轮次）", 1, sink.attempts.size)
    }

    @Test
    fun `空会话-零事件空过成功`() {
        val driver = driverWith(emptyList())
        val report = runner(driver).execute(CommandIntent.TriggerReceiveNewMessage(), registry)

        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals("零上报", 0, sink.attempts.size)
    }

    @Test
    fun `暂停拦截-执行前已暂停则零扫描零上报`() {
        gate.paused = true
        val driver = driverWith(listOf("外部群测试群"))
        val report = runner(driver).execute(CommandIntent.TriggerReceiveNewMessage(), registry)

        assertEquals(ExecutionStatus.PAUSED, report.status)
        assertEquals(0, report.executedSteps.size)
        assertEquals("零上报", 0, sink.attempts.size)
    }

    @Test
    fun `干跑-产出三步报告且零上报`() {
        val driver = driverWith(listOf("外部群测试群"))
        val dry = runner(driver).dryRun(CommandIntent.TriggerReceiveNewMessage(), registry)

        assertEquals(CommandIntent.TriggerReceiveNewMessage().commandType, dry.commandType)
        assertEquals(3, dry.plannedSteps.size)
        assertEquals("零上报", 0, sink.attempts.size)
    }

    // ---- 2026-11-25 审计补测:真机行结构(预览 n45 在行内 db3 分支,非标题兄弟) ----

    @Test
    fun `成功-真机行结构下预览取自行内n45分支`() {
        // 行 = 无 id RelativeLayout > [LL > (ibi 标题)] + [RL > RL > (gnv 时间)] + [LL(db3) > n45 预览]
        fun row(name: String, time: String, preview: String) = fakeNode(cls = "android.widget.RelativeLayout") {
            add(fakeNode(cls = "android.widget.LinearLayout") {
                add(fakeNode(resId = "com.tencent.wework:id/ibi", cls = TEXT_VIEW, text = name))
            })
            add(fakeNode(cls = "android.widget.RelativeLayout") {
                add(fakeNode(cls = "android.widget.RelativeLayout") {
                    add(fakeNode(resId = "com.tencent.wework:id/gnv", cls = TEXT_VIEW, text = time))
                })
            })
            add(fakeNode(resId = "com.tencent.wework:id/db3", cls = "android.widget.LinearLayout") {
                add(fakeNode(resId = "com.tencent.wework:id/n45", cls = TEXT_VIEW, text = preview))
            })
        }
        val list = fakeNode(resId = "com.tencent.wework:id/db5", cls = "androidx.recyclerview.widget.RecyclerView") {
            add(row("朱杰、ovan、嘻嘻哈哈、哒哒哒", "星期六", "666"))
            add(row("哒哒哒", "11/16", "！！！！"))
        }
        val home = HomeFixture(conversations = emptyList())
        home.screen.root.add(list)
        val driver = FakeUiDriver(clock).apply { show(home.screen) }
        val report = runner(driver).execute(CommandIntent.TriggerReceiveNewMessage(), registry)
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        val beans = sink.acceptedBeans()
        assertEquals("真机行结构下两条会话各一条 101（此前恒 0 条空过）", 2, beans.size)
        val byRoom = beans.associateBy { it.extraString("targetRoom") }
        fun textOf(room: String) = byRoom.getValue(room).subMessageList!!.single().itemMessageList!!.single().text
        assertEquals("666", textOf("朱杰、ovan、嘻嘻哈哈、哒哒哒"))
        assertEquals("！！！！", textOf("哒哒哒"))
    }

    // ---- 2026-11-25 fail-closed 门:消息正文只走 capture-v1 授权通道 ----

    @Test
    fun `门-默认未接入授权通道立即拒绝且零UI动作零上报`() {
        val driver = driverWith(listOf("外部群测试群", "工作群"))
        val report = CommandRunner(driver, gate)
            .execute(CommandIntent.TriggerReceiveNewMessage(), ExecutorRegistry.of(TriggerReceiveNewMessageExecutor(sink)))
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.ILLEGAL_OPERATION, report.errorCode)
        assertEquals("capture-channel-gate", report.errorStepId)
        assertTrue("原因须说明真实根因(授权通道),而非「通道不可投递」", report.errorReason!!.contains("capture-v1"))
        assertEquals("门在任何 UI 动作之前", 0, driver.actionLog.size)
        assertEquals("零上报", 0, sink.attempts.size)
    }
}
