package cn.worktool.open.testsupport

import junit.framework.AssertionFailedError
import junit.framework.Test
import junit.framework.TestCase
import junit.framework.TestListener
import junit.framework.TestResult
import junit.framework.TestSuite

data class Junit3CaseStatus(
    val className: String,
    val testName: String,
    val total: Int,
    val current: Int,
)

data class Junit3ExecutionSummary(
    val expectedTests: Int,
    val discoveredTests: Int,
    val runTests: Int,
    val failures: Int,
    val errors: Int,
    val details: String,
) {
    val successful: Boolean
        get() = expectedTests > 0 && discoveredTests == expectedTests &&
            runTests == expectedTests && failures == 0 && errors == 0

    val stream: String
        get() = "\nWtJunit3Runner: " + runTests + " tests, " + failures +
            " failures (" + errors + " errors); expected " + expectedTests +
            ", discovered " + discoveredTests + "\n" + details +
            if (successful) "OK\n" else "FAILURES\n"
}

/** Shared only by JVM tests and androidTest runners, never a production source set. */
object Junit3InstrumentationExecution {
    fun execute(
        testClasses: List<Class<out TestCase>>,
        expectedTests: Int,
        onStatus: (Int, Junit3CaseStatus) -> Unit,
    ): Junit3ExecutionSummary {
        val suite = TestSuite()
        testClasses.forEach { suite.addTestSuite(it) }
        val total = suite.countTestCases()
        val result = TestResult()
        val details = StringBuilder()
        var current = 0
        var failed = false
        var errored = false
        fun status(test: Test) = Junit3CaseStatus(
            test.javaClass.name, (test as? TestCase)?.name ?: test.toString(), total, current,
        )
        result.addListener(object : TestListener {
            override fun startTest(test: Test) {
                current++
                failed = false
                errored = false
                onStatus(1, status(test))
            }

            override fun addFailure(test: Test, error: AssertionFailedError) {
                failed = true
                details.append("FAILED: ").append(test).append("\n")
                    .append(error.stackTraceToString())
            }

            override fun addError(test: Test, error: Throwable) {
                errored = true
                details.append("ERROR: ").append(test).append("\n")
                    .append(error.stackTraceToString())
            }

            override fun endTest(test: Test) {
                val code = when {
                    errored -> -1
                    failed -> -2
                    else -> 0
                }
                onStatus(code, status(test))
            }
        })
        suite.run(result)
        return Junit3ExecutionSummary(
            expectedTests, total, result.runCount(), result.failureCount(),
            result.errorCount(), details.toString(),
        )
    }
}
