/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.android

import android.os.Bundle
import junit.framework.Test
import junit.framework.TestFailure
import junit.framework.TestResult
import junit.framework.TestSuite

/**
 * 合成 androidTest 运行器（2026-11-19 生产收敛 WF2）：**只依赖公共框架 API**
 * （android.app.Instrumentation + junit.framework）——compileSdk 34 已移除
 * android.test.* 可选库（AndroidTestCase/InstrumentationTestCase 不可编译引用），
 * 仓库策略不引入 androidx.test；本运行器以 JUnit3 TestSuite/TestResult 手动驱动
 * 测试类并经 sendStatus/finish 上报 `am instrument` 流协议。
 *
 * DoD=编译通过；运行需设备/模拟器（本轮 NOT_RUN）。
 */
class WtJunit3Runner : android.app.Instrumentation() {

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        WtInstrumentationContext.installed = this
    }

    override fun onStart() {
        WtInstrumentationContext.installed = this
        val result = TestResult()
        for (cls in WtInstrumentationContext.testClasses) {
            runTestClass(cls.name, TestSuite(cls), result)
        }
        val failures = StringBuilder()
        var failureCount = 0
        val failureEnum = result.failures()
        while (failureEnum.hasMoreElements()) {
            val f = failureEnum.nextElement() as TestFailure
            failureCount++
            failures.append("FAILED: ").append(f.toString()).append('\n')
        }
        val summary = Bundle().apply {
            putString("id", "WtJunit3Runner")
            putInt("numTests", result.runCount())
            putInt("numFailures", failureCount)
            putString(
                "stream",
                "\nWtJunit3Runner: ${result.runCount()} tests, $failureCount failures " +
                    "(${result.errorCount()} errors)\n$failures" +
                    if (failureCount == 0) "OK\n" else "FAILURES\n",
            )
        }
        finish(if (failureCount == 0) 0 else -1, summary)
    }

    private fun runTestClass(label: String, suite: TestSuite, result: TestResult) {
        val count = suite.countTestCases()
        val enumeration = suite.tests()
        var index = 0
        while (enumeration.hasMoreElements()) {
            val test = enumeration.nextElement() as Test
            index++
            val start = Bundle().apply {
                putString("id", "WtJunit3Runner")
                putString("class", label)
                putString("test", test.toString())
                putInt("numtests", count)
                putInt("current", index)
            }
            sendStatus(1, start)
            val before = result.runCount() + result.failureCount() + result.errorCount()
            suite.runTest(test, result)
            val advanced = result.runCount() + result.failureCount() + result.errorCount() > before
            sendStatus(if (advanced) 2 else -2, Bundle(start))
        }
    }
}

/** 测试侧上下文取用口：runner 安装后 targetContext 可用（未安装=直接失败并说明）。 */
object WtInstrumentationContext {
    @Volatile
    var installed: android.app.Instrumentation? = null

    val testClasses: List<Class<out junit.framework.TestCase>> = listOf(
        SqliteJournalStorePersistenceInstrumentationTest::class.java,
    )
}
