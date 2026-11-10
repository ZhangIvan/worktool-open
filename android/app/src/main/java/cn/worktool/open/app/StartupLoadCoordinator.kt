/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.protocol.DeviceCredentials

/**
 * Background onStart loading with generation-scoped UI application.
 * Late results cannot revive a stopped session or attach ticks to a stopped Activity.
 * This does not move onCreate routing or SessionRuntime.start off the main thread;
 * cold-start latency and Android ANR acceptance remain separate work.
 */
class StartupLoadCoordinator {

    /** 加载轮次状态：IDLE（未开始）→ LOADING（后台在途）→ APPLIED（结果已回填）。 */
    enum class Phase { IDLE, LOADING, APPLIED }

    private val lock = Any()

    @Volatile
    private var phase: Phase = Phase.IDLE

    data class Ticket internal constructor(val generation: Long, val serverAddress: String?)
    private var generation = 0L
    private var autoStartAllowed = true

    fun phase(): Phase = phase

    /** One visible Activity lifetime and endpoint snapshot own each result. */
    fun beginLoad(serverAddress: String?): Ticket? = synchronized(lock) {
        if (phase == Phase.LOADING) return null
        phase = Phase.LOADING
        Ticket(++generation, serverAddress)
    }

    fun markApplied(ticket: Ticket, currentAddress: String?): Boolean = synchronized(lock) {
        if (phase != Phase.LOADING || ticket.generation != generation) return false
        if (ticket.serverAddress != currentAddress) {
            phase = Phase.IDLE
            generation++
            return false
        }
        phase = Phase.APPLIED
        true
    }

    /** Stop invalidates late UI work; explicit stop also suppresses this owner's autostart. */
    fun invalidate(suppressAutoStart: Boolean = false) = synchronized(lock) {
        generation++
        phase = Phase.IDLE
        if (suppressAutoStart) autoStartAllowed = false
    }

    fun mayAutoStart(): Boolean = synchronized(lock) { autoStartAllowed }

    /** 启动路由判定（与旧 onStart 逐序等价：先凭据后 server 地址，任一缺失进配对流）。 */
    sealed interface Decision {
        data class StartSession(val credentials: DeviceCredentials, val baseUrl: String) : Decision
        object RoutePairing : Decision
    }

    companion object {

        fun decide(credentials: DeviceCredentials?, serverAddress: String?): Decision {
            if (credentials == null) return Decision.RoutePairing
            val baseUrl = serverAddress ?: return Decision.RoutePairing
            return Decision.StartSession(credentials, baseUrl)
        }
    }
}
