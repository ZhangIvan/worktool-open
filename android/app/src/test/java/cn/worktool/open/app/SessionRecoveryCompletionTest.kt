package cn.worktool.open.app

import org.junit.Assert.*
import org.junit.Test

class SessionRecoveryCompletionTest {
    @Test fun stopDuringPreparationRetiresForegroundWithoutTransportAndLateFinishCannotRestore() {
        val gate=SessionStartGate();val ticket=gate.request()!!
        var foregroundStops=0;var callbacks=0
        gate.observePendingCompletion { callbacks++ }
        gate.cancel()
        SessionStopCleanup.run(null, {}, {}, {foregroundStops++})
        gate.endStop();gate.finish(ticket)
        assertEquals(1,foregroundStops);assertEquals(0,callbacks)
        assertFalse(gate.activate(ticket) {error("retired")})
        assertNull(gate.request(restore=true))
    }
    @Test fun latestServiceStartObservesFailureOfSameUiOwnedPreparation() {
        val gate=SessionStartGate();val ticket=gate.request(owner=Any())!!
        val stopped=mutableListOf<Int>()
        gate.observePendingCompletion {gate.ifIdle({true}) {stopped+=1}}
        gate.observePendingCompletion {gate.ifIdle({true}) {stopped+=2}}
        gate.finish(ticket)
        assertEquals(listOf(2),stopped)
        gate.finish(ticket);assertEquals(listOf(2),stopped)
    }
    @Test fun postedFailureCannotStopNewPreparationOrActivatedLoop() {
        val gate=SessionStartGate();var running=false;var stop=false;var posted:(()->Unit)?=null
        val first=gate.request()!!
        gate.observePendingCompletion { posted={gate.ifIdle({!running}) {stop=true}} }
        gate.finish(first)
        val next=gate.request()!!;posted!!();assertFalse(stop)
        gate.activate(next) {running=true};gate.finish(next);posted!!();assertFalse(stop)
    }
    @Test fun replacementAndOwnerCancellationDeliverOnlyCurrentObserver() {
        val gate=SessionStartGate();val owner=Any();var stopped=0
        val old=gate.request(owner=owner)!!
        gate.observePendingCompletion {stopped++}
        val next=gate.request(owner=owner,replacePending=true)!!
        gate.finish(old);assertEquals(0,stopped)
        gate.cancelPending(owner);assertEquals(1,stopped)
        gate.finish(next);assertEquals(1,stopped)
    }
    @Test fun transportAndPlatformExceptionsCannotSkipOtherRetirement() {
        val order=mutableListOf<String>()
        SessionStopCleanup.run({order+="transport";error("transport")}, {order+="scheduler";error("scheduler")},
            {order+="status"}, {order+="foreground";error("platform")})
        assertEquals(listOf("transport","scheduler","status","foreground"),order)
    }
}
