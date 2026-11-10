/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.protocol.DeviceCredentials

/**
 * D1 主线程 Keystore 解密移后台：MainActivity onStart 启动加载的纯 JVM 状态机。
 *
 * 背景：onStart 每次回前台都会执行 `credentialStore.load()`（AndroidKeystore
 * AES-GCM 解密，硬件 keystore 往返）+ `WecomCompatCheck.readInstalledResult`
 * （PackageManager binder 查询）——两项阻塞调用原先落在主线程，构成 ANR 风险。
 * 修复 = 后台 Thread 执行、结果 post 回主线程应用（范式同 PairingActivity 测试连接）。
 *
 * 本类承担其中可单测的两件事：
 * 1. **在途加载去重**：加载未回填前重复 onStart 不重复派发（[beginLoad] 返回
 *    false），回填后（[markApplied]）再次 onStart 正常重查（凭据可能在后台被
 *    撤销/清除，不能缓存判定）；
 * 2. **启动路由判定**：[decide] 与旧 onStart 同序（凭据缺失 → 配对流；server
 *    地址缺失 → 配对流；双备 → 主界面自启会话）。
 *
 * 凭据就绪前的 UI 如实显示「加载中/未启动」，不阻塞主线程（行为等价性由
 * MainActivityStartupThreadingTest 按 WecomDetectionStateTest 的源码形态断言锁住）。
 */
class StartupLoadCoordinator {

    /** 加载轮次状态：IDLE（未开始）→ LOADING（后台在途）→ APPLIED（结果已回填）。 */
    enum class Phase { IDLE, LOADING, APPLIED }

    private val lock = Any()

    @Volatile
    private var phase: Phase = Phase.IDLE

    /** 当前轮次状态（测试/诊断观测）。 */
    fun phase(): Phase = phase

    /**
     * onStart 进入时调用：true = 应派发新一轮后台加载；false = 在途加载尚未回填，
     * 不重复派发（其结果回来时会自然应用最新状态）。
     */
    fun beginLoad(): Boolean = synchronized(lock) {
        if (phase == Phase.LOADING) return false
        phase = Phase.LOADING
        true
    }

    /** 后台结果回填主线程时调用：解锁下一次 onStart 再加载。 */
    fun markApplied() {
        synchronized(lock) { phase = Phase.APPLIED }
    }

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
