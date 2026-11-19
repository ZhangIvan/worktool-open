package cn.worktool.open.core.protocol.android

import android.app.Activity
import android.os.Bundle
import cn.worktool.open.testsupport.Junit3InstrumentationExecution

/** Public framework instrumentation; execution on Android remains separately authorized. */
class WtJunit3Runner : android.app.Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        WtInstrumentationContext.installed = this
        start()
    }

    override fun onStart() {
        WtInstrumentationContext.installed = this
        val outcome = try {
            val result = Junit3InstrumentationExecution.execute(
                WtInstrumentationContext.testClasses, WtInstrumentationContext.expectedTests,
            ) { code, test ->
                sendStatus(code, Bundle().apply {
                    putString("id", "WtJunit3Runner")
                    putString("class", test.className)
                    putString("test", test.testName)
                    putInt("numtests", test.total)
                    putInt("current", test.current)
                })
            }
            val summary = Bundle().apply {
                putString("id", "WtJunit3Runner")
                putInt("numTests", result.runTests)
                putInt("expectedTests", result.expectedTests)
                putInt("numFailures", result.failures)
                putInt("numErrors", result.errors)
                putBoolean("successful", result.successful)
                putString("stream", result.stream)
            }
            Pair(if (result.successful) Activity.RESULT_OK else Activity.RESULT_CANCELED, summary)
        } catch (error: Throwable) {
            Pair(Activity.RESULT_CANCELED, Bundle().apply {
                putString("id", "WtJunit3Runner")
                putInt("numTests", 0)
                putInt("expectedTests", WtInstrumentationContext.expectedTests)
                putInt("numFailures", 0)
                putInt("numErrors", 1)
                putBoolean("successful", false)
                putString("stream", "RUNNER ERROR\n" + error.stackTraceToString() + "\nFAILURES\n")
            })
        } finally {
            WtInstrumentationContext.installed = null
        }
        finish(outcome.first, outcome.second)
    }
}

object WtInstrumentationContext {
    @Volatile
    var installed: android.app.Instrumentation? = null
    const val expectedTests = 5
    val testClasses: List<Class<out junit.framework.TestCase>> = listOf(SqliteJournalStorePersistenceInstrumentationTest::class.java)
}
