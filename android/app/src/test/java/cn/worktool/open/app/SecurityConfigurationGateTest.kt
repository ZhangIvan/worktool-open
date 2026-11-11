package cn.worktool.open.app

import org.junit.Assert.*
import org.junit.Test

class SecurityConfigurationGateTest {
    private val saved = SecurityGatesSnapshot(true, true, 8, 2, false)
    @Test fun `construction performs no load failure never publishes and explicit retry recovers`() {
        var reads = 0
        var fail = true
        val gate = SecurityConfigurationGate({ reads++; if (fail) error("synthetic"); saved }, { 0L })
        assertEquals(0, reads)
        assertNull(gate.snapshot())
        assertFalse(gate.refresh())
        assertNull(gate.version())
        fail = false
        assertTrue(gate.refresh())
        assertEquals(saved, gate.snapshot())
    }
    @Test fun `changed revision and damaged domain never publish configuration`() {
        var version = 0L
        val stale = SecurityConfigurationGate({ version++; saved }, { version })
        assertFalse(stale.refresh())
        assertNull(stale.snapshot())
        for (bad in listOf(saved.copy(expiredTtlHours = 0), saved.copy(retryCount = -1), saved.copy(retryCount = 6))) {
            val gate = SecurityConfigurationGate({ bad }, { version })
            assertFalse(gate.refresh()); assertNull(gate.snapshot())
        }
    }
    @Test fun `bounded writer rejection and failed commit close ready until explicit later save`() {
        val jobs = java.util.ArrayDeque<Runnable>()
        val queue = SecurityConfigurationWriteQueue({ if (jobs.size >= 1) throw java.util.concurrent.RejectedExecutionException(); jobs.add(it) }, {})
        val gate = SecurityConfigurationGate({ saved }, queue::revision)
        assertTrue(gate.refresh())
        var writes = 0
        queue.submit { writes++; true }
        assertEquals(0, writes)
        assertNull(gate.snapshot())
        queue.submit { error("rejected job must never execute") }
        jobs.remove().run()
        assertNull(queue.revision()) // earlier accepted completion cannot erase queue rejection
        assertNotNull(queue.diagnostic())
        queue.submit { false }; jobs.remove().run()
        assertNull(queue.revision())
        queue.submit { true }; jobs.remove().run()
        assertTrue(gate.refresh()); assertEquals(saved, gate.snapshot())
    }
}
