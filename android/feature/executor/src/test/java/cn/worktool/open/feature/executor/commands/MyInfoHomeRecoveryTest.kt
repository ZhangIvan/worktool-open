package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.fixture.MePageFixture
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.*
import org.junit.Assert.*
import org.junit.Test

/** Synthetic navigation contract only; not validation of a physical WeCom layout. */
class MyInfoHomeRecoveryTest {
    private val sink = RecordingStructuredSink()
    private val gate = FakePauseGate()
    private val registry = ExecutorRegistry.of(GetMyInfoExecutor(sink))
    private fun world(depth: Int = 0, meTab: Boolean = true): FakeUiDriver {
        val home = HomeFixture(conversations = listOf("synthetic-room"))
        val me = MePageFixture()
        if (meTab) home.screen.root.children.last().add(me.meTab)
        return FakeUiDriver().apply {
            show(home.screen)
            onClick(home.screen, me.meTab) { push(me.screen) }
            repeat(depth) { push(FakeScreen("detail-$it", FakeExecutorNode())) }
        }
    }
    private fun run(driver: FakeUiDriver) = CommandRunner(driver, gate).execute(CommandIntent.GetMyInfo(), registry)

    @Test fun nestedPageRecoversHomeBeforeOpeningProfile() {
        val driver = world(2)
        assertEquals(ExecutionStatus.SUCCEEDED, run(driver).status)
        // 2026-11-29：goHome 每次返回后先立刻判到家，没到家等界面落定（sleep 500）再按——真机上键盘收起/切页瞬间
        // 读到旧窗口，过早再按一次会从首页退出企微。两次返回、中间一次落定等待，是预期日志。
        assertEquals(2, driver.actionLog.count { it == "back" })
        assertTrue(driver.actionLog.indexOf("back") < driver.actionLog.indexOf("sleep(500)"))
        assertEquals(1, sink.results.size)
    }
    @Test fun homeDoesNotNavigateBack() {
        val driver = world()
        assertEquals(ExecutionStatus.SUCCEEDED, run(driver).status)
        assertFalse(driver.actionLog.contains("back"))
    }
    @Test fun exactEightBackBoundaryCanRecover() {
        val driver = world(8)
        assertEquals(ExecutionStatus.SUCCEEDED, run(driver).status)
        assertEquals(8, driver.actionLog.count { it == "back" })
        assertEquals(1, sink.results.size)
    }
    @Test fun alreadyProfileWithHomeTabsDoesNotBack() {
        val home = HomeFixture(conversations = emptyList())
        val me = MePageFixture()
        me.screen.root.add(home.screen.root)
        // G5 校准：Tab 定位以底栏容器 ibe 限定——「我」Tab 须在底栏内可命中。
        (home.screen.root.children.last() as FakeExecutorNode).add(me.meTab)
        val driver = FakeUiDriver().apply { show(me.screen) }
        assertEquals(ExecutionStatus.SUCCEEDED, run(driver).status)
        assertFalse(driver.actionLog.contains("back"))
        assertEquals(1, sink.results.size)
    }
    @Test fun foregroundFailurePreventsRecoveryAndRead() {
        val fake = world(2)
        val driver = object : UiDriver by fake {
            override fun ensureTargetForeground() = false
        }
        val report = CommandRunner(driver, gate).execute(CommandIntent.GetMyInfo(), registry)
        assertEquals(ExecutorErrorCodes.TARGET_APP_LAUNCH_FAILED, report.errorCode)
        assertTrue(fake.actionLog.isEmpty())
        assertTrue(sink.results.isEmpty())
    }
    @Test fun backBoundaryIsBoundedAndDoesNotReadProfile() {
        val driver = world(9)
        val report = run(driver)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertEquals(8, driver.actionLog.count { it == "back" })
        assertTrue(driver.actionLog.none { it.startsWith("click") })
        assertTrue(sink.results.isEmpty())
    }
    @Test fun unavailableHomeFailsWithoutProfileOutput() {
        val driver = FakeUiDriver().apply { show(FakeScreen("unknown", FakeExecutorNode())) }
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, run(driver).errorCode)
        assertEquals(listOf("back"), driver.actionLog)
        assertTrue(sink.results.isEmpty())
    }
    @Test fun missingMeTabAfterRecoveryFailsWithoutProfileOutput() {
        val driver = world(1, meTab = false)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, run(driver).errorCode)
        assertEquals(listOf("back"), driver.actionLog)
        assertTrue(sink.results.isEmpty())
    }
    @Test fun pauseAfterRecoveryPreventsProfileClick() {
        val driver = world(1)
        driver.onAfterAction = { gate.paused = true }
        assertEquals(ExecutionStatus.PAUSED, run(driver).status)
        assertEquals(listOf("back"), driver.actionLog)
        assertTrue(sink.results.isEmpty())
    }
    @Test fun dryRunAndPreexistingPauseHaveNoActions() {
        val driver = world(2)
        CommandRunner(driver, gate).dryRun(CommandIntent.GetMyInfo(), registry)
        gate.paused = true
        assertEquals(ExecutionStatus.PAUSED, run(driver).status)
        assertTrue(driver.actionLog.isEmpty())
        assertTrue(sink.results.isEmpty())
    }
}
