package cn.worktool.open.app

import cn.worktool.open.feature.executor.runtime.QueryWindowDriverFactory
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Construct the actual adapter in both production call-site forms, without invoking Android APIs. */
class QueryWindowAdapterWiringTest {
    @Test fun mainAndLabAdaptersProvideDistinctExecutionScopes() {
        assertTrue(QueryWindowDriverFactory::class.java.isAssignableFrom(AccessibilityUiDriver::class.java))
        for (adapter in listOf(AccessibilityUiDriver(), AccessibilityUiDriver(foregroundActivityContext = { null }))) {
            val first = adapter.openQueryWindowDriver()
            val second = adapter.openQueryWindowDriver()
            assertNotSame(first, second)
            first.close()
            second.close()
        }
    }
}
