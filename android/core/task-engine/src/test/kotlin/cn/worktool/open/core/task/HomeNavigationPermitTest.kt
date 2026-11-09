package cn.worktool.open.core.task

import org.junit.Assert.*
import org.junit.Test

class HomeNavigationPermitTest {
    @Test fun closeAndRepeatedPausePermanentlyInvalidate() {
        val manager = PauseManager({ 0L })
        val lease = manager.pauseForHomeNavigation("201")!!
        assertTrue(lease.isValid())
        assertTrue(manager.isPaused)
        manager.pause(actor = "201")
        assertFalse(lease.isValid())
        manager.requestResume(); manager.confirmResume()
        val second = manager.pauseForHomeNavigation("201")!!
        assertFalse(lease.isValid())
        assertTrue(second.isValid())
        lease.close()
        assertTrue(second.isValid())
        assertEquals("201", manager.pauseSource())
        second.close(); second.close()
        assertFalse(second.isValid())
        assertTrue(manager.isPaused)
    }
    @Test fun pendingResumeNeverGrantsNavigation() {
        val manager = PauseManager({ 0L })
        val lease = manager.pauseForHomeNavigation("201")!!
        manager.requestResume()
        assertFalse(lease.isValid())
        assertNull(manager.pauseForHomeNavigation("201"))
        manager.cancelResumeRequest()
        assertFalse(lease.isValid())
        assertNull(manager.pauseForHomeNavigation("201"))
    }
    @Test fun auditReentrantPauseInvalidatesEvenSameActor() {
        lateinit var manager: PauseManager
        var reentered = false
        manager = PauseManager({ 0L }, {
            if (!reentered) { reentered = true; manager.pause(actor = "201") }
        })
        val lease = manager.pauseForHomeNavigation("201")!!
        assertFalse(lease.isValid())
        assertTrue(manager.isPaused)
        assertEquals(2, manager.auditTrail().size)
    }
    @Test fun existingHumanPauseIsNotOverwritten() {
        val manager = PauseManager({ 0L })
        manager.pause(actor = "human")
        assertNull(manager.pauseForHomeNavigation("201"))
        assertEquals("human", manager.pauseSource())
        assertEquals(1, manager.auditTrail().size)
    }

    @Test fun newApiAuditFailureReturnsClosedPermitButOldPauseStillThrows() {
        val manager = PauseManager({ 0L }, { error("audit failure") })
        val lease = manager.pauseForHomeNavigation("201")!!
        assertFalse(lease.isValid())
        assertTrue(manager.isPaused)
        try { manager.pause(actor = "human"); fail("old pause must still propagate") }
        catch (_: IllegalStateException) {}
        assertEquals("human", manager.pauseSource())
        lease.close()
        assertEquals("human", manager.pauseSource())
    }
}
