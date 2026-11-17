package cn.worktool.open.app
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SessionStartGateTest {
    @Test fun stoppedPreparationCannotActivateAndDoesNotBlockStop() {
        val gate = SessionStartGate()
        val ticket = gate.request()!!
        val preparing = CountDownLatch(1)
        val release = CountDownLatch(1)
        var activated = false
        val worker = Thread {
            preparing.countDown(); release.await()
            activated = gate.activate(ticket) { fail("stopped request activated") }
        }
        worker.start()
        assertTrue(preparing.await(1, TimeUnit.SECONDS))
        gate.cancel(); gate.endStop()
        assertFalse(gate.current(ticket))
        assertNull(gate.request(restore = true))
        release.countDown(); worker.join(1000)
        assertFalse(worker.isAlive)
        assertFalse(activated)
    }
    @Test fun oldFinishCannotConsumeReplacementAndOnlyOneRequestIsPending() {
        val gate = SessionStartGate()
        val old = gate.request()!!
        assertNull(gate.request())
        gate.cancelPending()
        val replacement = gate.request()!!
        gate.finish(old)
        assertTrue(gate.current(replacement))
        assertFalse(gate.activate(old) { fail() })
        var count = 0
        assertTrue(gate.activate(replacement) { count++ })
        assertFalse(gate.activate(replacement) { count++ })
        assertEquals(1, count)
    }
    @Test fun stopDetachesBeforeNewRequestAndInvalidatesActiveCallbacks() {
        val gate = SessionStartGate()
        val ticket = gate.request()!!
        assertTrue(gate.activate(ticket) {})
        assertTrue(gate.valid(ticket))
        var detached = false
        gate.cancel { detached = true }
        assertTrue(detached)
        assertFalse(gate.valid(ticket))
        gate.observe(ticket) { fail("stale status callback") }
        assertNull(gate.request())
        gate.endStop()
        assertNotNull(gate.request())
    }
    @Test fun overlappingStopsCannotReopenGateEarly() {
        val gate = SessionStartGate()
        gate.cancel(); gate.cancel()
        gate.endStop()
        assertNull(gate.request())
        gate.endStop()
        assertNotNull(gate.request())
    }
    @Test fun activityStopCannotCancelServiceOrAnotherActivityStart() {
        val gate = SessionStartGate()
        val owner = Any()
        val other = Any()
        val ticket = gate.request(owner = owner)!!
        gate.cancelPending(other)
        assertTrue(gate.current(ticket))
        gate.cancelPending(owner)
        assertFalse(gate.current(ticket))
        val serviceTicket = gate.request(restore = true)!!
        gate.cancelPending(owner)
        assertTrue(gate.current(serviceTicket))
    }
    @Test fun explicitPairedCredentialsReplaceOldPreparationButRestoreCannot() {
        val gate = SessionStartGate()
        val old = gate.request(owner = Any())!!
        assertNull(gate.request(restore = true))
        val paired = gate.request(replacePending = true)!!
        assertFalse(gate.current(old))
        assertFalse(gate.activate(old) { fail("old identity activated") })
        gate.finish(old)
        assertTrue(gate.current(paired))
        assertTrue(gate.activate(paired) {})
    }
    @Test fun activationBetweenCallerSnapshotAndRequestCannotCreateSecondLoop() {
        val gate = SessionStartGate()
        val first = gate.request()!!
        var running = false
        gate.activate(first) { running = true }
        assertNull(gate.request(available = { !running }))
        assertTrue(gate.valid(first))
    }
    @Test fun explicitUserStartCanResumeStopButNeverRevokedCredentials() {
        val gate = SessionStartGate()
        gate.cancel(); gate.endStop()
        assertNull(gate.request(restore = true))
        val explicit = gate.request(owner = Any())!!
        assertTrue(gate.activate(explicit) {})
        gate.retire(explicit) {}
        assertNull(gate.request(owner = Any()))
        assertNull(gate.request(restore = true))
        assertNotNull(gate.request(replacePending = true)) // only committed pairing caller may reset revoke
    }
    @Test fun retiredRenewalCallbackCannotDisplaceQueuedPairing() {
        val gate = SessionStartGate()
        val old = gate.request()!!
        assertTrue(gate.activate(old) {})
        gate.cancel()
        gate.endStop()

        val paired = gate.request(replacePending = true)!!
        var activated = false
        var queued: () -> Unit = { gate.activate(paired) { activated = true } }
        val pairedTask = queued
        gate.enqueueRenewal(old, { task -> queued = task }) { fail("late renewal ran") }
        assertSame(pairedTask, queued)
        queued()
        assertTrue(activated)
    }

    @Test fun renewalCoordinatorOnlyStartsTheReplacementItStillOwns() {
        for (interrupted in listOf("before-retirement", "before-reserve", "before-activation", "unconfirmed", "current")) {
            val gate = SessionStartGate()
            val original = gate.request()!!
            assertTrue(gate.activate(original) {})
            if (interrupted == "before-retirement") {
                gate.cancel(); gate.endStop()
            }
            var retired = 0
            var held = 0
            var scheduled = 0
            var started = 0
            gate.finishRenewal(original, interrupted != "unconfirmed",
                retireCurrent = { expected ->
                    val retiredGeneration = gate.cancel(expected = expected) { retired++ }
                    if (retiredGeneration != null) {
                        gate.endStop()
                        if (interrupted == "before-reserve") {
                            gate.cancel(); gate.endStop()
                        }
                    }
                    retiredGeneration
                },
                available = { true },
                held = { held++ },
            ) { replacement ->
                scheduled++
                if (interrupted == "before-activation") {
                    val paired = gate.request(replacePending = true)!!
                    assertTrue(gate.current(paired))
                }
                gate.activate(replacement) { started++ }
            }
            assertEquals(if (interrupted == "before-retirement") 0 else 1, retired)
            assertEquals(if (interrupted == "unconfirmed") 1 else 0, held)
            assertEquals(if (interrupted in listOf("current", "before-activation")) 1 else 0, scheduled)
            assertEquals(if (interrupted == "current") 1 else 0, started)
            assertFalse(gate.valid(original))
        }
    }

    @Test fun failedActivationReleasesPendingSlot() {
        val gate = SessionStartGate()
        val ticket = gate.request()!!
        try { gate.activate(ticket) { error("activation failed") }; fail() }
        catch (_: IllegalStateException) { }
        assertFalse(gate.pending())
        assertNotNull(gate.request())
    }
}
