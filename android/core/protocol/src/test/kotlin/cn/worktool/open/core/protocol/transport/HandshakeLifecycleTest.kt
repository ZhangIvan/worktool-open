package cn.worktool.open.core.protocol.transport

import org.junit.Assert.*
import org.junit.Test

class HandshakeLifecycleTest {
    @Test fun greetingPrecedesReentrantBusinessSendAndLateCloseCannotKillReconnect() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val events = mutableListOf<ReconnectingWsClient.Event>()
        lateinit var client: ReconnectingWsClient
        client = ReconnectingWsClient(
            transportFactory = FakeTransport.Factory(transport),
            urlProvider = { "ws://localhost/test" },
            greeting = {
                assertFalse(client.send("business-before-hello"))
                "hello"
            },
            onServerMessage = {},
            heartbeatIntervalMillis = 15000,
            backoff = BackoffPolicy.v2(),
            scheduler = scheduler,
            clock = { scheduler.nowVirtual },
            onConnected = { assertTrue(client.send("business-after-hello")) },
            onEvent = events::add,
        )
        client.start()
        assertEquals(listOf("hello", "business-after-hello"), transport.sent)
        val oldListener = transport.listener!!
        oldListener.onClosed(4404, "version mismatch")
        oldListener.onFailure(IllegalStateException("Connection reset"))
        assertEquals(1, events.filterIsInstance<ReconnectingWsClient.Event.Disconnected>().size)
        assertTrue(events.filterIsInstance<ReconnectingWsClient.Event.Disconnected>().single().cause.contains("4404"))
        scheduler.advance(5000)
        oldListener.onClosed(4404, "late")
        assertTrue(client.send("still-connected"))
        assertEquals(1, events.filterIsInstance<ReconnectingWsClient.Event.Disconnected>().size)
        client.stop()
    }

    @Test fun okhttpPeerCloseReports4404WithoutWaitingForReset() {
        val server = okhttp3.mockwebserver.MockWebServer()
        server.enqueue(okhttp3.mockwebserver.MockResponse().withWebSocketUpgrade(object : okhttp3.WebSocketListener() {
            override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) {
                webSocket.close(4404, "version mismatch")
            }
        }))
        server.start()
        val codes = java.util.concurrent.LinkedBlockingQueue<Int>()
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val client = okhttp3.OkHttpClient()
        val transport = OkHttpWsTransport(client)
        try {
            transport.connect(server.url("/").newBuilder().host("127.0.0.1").build().toString(), object : TransportListener {
                override fun onOpen() {}
                override fun onMessage(text: String) {}
                override fun onFailure(error: Throwable?) { failure.set(error); codes.offer(-1) }
                override fun onClosed(code: Int, reason: String) { codes.offer(code) }
            })
            val code = codes.poll(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(failure.get()?.toString(), 4404, code)
        } finally {
            transport.close(1000, "test-done")
            server.shutdown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test fun concurrentProducerCannotEnqueueAheadOfHello() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val greetingEntered = java.util.concurrent.CountDownLatch(1)
        val releaseGreeting = java.util.concurrent.CountDownLatch(1)
        val producerEntered = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        val client = ReconnectingWsClient(
            transportFactory = FakeTransport.Factory(transport),
            urlProvider = { "ws://localhost/test" },
            greeting = {
                greetingEntered.countDown()
                check(releaseGreeting.await(5, java.util.concurrent.TimeUnit.SECONDS))
                "hello"
            },
            onServerMessage = {},
            heartbeatIntervalMillis = 15000,
            backoff = BackoffPolicy.v2(),
            scheduler = scheduler,
            clock = { 0 },
        )
        try {
            val opening = pool.submit { client.start() }
            assertTrue(greetingEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val sending = pool.submit<Boolean> {
                producerEntered.countDown()
                client.send("environment")
            }
            assertTrue(producerEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            releaseGreeting.countDown()
            opening.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue(sending.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(listOf("hello", "environment"), transport.sent)
        } finally {
            releaseGreeting.countDown()
            client.stop()
            pool.shutdownNow()
        }
    }
}
