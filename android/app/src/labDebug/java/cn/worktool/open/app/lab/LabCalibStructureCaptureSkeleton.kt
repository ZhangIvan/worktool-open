/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app.lab

/**
 * W4-L3 DEC-2 预备件——结构采集命令的**入口骨架**（只入树，绝不执行）。
 *
 * 硬边界（与 WAVE4-MASTER-PLAN L3 卡一致）：
 * - **仅授权后执行**：DEC-2（聊天页/采集页实捕取证）在用户具体授权前，本骨架的
 *   [captureStructureOnce] 不可被任何入口调用；当前树内零调用点（含测试仅以合成
 *   StructureProbeNode 驱动纯逻辑，无设备/无树/无正文）。
 * - **不新增生产可触发面**：本文件位于 labDebug 源集（不进生产构建变体），且**不在
 *   任何 manifest 注册**（lab 构建也无广播/活动入口）——与既有 debug 通道
 *   （LabStructureSnapshotReceiver：DUMP 保护广播+nonce+30s 冷却）同族但更收紧：
 *   授权令牌（[CalibCaptureAuthorization]）缺省即 UNAUTHORIZED，无「先注册后授权」窗口。
 *   DEC-2 获批后的接线步骤（注册面/主机编排）见
 *   docs/delivery/DEC2-CALIB-STRUCTURE-RUNBOOK.md，不在本骨架内预置。
 *
 * 复用既有 debug 通道纪律：
 * - 授权令牌经 [CalibCaptureAuthorization.of] 校验铸造（authorizer ≤128 字节 + 64 位
 *   小写十六进制 token），伪造/缺省一律拒绝且不消耗额度；
 * - 额度（[CalibCaptureQuota]）：单屏读取 ≤2 次、全程合计 ≤6 次、相邻读取间隔
 *   ≥3000ms（对齐 g4-evidence 取证纪律「UI 动作 ≥3s 间隔」）；放行即计数
 *   （read-once 语义：预算内失败也消耗额度，防重试翻倍）；
 * - 读取复用 [LabStructureProbeCore.snapshot] 的预算与脱敏纪律：2s 时限/1000 节点/
 *   128KB/深度 20/子节点 200，输出仅 class/id/bounds/children/clickable/checked/
 *   editable/textLength——**绝不采集正文文本、描述或身份字段**；预算拒绝传播为
 *   PROBE:<code>，不产出部分结构；
 * - 停止条件即拒绝码：UNAUTHORIZED / QUOTA_* / PROBE:* 任一出现即停该屏采集，
 *   不自动重试、不补扫（对齐 EXECUTION-BASELINE「失败停不重试」）。
 */
internal class CalibCaptureAuthorization private constructor(
    val authorizedBy: String,
    val tokenHex: String,
) {
    companion object {
        /** 唯一铸造口：结构校验失败返回 null（不抛出、不降级）。 */
        fun of(authorizedBy: String, tokenHex: String): CalibCaptureAuthorization? {
            if (authorizedBy.isBlank() || authorizedBy.toByteArray(Charsets.UTF_8).size > 128) return null
            if (!Regex("[0-9a-f]{64}").matches(tokenHex)) return null
            return CalibCaptureAuthorization(authorizedBy, tokenHex)
        }
    }
}

/** 采集额度（读取次数上限）与间隔纪律；纯函数，无状态存储。 */
internal object CalibCaptureQuota {
    /** 单屏读取次数上限（一次成功即停；两次未成即按停止条件终止该屏）。 */
    const val MAX_READS_PER_SCREEN = 2

    /** 全程合计读取次数上限（跨屏不重置）。 */
    const val MAX_TOTAL_READS = 6

    /** 相邻读取最小间隔（毫秒）——同时约束操作员在两次读取之间的 UI 动作节奏。 */
    const val MIN_READ_INTERVAL_MS = 3000

    data class Snapshot(
        val totalReads: Int,
        val screenReads: Map<String, Int>,
        val lastReadAtMillis: Long?,
    )

    /** null=放行；否则返回拒绝码（间隔 → 单屏 → 全程，固定顺序保证可复现）。 */
    fun admit(state: Snapshot, screen: String, nowMillis: Long): String? = when {
        state.lastReadAtMillis != null && nowMillis - state.lastReadAtMillis < MIN_READ_INTERVAL_MS ->
            "QUOTA_INTERVAL_NOT_ELAPSED"
        (state.screenReads[screen] ?: 0) >= MAX_READS_PER_SCREEN -> "QUOTA_SCREEN_EXCEEDED"
        state.totalReads >= MAX_TOTAL_READS -> "QUOTA_TOTAL_EXCEEDED"
        else -> null
    }

    /** 放行即计数（read-once 语义：无论后续读取成败，额度已被消耗）。 */
    fun consume(state: Snapshot, screen: String, nowMillis: Long): Snapshot = Snapshot(
        totalReads = state.totalReads + 1,
        screenReads = state.screenReads + (screen to ((state.screenReads[screen] ?: 0) + 1)),
        lastReadAtMillis = nowMillis,
    )
}

/**
 * 结构采集入口骨架（仅授权后执行；当前零生产调用点、零 manifest 注册）。
 * [root] 为惰性读取口——树读取只发生在授权+额度双放行**之后**（与生产采集
 * 「同意/授权前置才读树」同序）。
 */
internal object LabCalibStructureCaptureSkeleton {

    /** 单次采集尝试结果：status 见类注释拒绝码词表；structure 仅 OK 时非空（脱敏行）。 */
    data class Attempt(val status: String, val structure: String?, val state: CalibCaptureQuota.Snapshot)

    fun captureStructureOnce(
        authorization: CalibCaptureAuthorization?,
        screen: String,
        state: CalibCaptureQuota.Snapshot,
        nowMillis: Long,
        root: () -> StructureProbeNode,
        current: () -> Boolean,
        clock: () -> Long = { nowMillis },
    ): Attempt {
        if (authorization == null) return Attempt("UNAUTHORIZED", null, state)
        CalibCaptureQuota.admit(state, screen, nowMillis)?.let { return Attempt(it, null, state) }
        val consumed = CalibCaptureQuota.consume(state, screen, nowMillis)
        return try {
            val rootNode = root()
            val structure = LabStructureProbeCore.snapshot(rootNode, rootNode.windowId, clock, current, nowMillis)
            Attempt("OK", structure, consumed)
        } catch (rejected: StructureProbeRejected) {
            Attempt("PROBE:${rejected.code}", null, consumed)
        } catch (failure: Exception) {
            Attempt("PROBE:READ_FAILED", null, consumed)
        }
    }
}
