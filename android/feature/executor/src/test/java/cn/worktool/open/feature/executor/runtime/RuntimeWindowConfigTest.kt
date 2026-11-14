/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.runtime

import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.core.protocol.WeworkMessageBean
import cn.worktool.open.core.protocol.WeworkMessageBeanSerializer
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakeDeviceConfig
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.testBindings
import cn.worktool.open.feature.executor.commands.RuntimeWindowConfigExecutor
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.intent.IntentNormalizer
import cn.worktool.open.feature.executor.intent.NormalizedIntent
import cn.worktool.open.feature.executor.risk.RiskLevel
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 601 设备运行时段配置下发（M3-4 设备域试点，WAVE5-T2a；docs/17 §4.4）：
 * 载荷规范化（Valid/Invalid 面）+ 执行器经 [cn.worktool.open.feature.executor.ports.DeviceConfigPort]
 * 落盘（成功/落盘失败）+ 全量批注册表支持集。
 *
 * 真机面（AppSettings SharedPreferences 实落盘、301 configVersions 上报）=
 * live gated，如实登记 NOT_RUN 待实机批（本文件为 JVM 端口断言）。
 */
class RuntimeWindowConfigTest {

    private val payloadJson = Json { ignoreUnknownKeys = true }
    private val bindings = testBindings()
    private val normalizer = IntentNormalizer(
        ExecutorRegistry.defaultFullBatch(bindings).supportedTypes,
    )

    private fun normalize(payload: String): NormalizedIntent =
        normalizer.normalize(payloadJson.decodeFromString(WeworkMessageBeanSerializer, payload))

    // ---- 规范化：Valid ----

    @Test
    fun `601规范化-试点域全字段Valid`() {
        val normalized = normalize(
            """{"type":601,"domain":"runtime_window","version":3,"runtimeWindow":{"enabled":true,"startMinute":480,"endMinute":1320}}""",
        )
        assertTrue("601 合法载荷须 Valid: $normalized", normalized is NormalizedIntent.Valid)
        val intent = (normalized as NormalizedIntent.Valid).intent as CommandIntent.DeviceRuntimeWindow
        assertEquals("runtime_window", intent.domain)
        assertEquals(3L, intent.version)
        assertEquals(true, intent.enabled)
        assertEquals(480, intent.startMinute)
        assertEquals(1320, intent.endMinute)
    }

    @Test
    fun `601规范化-跨零点窗合法`() {
        val normalized = normalize(
            """{"type":601,"domain":"runtime_window","version":1,"runtimeWindow":{"enabled":true,"startMinute":1320,"endMinute":480}}""",
        )
        assertTrue("start>end=跨零点窗合法: $normalized", normalized is NormalizedIntent.Valid)
    }

    // ---- 规范化：Invalid（fail-closed，不落半套） ----

    @Test
    fun `601规范化-非试点域拒收`() {
        val normalized = normalize(
            """{"type":601,"domain":"float_window","version":1,"runtimeWindow":{"enabled":true,"startMinute":1,"endMinute":2}}""",
        )
        assertTrue(normalized is NormalizedIntent.Invalid)
        assertEquals("domain", (normalized as NormalizedIntent.Invalid).field)
    }

    @Test
    fun `601规范化-版本非正整数拒收`() {
        for (version in listOf("0", "-1", "\"x\"", "1.5")) {
            val normalized = normalize(
                """{"type":601,"domain":"runtime_window","version":$version,"runtimeWindow":{"enabled":true,"startMinute":1,"endMinute":2}}""",
            )
            assertTrue("version=$version 须 Invalid: $normalized", normalized is NormalizedIntent.Invalid)
        }
    }

    @Test
    fun `601规范化-分钟越界与缺键拒收`() {
        for (payload in listOf(
            """{"type":601,"domain":"runtime_window","version":1,"runtimeWindow":{"enabled":true,"startMinute":1440,"endMinute":2}}""",
            """{"type":601,"domain":"runtime_window","version":1,"runtimeWindow":{"enabled":true,"startMinute":-1,"endMinute":2}}""",
            """{"type":601,"domain":"runtime_window","version":1,"runtimeWindow":{"startMinute":1,"endMinute":2}}""",
            """{"type":601,"domain":"runtime_window","version":1}""",
        )) {
            val normalized = normalize(payload)
            assertTrue("载荷须 Invalid: $payload → $normalized", normalized is NormalizedIntent.Invalid)
        }
    }

    // ---- 执行器：端口落盘 ----

    @Test
    fun `601执行-端口原子落盘成功`() {
        val deviceConfig = FakeDeviceConfig()
        val registry = ExecutorRegistry.of(RuntimeWindowConfigExecutor(deviceConfig))
        val report = CommandRunner(FakeUiDriver(FakeClock()), FakePauseGate()).execute(
            CommandIntent.DeviceRuntimeWindow("runtime_window", 5L, true, 540, 1200),
            registry,
        )
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(RiskLevel.L0, report.riskLevel)
        val applied = deviceConfig.applied.single()
        assertEquals(5L, applied.first)
        assertEquals(true to (540 to 1200), applied.second to applied.third)
        assertEquals(5L, deviceConfig.runtimeWindowVersion())
    }

    @Test
    fun `601执行-落盘失败如实失败不确认`() {
        val deviceConfig = FakeDeviceConfig(applyOk = false)
        val registry = ExecutorRegistry.of(RuntimeWindowConfigExecutor(deviceConfig))
        val report = CommandRunner(FakeUiDriver(FakeClock()), FakePauseGate()).execute(
            CommandIntent.DeviceRuntimeWindow("runtime_window", 5L, false, 60, 600),
            registry,
        )
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.ACTION_REJECTED, report.errorCode)
        assertTrue("落盘失败不得留版本（configAck 数据源不受污染）", deviceConfig.applied.isEmpty())
        assertEquals(null, deviceConfig.runtimeWindowVersion())
    }

    // ---- 注册表支持集 ----

    @Test
    fun `601在全量批注册表支持集`() {
        val supported = ExecutorRegistry.defaultFullBatch(testBindings()).supportedTypes
        assertTrue("全量批须含 601（DeviceSessionLoop 支持集单一事实源）", MessageTypes.DEVICE_RUNTIME_WINDOW in supported)
    }
}
