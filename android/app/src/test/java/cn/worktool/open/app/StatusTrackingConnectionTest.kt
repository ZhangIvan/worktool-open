package cn.worktool.open.app

import cn.worktool.open.core.protocol.transport.*
import org.junit.Assert.*
import org.junit.Test

/** Actual production factory with controlled late transport callbacks, no Android framework. */
class StatusTrackingConnectionTest {
    private class Transport : WsTransport {
        val listeners=mutableListOf<TransportListener>()
        var duringSend:(()->Unit)?=null
        override fun connect(url:String,listener:TransportListener) { listeners+=listener }
        override fun send(text:String):Boolean { duringSend?.invoke();return true }
        override fun close(code:Int,reason:String) {}
    }
    private class Listener : TransportListener {
        var events=0
        override fun onOpen() {events++}
        override fun onMessage(text:String) {events++}
        override fun onFailure(t:Throwable?) {events++}
        override fun onClosed(code:Int,reason:String) {events++}
    }
    private class World {
        var now=100L
        val tracker=SessionStatusTracker().also {it.onSessionStarted()}
        val transports=mutableListOf<Transport>()
        val factory=StatusTrackingTransportFactory(object:WsTransport.Factory {
            override fun create():WsTransport=Transport().also {transports+=it}
        },tracker,{now})
        fun connect():WsTransport=factory.create().also {it.connect("wss://synthetic.invalid",Listener())}
    }
    @Test fun oldConnectionCallbacksCannotCorruptNewAuthenticatedConnection() {
        val w=World();val first=w.connect();val old=w.transports[0].listeners.single()
        old.onOpen();first.send("hello");w.tracker.onHelloAccepted()
        w.now=200;val second=w.connect()
        assertFalse(w.tracker.snapshot().handshakeAccepted)
        assertFalse(w.tracker.snapshot().connectionOpen)
        w.transports[1].listeners.single().onOpen();second.send("hello");w.tracker.onHelloAccepted()
        val expected=w.tracker.snapshot()
        w.now=300;old.onClosed(1006,"old");old.onFailure(null);old.onOpen();old.onMessage("old")
        first.send("old");first.close(1000,"old")
        assertEquals(expected,w.tracker.snapshot())
    }
    @Test fun delayedSuccessfulSendCannotCreditAReplacementConnection() {
        val w=World();val first=w.connect();w.transports[0].listeners.single().onOpen()
        w.transports[0].duringSend={
            w.now=200;w.connect();w.transports[1].listeners.single().onOpen()
        }
        first.send("late")
        assertNull(w.tracker.snapshot().lastHeartbeatAtMillis)
        assertFalse(w.tracker.snapshot().handshakeAccepted)
    }
    @Test fun sameTransportReconnectOwnsNewListenerAndClosedConnectionCannotReopenStatus() {
        val w=World();val transport=w.connect();val first=w.transports.single().listeners.single()
        first.onOpen();transport.send("first");w.tracker.onHelloAccepted()
        transport.connect("wss://synthetic.invalid",Listener())
        val second=w.transports.single().listeners.last()
        second.onOpen();transport.send("second");w.tracker.onHelloAccepted()
        val expected=w.tracker.snapshot();first.onClosed(1006,"old")
        assertEquals(expected,w.tracker.snapshot())
        transport.close(1000,"stop")
        val closed=w.tracker.snapshot();second.onOpen();second.onMessage("late");transport.send("late")
        assertEquals(closed,w.tracker.snapshot())
    }
    @Test fun newConnectionClearsOldRttAndStillRequiresHelloAck() {
        val w=World();val first=w.connect();w.transports[0].listeners.single().onOpen()
        first.send("hello");w.now=110;w.transports[0].listeners.single().onMessage("reply")
        w.tracker.onHelloAccepted();assertEquals(10L,w.tracker.snapshot().lastRttMillis)
        w.now=200;val next=w.connect();w.transports[1].listeners.single().onOpen();next.send("hello")
        val s=w.tracker.snapshot()
        assertNull(s.lastInboundAtMillis);assertNull(s.lastRttMillis)
        assertFalse(RobotStatusComputer.compute(s.sessionStarted,s.connectionOpen,s.lastHeartbeatAtMillis,
            w.now,15_000,s.handshakeAccepted).online)
    }
}
