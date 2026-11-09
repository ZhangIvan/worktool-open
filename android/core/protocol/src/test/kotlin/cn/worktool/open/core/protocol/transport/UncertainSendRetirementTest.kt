package cn.worktool.open.core.protocol.transport

import org.junit.Assert.*
import org.junit.Test

class UncertainSendRetirementTest {
    @Test fun `retired sequence cannot send heartbeat or ordinary frame and reconnect remains normal`() {
        val scheduler=ManualScheduler()
        val transports=mutableListOf<FakeTransport>()
        var heartbeatBuilds=0
        val received=mutableListOf<String>()
        val client=ReconnectingWsClient(
            transportFactory=object:WsTransport.Factory { override fun create():WsTransport = FakeTransport().also{transports.add(it)} },
            urlProvider={"wss://example.test/session"},greeting={"hello"},onServerMessage={received.add(it)},
            heartbeatFrame={heartbeatBuilds++;"heartbeat"},heartbeatIntervalMillis=1000,
            backoff=BackoffPolicy.v2(),scheduler=scheduler,clock={scheduler.nowVirtual},strictSendLock=Any())
        client.start()
        val retired=transports.single()
        client.retireUncertainSend()
        assertFalse(retired.open)
        assertFalse(client.send("ordinary-after-sequence-gap"))
        retired.listener!!.onMessage("stale-message")
        retired.listener!!.onFailure(IllegalStateException("stale"))
        scheduler.advance(4999)
        assertEquals(listOf("hello"),retired.sent)
        assertEquals(0,heartbeatBuilds)
        assertTrue(received.isEmpty())
        assertEquals(1,transports.size)
        scheduler.advance(1)
        assertEquals(2,transports.size)
        assertEquals(listOf("hello"),transports.last().sent)
        assertTrue(client.send("new-session-ordinary"))
        scheduler.advance(1000)
        assertEquals(1,heartbeatBuilds)
        assertEquals(listOf("hello"),retired.sent)
        client.stop()
        client.retireUncertainSend() // never resumes a stopped or authentication-held client
        scheduler.advance(60000)
        assertEquals(2,transports.size)
    }
}
