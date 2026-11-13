/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeRemoteFiles
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.RecordingBatchSink
import cn.worktool.open.feature.executor.fixture.ChatFixture
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * X07 附件链离线面·224 卡片链 icon 预取既有面测试化（Wave3 R4）：
 * 预取步分支（有 icon=单步预取/无 icon=零预取步）+ 预取结果不投递语义
 * （成功也恒发无 icon 纯文本卡，P4 C-6 登记）+ 固定 objectName=link-icon
 * 消费面。生产端口面（下载校验/临时生命周期/同名不覆盖）在 app 模块
 * LinkIconPrefetchDownloadTest；**过期/重定向/企微选择面=设计门或实机，
 * 登记不做（X07 范围声明）**；body 大小上限与产品侧散列校验在既有面
 * 不存在（维持 X07 gap 登记，非本批实现）。
 */
class PushLinkIconPrefetchTest {

    private val timeouts = StepTimeouts(awaitNodeMs = 300, pollMs = 100)
    private val clock = FakeClock()
    private val gate = FakePauseGate()
    private val sink = RecordingBatchSink()
    private val iconUrl = "https://cdn.example.com/icon.png"

    private fun world(remote: FakeRemoteFiles): Pair<FakeUiDriver, ChatFixture> {
        val home = HomeFixture(conversations = listOf("测试群007"))
        val chat = ChatFixture(title = "测试群007")
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("测试群007")) { push(chat.screen) }
            onClick(chat.screen, chat.sendNode!!) { chat.commitInputAsMessage() }
        }
        return driver to chat
    }

    private fun intent(withIcon: Boolean) = CommandIntent.PushLink(
        targets = listOf("测试群007"),
        title = "WorkTool 文档",
        description = "企业微信自动化开放平台",
        url = "https://worktool.example.com/",
        iconUrl = if (withIcon) iconUrl else null,
    )

    /** 有 icon：预取步在计划首位，objectName 固定 link-icon（执行器消费面锚）。 */
    @Test
    fun `有icon-预取步执行且objectName固定link-icon`() {
        val remote = FakeRemoteFiles(reachable = setOf(iconUrl))
        val (driver, _) = world(remote)
        val registry = dormantSendActionsRegistry(PushLinkExecutor(remote, sink, timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(intent(withIcon = true), registry)

        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(RiskLevel.L0, report.riskLevel)
        assertEquals("prefetch-icon", report.executedSteps.first().id)
        assertEquals(
            "预取消费面：url→iconUrl、objectName→link-icon（固定名）",
            listOf(iconUrl to "link-icon"),
            remote.fetched,
        )
    }

    /** 预取成功也不投递：卡片文本=标题+副标题+URL 三行，无任何 icon 呈现（C-6 登记钉死）。 */
    @Test
    fun `icon预取成功-仍恒发无icon纯文本卡`() {
        val remote = FakeRemoteFiles(reachable = setOf(iconUrl))
        val (driver, chat) = world(remote)
        val registry = dormantSendActionsRegistry(PushLinkExecutor(remote, sink, timeouts = timeouts))
        CommandRunner(driver, gate).execute(intent(withIcon = true), registry)

        val sent = chat.messageTexts().filterNotNull().single { it.contains("https://worktool.example.com/") }
        assertEquals(
            "卡片=标题/副标题/URL 三行纯文本，icon 预取结果不进入发送",
            "WorkTool 文档\n企业微信自动化开放平台\nhttps://worktool.example.com/",
            sent,
        )
    }

    /** 无 icon：计划与执行均零预取步、零远端访问。 */
    @Test
    fun `无icon-零预取步零远端访问`() {
        val remote = FakeRemoteFiles(reachable = setOf(iconUrl))
        val (driver, chat) = world(remote)
        val registry = dormantSendActionsRegistry(PushLinkExecutor(remote, sink, timeouts = timeouts))
        val dry = CommandRunner(driver, gate).dryRun(intent(withIcon = false), registry)
        assertTrue("无 iconUrl 不生成预取步", dry.plannedSteps.none { it.startsWith("prefetch-icon") })

        val report = CommandRunner(driver, gate).execute(intent(withIcon = false), registry)
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals("无 icon 零远端访问", 0, remote.fetched.size)
        assertTrue(chat.messageTexts().any { it?.contains("https://worktool.example.com/") == true })
    }

    /** 预取失败：不记败不阻断（既有降级语义钉死；成功路径见上）。 */
    @Test
    fun `icon预取失败-不记败不阻断命令仍成功`() {
        val remote = FakeRemoteFiles(reachable = emptySet())
        val (driver, _) = world(remote)
        val registry = dormantSendActionsRegistry(PushLinkExecutor(remote, sink, timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(intent(withIcon = true), registry)

        assertEquals("预取失败不得阻断发送", ExecutionStatus.SUCCEEDED, report.status)
        assertEquals("预取失败不记败（ec=0）", 0, report.errorCode)
        assertEquals(listOf(iconUrl to "link-icon"), remote.fetched)
        assertTrue(sink.batches.single().second.single().succeeded)
    }
}
