/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.EnvelopeCodec
import cn.worktool.open.core.protocol.FrameMeta
import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.core.protocol.WeworkMessageBean
import cn.worktool.open.core.protocol.crypto.FrameAuth
import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.delivery.InMemoryJournalStore
import cn.worktool.open.core.protocol.session.FrameBuilder
import cn.worktool.open.core.protocol.session.SendSequencer
import cn.worktool.open.core.protocol.transport.Cancellable
import cn.worktool.open.core.protocol.transport.Scheduler
import cn.worktool.open.core.protocol.transport.TransportListener
import cn.worktool.open.core.protocol.transport.WsTransport
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.commands.RuntimeWindowConfigExecutor
import cn.worktool.open.feature.executor.ports.DeviceConfigPort

import cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager
import cn.worktool.open.feature.executor.runtime.UiDriver
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M3-4 设备域回报①（WAVE5-T2a，docs/17 §4.4）：601 配置指令全链——指令帧→
 * RuntimeWindowConfigExecutor 经 [DeviceConfigPort] 落盘→RAW_CONFIRM 回执
 * metaJson 携 configAck:{domain,version}（真实成功才确认）；干跑零副作用不携
 * configAck（未落盘不得伪确认）。回路装配与 DeviceSessionLoopTest 同型（本文件
 * 自持最小 harness，协议层语义真实走全链）。
 */
class DeviceConfigAckReceiptTest {

    private val tokenHex = "4f2c8d5a90b3c7e1a6d84b0f2c5d7e9f0a3b6c8d1e4f7a0b5c2d9e6f3a1b8c4d"
    private val token = Hex.decode(tokenHex)
    private var now = 1_793_664_000_000L
    private val codec = EnvelopeCodec()

    private class StubDriver : UiDriver {
        var now = 0L
        override fun currentRoot(): cn.worktool.open.core.accessibility.tree.UiNode? = null
        override fun click(node: cn.worktool.open.core.accessibility.tree.UiNode) = true
        override fun inputText(node: cn.worktool.open.core.accessibility.tree.UiNode, text: String) = true
        override fun scroll(node: cn.worktool.open.core.accessibility.tree.UiNode, direction: cn.worktool.open.core.accessibility.tree.ScrollDirection) = true
        override fun goBack() = true
        override fun sleep(ms: Long) { now += ms }
        override fun nowMillis(): Long = now
    }

    private class ImmediateScheduler : Scheduler {
        override fun schedule(delayMillis: Long, task: () -> Unit): Cancellable = object : Cancellable {
            override fun cancel() = Unit
        }
    }

    private class FakeTransport : WsTransport {
        var listener: TransportListener? = null
        var open = false
        val sent = mutableListOf<String>()
        override fun connect(url: String, listener: TransportListener) {
            this.listener = listener
            open = true
            listener.onOpen()
        }
        override fun send(text: String): Boolean {
            if (!open) return false
            sent.add(text)
            return true
        }
        override fun close(code: Int, reason: String) {
            if (open) {
                open = false
                listener?.onClosed(code, reason)
            }
        }
        fun serverMessage(text: String) = listener?.onMessage(text)
        class Factory(private val t: FakeTransport) : WsTransport.Factory {
            override fun create(): WsTransport = t
        }
    }

    private val serverBuilder = FrameBuilder(
        codec = codec,
        deviceToken = { token },
        tokenVersion = { 1 },
        crypto = null,
        clock = { now },
        sequencer = SendSequencer().apply { next() },
    )

    private fun helloAckText(): String {
        val digest = FrameAuth.payloadDigestOfList(null)
        val eventId = java.util.UUID.randomUUID().toString()
        val nonce = "6e4a98f90a47796c8e86633fddac8d8f"
        val hmac = FrameAuth.hmacHex(token, "", eventId, 1, now, nonce, digest)
        return Json.encodeToString(
            kotlinx.serialization.json.JsonElement.serializer(),
            buildJsonObject {
                put("type", "hello_ack")
                put("serverTime", now)
                put("resumeFromSeq", 1)
                put("heartbeatIntervalSeconds", 15)
                put("sessionTimeoutSeconds", 45)
                put("meta", codec.metaElement(FrameMeta(2, now, nonce, hmac, 1, eventId, "", 1)))
            },
        )
    }

    private class RecordingDeviceConfig : DeviceConfigPort {
        val applied = mutableListOf<Triple<Long, Boolean, Pair<Int, Int>>>()
        var version: Long? = null
            private set
        override fun applyRuntimeWindow(version: Long, enabled: Boolean, startMinute: Int, endMinute: Int): Boolean {
            applied += Triple(version, enabled, startMinute to endMinute)
            this.version = version
            return true
        }
        override fun runtimeWindowVersion(): Long? = version
    }

    private fun config601Frame(commandId: String, epoch: Long): String =
        serverBuilder.build(
            socketType = MessageTypes.SOCKET_MESSAGE_LIST,
            commandId = commandId,
            apiSend = 1,
            list = listOf(
                WeworkMessageBean(
                    type = MessageTypes.DEVICE_RUNTIME_WINDOW,
                    extras = mapOf(
                        "domain" to JsonPrimitive("runtime_window"),
                        "version" to JsonPrimitive(4),
                        "runtimeWindow" to buildJsonObject {
                            put("enabled", JsonPrimitive(true))
                            put("startMinute", JsonPrimitive(540))
                            put("endMinute", JsonPrimitive(1200))
                        },
                        "epoch" to JsonPrimitive(epoch),
                    ),
                ),
            ),
        ).text

    private fun newLoop(
        transport: FakeTransport,
        journal: InMemoryJournalStore,
        registry: ExecutorRegistry,
        dryRunGate: (() -> Boolean)? = null,
    ): DeviceSessionLoop {
        val credentials = DeviceCredentials(
            deviceId = "device-m34pilot",
            deviceTokenHex = tokenHex,
            tokenVersion = 1,
            wsPath = "/api/v2/device-sessions/8f0f6e58-7a9b-4c1d-8e2f-3a4b5c6d7e80",
        )
        return DeviceSessionLoop(
            credentials = credentials,
            baseUrl = "wss://example.com",
            sessionCrypto = null,
            journal = journal,
            scheduler = ImmediateScheduler(),
            clock = { now },
            registry = registry,
            driverProvider = { StubDriver() },
            pauseManager = NeverPausedPauseManager(),
            transportFactory = FakeTransport.Factory(transport),
            dryRunGate = dryRunGate,
            executionQueueFactory = { DirectCommandExecutionQueue() },
        )
    }

    @Test
    fun `601真实执行-回执metaJson携configAck且端口已落盘`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val deviceConfig = RecordingDeviceConfig()
        val registry = ExecutorRegistry.of(RuntimeWindowConfigExecutor(deviceConfig))
        val loop = newLoop(transport, journal, registry)
        loop.start()
        transport.serverMessage(helloAckText())

        val commandId = "d4c1a2b3-1111-4c7d-8e9f-0a1b2c3d4e5f"
        transport.serverMessage(config601Frame(commandId, epoch = 1))

        val confirm = transport.sent.drop(1).single()
        val confirmObj = Json.parseToJsonElement(confirm).jsonObject
        assertEquals(3, confirmObj["socketType"]!!.jsonPrimitive.content.toInt())
        val bean = codec.beans(confirmObj["list"]!!).single()
        assertEquals(MessageTypes.DEVICE_RUNTIME_WINDOW, bean.type)
        assertEquals(0, bean.errorCode)
        val metaJson = Json.parseToJsonElement(bean.metaJson!!).jsonObject
        val configAck = metaJson["configAck"]!!.jsonObject
        assertEquals("runtime_window", configAck["domain"]!!.jsonPrimitive.content)
        assertEquals(4L, configAck["version"]!!.jsonPrimitive.content.toLong())
        // 端口已按版本原子落盘（三键+版本同 commit 语义由端口实现承载）。
        val applied = deviceConfig.applied.single()
        assertEquals(4L, applied.first)
        assertEquals(true to (540 to 1200), applied.second to applied.third)
        assertEquals(4L, deviceConfig.runtimeWindowVersion())
        loop.stop()
    }

    @Test
    fun `601干跑-零副作用回执不携configAck`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val deviceConfig = RecordingDeviceConfig()
        val registry = ExecutorRegistry.of(RuntimeWindowConfigExecutor(deviceConfig))
        val loop = newLoop(transport, journal, registry, dryRunGate = { true })
        loop.start()
        transport.serverMessage(helloAckText())

        val commandId = "d4c1a2b3-2222-4c7d-8e9f-0a1b2c3d4e5f"
        transport.serverMessage(config601Frame(commandId, epoch = 1))

        val confirm = transport.sent.drop(1).single()
        val confirmObj = Json.parseToJsonElement(confirm).jsonObject
        val bean = codec.beans(confirmObj["list"]!!).single()
        assertEquals(0, bean.errorCode)
        val metaJson = Json.parseToJsonElement(bean.metaJson!!).jsonObject
        assertEquals(true, metaJson["deviceDryRun"]!!.jsonPrimitive.content.toBoolean())
        assertNull("干跑未落盘不得伪确认（configAck 缺席）", metaJson["configAck"])
        assertTrue("干跑零副作用（端口未被调用）", deviceConfig.applied.isEmpty())
        assertNull(deviceConfig.runtimeWindowVersion())
        loop.stop()
    }
}
