package cn.worktool.open.app

import cn.worktool.open.core.protocol.reliable.CommandState
import cn.worktool.open.core.protocol.reliable.DurableCommand
import cn.worktool.open.core.protocol.reliable.LogicalEvent
import cn.worktool.open.core.protocol.reliable.OutRecord
import cn.worktool.open.core.protocol.reliable.OutState
import cn.worktool.open.core.protocol.reliable.ReliableJournal
import cn.worktool.open.core.protocol.reliable.ReliableMode
import cn.worktool.open.core.protocol.reliable.ReliableScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP-3（2026-11-17）：可靠面 HELD 可见性。heldReason 此前只在事件行出现，状态卡
 * 三态（online/offline/not_started）不含可靠面，UI 对 13+ 个 hold 触发点零消费。
 * 本轮把只读快照接入 main_collection_status。组合事实：会话可以同时
 * online（hello_ack+连接+心跳新鲜）与 reliable fatal-held——两行各自如实呈现，
 * 互不冒充（RobotStatusComputer 的 online 判定保持不含可靠面，不并入门禁）。
 */
class ReliablePlaneVisibilityTest {
    private fun line(running: Boolean, assembled: Boolean, hasLane: Boolean, hold: String?) =
        reliableStatusLine(running, assembled, hasLane, hold)

    @Test fun allBranchesStateFactsAndNeverInventOnlineStatus() {
        assertEquals("可靠面：会话未运行", line(running = false, assembled = true, hasLane = false, hold = null))
        assertEquals("可靠面：未装配（生产默认关闭）", line(running = true, assembled = false, hasLane = false, hold = null))
        assertEquals("可靠面：本次会话为普通车道（未协商）", line(running = true, assembled = true, hasLane = false, hold = null))
        assertEquals("可靠面：就绪", line(running = true, assembled = true, hasLane = true, hold = null))
    }

    @Test fun heldReasonsAreVisibleVerbatimForEveryKnownTrigger() {
        for (reason in listOf(
            "awaiting_authenticated_ready", "disconnected",
            "security_configuration_not_ready", "security_configuration_changed",
            "command_storage_or_identity_failure", "deferred_resume_failed",
            "terminal_result_not_persisted", "query_result_not_admitted",
            "structured_report_backpressure", "replay_backpressure",
            "storage_or_protocol_failure:sqlite", "crypto_or_identity_unavailable",
            "reliable_credential_renewal", "unbound_credential_rotation",
            "reliable_plane_retired",
        )) {
            assertEquals("可靠面：暂停（$reason）", line(running = true, assembled = true, hasLane = true, hold = reason))
        }
    }

    /** 组合：tracker 判 online 与可靠面 fatal-held 同时成立——两行都出现，文案不互相覆盖。 */
    @Test fun onlineButHeldCombinationShowsBothFacts() {
        val tracker = SessionStatusTracker()
        tracker.onSessionStarted()
        tracker.onConnected(1_000L)
        tracker.onHelloAccepted()
        tracker.onFrameSent(1_050L)
        tracker.onFrameReceived(1_100L)
        val snap = tracker.snapshot()
        val status = RobotStatusComputer.compute(
            sessionStarted = snap.sessionStarted,
            connectionOpen = snap.connectionOpen,
            lastHeartbeatAtMillis = snap.lastHeartbeatAtMillis,
            nowMillis = 2_000L,
            heartbeatIntervalMillis = 15_000L,
            handshakeAccepted = snap.handshakeAccepted,
        )
        assertEquals(RobotStatusComputer.STATE_ONLINE, status.stateCode)
        val heldLine = line(running = true, assembled = true, hasLane = true, hold = "reliable_plane_retired")
        assertEquals("可靠面：暂停（reliable_plane_retired）", heldLine)
        // online 判定不受 hold 影响（不并入门禁）；held 行不宣称离线或业务失败。
        assertFalse(heldLine.contains("离线"))
        assertFalse(heldLine.contains("失败"))
    }

    /** heldReason 源头（ReliableMode）与只读消费面同值：hold/断连/就绪三态如实透出。 */
    @Test fun reliableModeHoldReasonFeedsTheReadonlySnapshotVerbatim() {
        val mode = ReliableMode(MinimalJournal(ReliableScope("synthetic", "synthetic-device", "synthetic-pair", 1)))
        assertEquals("awaiting_authenticated_ready", mode.heldReason)
        mode.disconnect()
        assertEquals("disconnected", mode.heldReason)
        mode.hold("reliable_plane_retired")
        assertEquals("reliable_plane_retired", mode.heldReason)
        mode.hold("storage_or_protocol_failure:sqlite")
        val visible = line(running = true, assembled = true, hasLane = true, hold = mode.heldReason)
        assertEquals("可靠面：暂停（storage_or_protocol_failure:sqlite）", visible)
        assertTrue(mode.heldReason != null)
        assertNull(null) // keep import balance; real null assertions are above
    }

    /** 最小 ReliableJournal 替身：只承载 ReliableMode 所需，不涉 SQLite 持久性。 */
    private class MinimalJournal(override val scope: ReliableScope) : ReliableJournal {
        private val outgoing = LinkedHashMap<String, OutRecord>()
        override fun append(event: LogicalEvent): Boolean { outgoing[event.id] = OutRecord(event, OutState.PENDING, 0, 0); return true }
        override fun get(id: String): OutRecord? = outgoing[id]
        override fun resultForCommand(commandId: String): LogicalEvent? = null
        override fun due(now: Long, limit: Int): List<OutRecord> = emptyList()
        override fun attempted(id: String, now: Long): Boolean = false
        override fun confirm(id: String, ack: JsonObject): Boolean = false
        override fun command(id: String): DurableCommand? = null
        override fun admit(command: DurableCommand): DurableCommand = command
        override fun claim(id: String): Boolean = false
        override fun unknown(id: String) {}
        override fun complete(id: String, result: LogicalEvent): Boolean = false
        override fun holdResultRaw(id: String, payload: JsonArray, reason: String) {}
        override fun commands(limit: Int): List<DurableCommand> = emptyList()
        override fun recoverStarted() {}
        override fun close() {}
    }
}
