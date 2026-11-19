package cn.worktool.open.core.protocol.android

import cn.worktool.open.testsupport.Junit3InstrumentationExecution
import junit.framework.AssertionFailedError
import junit.framework.TestCase
import org.junit.Assert.*
import org.junit.Test

class Junit3InstrumentationExecutionTest {
    class Passing : TestCase() { fun testPass() = Unit }
    class OtherPassing : TestCase() { fun testOtherPass() = Unit }
    class Failing : TestCase() { fun testFailure() { throw AssertionFailedError("synthetic failure") } }
    class Erroring : TestCase() { fun testError() { throw IllegalStateException("synthetic error") } }

    @Test fun passUsesStandardCaseSuccessAndNonzeroCount() {
        val codes = mutableListOf<Int>()
        val result = Junit3InstrumentationExecution.execute(listOf(Passing::class.java), 1) { code, _ -> codes += code }
        assertEquals(listOf(1, 0), codes)
        assertEquals(1, result.runTests)
        assertTrue(result.successful)
        assertTrue(result.stream.endsWith("OK\n"))
    }

    @Test fun assertionFailureNeverProducesOk() {
        val codes = mutableListOf<Int>()
        val result = Junit3InstrumentationExecution.execute(listOf(Failing::class.java), 1) { code, _ -> codes += code }
        assertEquals(listOf(1, -2), codes)
        assertEquals(1, result.failures)
        assertEquals(0, result.errors)
        assertFalse(result.successful)
        assertTrue(result.stream.endsWith("FAILURES\n"))
    }

    @Test fun unexpectedErrorNeverProducesOk() {
        val codes = mutableListOf<Int>()
        val result = Junit3InstrumentationExecution.execute(listOf(Erroring::class.java), 1) { code, _ -> codes += code }
        assertEquals(listOf(1, -1), codes)
        assertEquals(0, result.failures)
        assertEquals(1, result.errors)
        assertFalse(result.successful)
        assertTrue(result.details.contains("synthetic error"))
        assertTrue(result.stream.endsWith("FAILURES\n"))
    }

    @Test fun mixedRealJunitCasesReportEachOutcome() {
        val codes = mutableListOf<Int>()
        val result = Junit3InstrumentationExecution.execute(
            listOf(Passing::class.java, Failing::class.java, Erroring::class.java), 3,
        ) { code, _ -> codes += code }
        assertEquals(listOf(1, 0, 1, -2, 1, -1), codes)
        assertEquals(3, result.runTests)
        assertEquals(1, result.failures)
        assertEquals(1, result.errors)
        assertFalse(result.successful)
    }

    @Test fun zeroDiscoveredTestsIsNotSuccess() {
        val result = Junit3InstrumentationExecution.execute(emptyList(), 0) { _, _ -> fail("No cases expected") }
        assertEquals(0, result.runTests)
        assertFalse(result.successful)
        assertTrue(result.stream.endsWith("FAILURES\n"))
    }

    @Test fun unexpectedCountIsNotSuccess() {
        val result = Junit3InstrumentationExecution.execute(listOf(Passing::class.java), 2) { _, _ -> }
        assertEquals(1, result.runTests)
        assertFalse(result.successful)
    }

    @Test fun caseProgressUsesGlobalDiscoveredCount() {
        val progress = mutableListOf<Pair<Int, Int>>()
        val result = Junit3InstrumentationExecution.execute(listOf(Passing::class.java, OtherPassing::class.java), 2) { code, test ->
            if (code == 1) progress += Pair(test.current, test.total)
        }
        assertEquals(listOf(Pair(1, 2), Pair(2, 2)), progress)
        assertTrue(result.successful)
    }
}
