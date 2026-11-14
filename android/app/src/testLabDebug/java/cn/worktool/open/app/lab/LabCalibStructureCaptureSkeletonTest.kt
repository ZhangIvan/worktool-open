/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W4-L3 — DEC-2 结构采集入口骨架的隔离 JVM 测试（骨架只入树不执行；本测试仅以
 * 合成 StructureProbeNode 驱动纯逻辑，绝无设备/树/正文，也不构成任何触发面）。
 *
 * 钉死面：未授权拒绝 / 额度三限（单屏/全程/间隔）/ 预算拒绝传播 / 授权+额度内
 * 返回脱敏结构行（无文本，只有 class/id/bounds/标志/textLength）。
 */
class LabCalibStructureCaptureSkeletonTest {

    private class Node(
        override val packageName: String? = "com.tencent.wework",
        override val windowId: Int = 7,
        override val className: String? = "android.widget.TextView",
        override val resourceId: String? = "com.tencent.wework:id/row",
        val children: MutableList<Node> = mutableListOf(),
        private val length: Int = 9,
    ) : StructureProbeNode {
        override val bounds = listOf(0, 0, 20, 30)
        override val childCount get() = children.size
        override val clickable = false
        override val checked = true
        override val editable = false
        override val textLength get() = length
        override fun child(index: Int) = children.getOrNull(index)
    }

    private fun authorization(token: String = "a".repeat(64)) = CalibCaptureAuthorization.of("dec2-authorizer", token)

    private val t0 = 1_793_664_000_000L

    @Test
    fun `authorization token factory refuses malformed authorizer or token`() {
        // 对照：完整授权令牌可以铸造（后续拒绝断言非恒真）。
        assertNotNull(authorization())
        assertNull(authorization(token = "not-hex"))
        assertNull(authorization(token = "a".repeat(63)))
        assertNull(authorization(token = "A".repeat(64))) // 仅小写十六进制
        assertNull(CalibCaptureAuthorization.of("", "a".repeat(64)))
        assertNull(CalibCaptureAuthorization.of(" ", "a".repeat(64)))
        assertNull(CalibCaptureAuthorization.of("签".repeat(43), "a".repeat(64))) // 129 bytes
    }

    @Test
    fun `capture is refused without a valid authorization regardless of quota state`() {
        val empty = CalibCaptureQuota.Snapshot(0, emptyMap(), null)
        // 缺省授权 / 伪造授权（工厂返回 null 已在上一测试钉死）一律 UNAUTHORIZED，
        // 且额度状态不被消耗。
        val refused = LabCalibStructureCaptureSkeleton.captureStructureOnce(
            null, "chat-page", empty, t0, ::Node, { true })
        assertEquals("UNAUTHORIZED", refused.status)
        assertEquals(empty, refused.state)
    }

    @Test
    fun `per-screen read limit is two and consumes quota even on budget rejection`() {
        var state = CalibCaptureQuota.Snapshot(0, emptyMap(), null)
        val auth = authorization()!!
        var now = t0
        fun attempt(): LabCalibStructureCaptureSkeleton.Attempt {
            val r = LabCalibStructureCaptureSkeleton.captureStructureOnce(
                auth, "chat-page", state, now, ::Node, { true })
            state = r.state
            return r
        }
        assertEquals("OK", attempt().status)
        now += 10_000
        assertEquals("OK", attempt().status)
        now += 10_000
        // 第三次读取超出单屏上限：拒绝且额度不再前进。
        assertEquals("QUOTA_SCREEN_EXCEEDED", attempt().status)
        assertEquals(2, state.screenReads["chat-page"])
        assertEquals(2, state.totalReads)
    }

    @Test
    fun `total read limit spans screens and interval between reads is enforced`() {
        val auth = authorization()!!
        var state = CalibCaptureQuota.Snapshot(0, emptyMap(), null)
        var now = t0
        for (screen in listOf("chat-page", "capture-page", "main-list")) {
            repeat(2) {
                val r = LabCalibStructureCaptureSkeleton.captureStructureOnce(
                    auth, screen, state, now, ::Node, { true })
                assertEquals("OK", r.status)
                state = r.state
                now += 10_000
            }
        }
        // 第六次之后：全程合计上限拒绝（换屏也不重置）。
        assertEquals("QUOTA_TOTAL_EXCEEDED",
            LabCalibStructureCaptureSkeleton.captureStructureOnce(
                auth, "extra-screen", state, now, ::Node, { true }).status)
        // 间隔未满 3000ms 的读取拒绝（新状态从零开始验证间隔维度）。
        val early = LabCalibStructureCaptureSkeleton.captureStructureOnce(
            auth, "chat-page", CalibCaptureQuota.Snapshot(0, emptyMap(), t0), t0 + 2999, ::Node, { true })
        assertEquals("QUOTA_INTERVAL_NOT_ELAPSED", early.status)
    }

    @Test
    fun `probe budget rejections propagate as refusal without structure payload`() {
        val auth = authorization()!!
        // 外包名树：LabStructureProbeCore 预算纪律拒绝并传播（不产出部分结构）。
        val foreign = LabCalibStructureCaptureSkeleton.captureStructureOnce(
            auth, "chat-page", CalibCaptureQuota.Snapshot(0, emptyMap(), null), t0,
            { Node(packageName = "synthetic.other") }, { true })
        assertEquals("PROBE:WINDOW_CHANGED", foreign.status)
        assertNull(foreign.structure)
        // 被拒绝的读取同样消耗额度（read-once 语义：放行即计数）。
        assertEquals(1, foreign.state.totalReads)
    }

    @Test
    fun `authorized capture returns desensitized structure lines without text`() {
        val auth = authorization()!!
        val captured = LabCalibStructureCaptureSkeleton.captureStructureOnce(
            auth, "chat-page", CalibCaptureQuota.Snapshot(0, emptyMap(), null), t0, ::Node, { true })
        assertEquals("OK", captured.status)
        val lines = captured.structure!!.lines().filter { it.isNotEmpty() }
        assertEquals(1, lines.size)
        // 形状沿 LabStructureProbeCore：只有 class/id/bounds/children/标志/textLength。
        assertTrue(lines.single().startsWith("0|android.widget.TextView|com.tencent.wework:id/row|"))
        assertTrue(lines.single().endsWith("|false|true|false|9"))
        assertTrue(!captured.structure!!.contains("text="))
    }
}
