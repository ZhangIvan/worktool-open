/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * 已验证业务指令的串行执行队列（2026-11-09 503 闭环修复车道 A）：
 * 把耗时 UI 执行从连接回调线程（ReconnectingWsClient.guarded → onServerMessage
 * → onCommand）移入单线程有界队列——约 49s 的页面读取不再阻塞同锁心跳/确认帧/
 * 控制帧（此前 45s 会话不活跃超时被饿死触发重连）。
 *
 * 契约：
 * - 严格串行：单 worker 线程按提交序执行；多命令不并发操作页面；
 * - 有界：容量满 [submit] 返回 false——调用方（DeviceSessionLoop.admitCommand）
 *   必须明确拒绝/未知（显式失败回执），不得静默成功、不得无界积压；
 * - stop/重启不自动重跑：shutdown 丢弃积压任务；再次 start 起新 worker；
 *   残留旧 worker 由任务内代次复核（DeviceSessionLoop）兜底，不操作页面；
 * - 线程退出：毒丸 + running 标志双路径（take 阻塞中的 worker 由毒丸唤醒退出）；
 *   任务异常不杀 worker（记 [onFault] 后继续下一条）。
 *
 * [DirectCommandExecutionQueue]：提交线程内同步执行（JVM 级联测试确定性注入用；
 * 生产/Lab 装配不注入 → 默认本类真实队列）。
 */
interface CommandExecutionQueue {
    /** 启动 worker（幂等；stop 后可再次 start 起新 worker）。 */
    fun start()

    /**
     * 提交任务。false = 队列满或未启动/已停止（调用方明确拒绝，不得静默丢弃语义）。
     */
    fun submit(task: Runnable): Boolean

    /** 停止：丢弃积压、worker 退出；已开跑的任务跑到自然结束（不做中断执行）。 */
    fun shutdown()
}

/** 单线程有界串行执行队列（生产/Lab 默认装配）。 */
internal class SerialCommandExecutionQueue(
    /** 积压上限（≥1；满即 submit=false 由调用方明确拒绝）。 */
    private val capacity: Int = DEFAULT_CAPACITY,
    private val threadName: String = "wt-command-executor",
    /** 任务异常观测口（不参与控制流；吞异常继续下一条）。 */
    private val onFault: ((Throwable) -> Unit)? = null,
) : CommandExecutionQueue {

    private val backlog = ArrayBlockingQueue<Runnable>(capacity.coerceAtLeast(1))
    private val lock = Any()
    private var running = false
    private var worker: Thread? = null
    private val generation = AtomicLong(0)

    override fun start() {
        synchronized(lock) {
            if (running) return
            running = true
            val workerGeneration = generation.incrementAndGet()
            worker = thread(isDaemon = true, name = "$threadName-$workerGeneration") {
                drainLoop(workerGeneration)
            }
        }
    }

    override fun submit(task: Runnable): Boolean {
        synchronized(lock) { if (!running) return false }
        return backlog.offer(task) // 满=false：调用方明确拒绝
    }

    override fun shutdown() {
        synchronized(lock) {
            if (!running) return
            running = false
            backlog.clear()
            backlog.offer(POISON) // 唤醒 take() 阻塞中的 worker（不中断正在执行的任务）
            worker = null
        }
    }

    private fun drainLoop(workerGeneration: Long) {
        while (true) {
            val task = try { backlog.take() } catch (_: InterruptedException) { return }
            if (task === POISON) {
                // 毒丸后可能又有极少量并发入队（submit 与 shutdown 竞态窗口）——
                // 继续抽干到空再退出，任务内代次/停止复核兜底不执行旧代次。
                if (backoffDrain()) return
                continue
            }
            try {
                task.run()
            } catch (t: Throwable) {
                // 任务异常不杀 worker：记观测口后继续（线程存活语义明确）。
                onFault?.invoke(t)
            }
        }
    }

    /** 毒丸后再抽干；true = 队列已空，worker 退出。 */
    private fun backoffDrain(): Boolean {
        while (true) {
            val next = try { backlog.poll() } catch (_: InterruptedException) { return true }
            if (next == null) return true
            if (next === POISON) continue
            try { next.run() } catch (t: Throwable) { onFault?.invoke(t) }
        }
    }

    /** 测试/诊断面：当前积压任务数。 */
    fun backlogSize(): Int = backlog.size

    private companion object {
        /** 缺省积压上限：串行 UI 执行约 50s/条，8 条积压已远超 TTL 有效窗口。 */
        const val DEFAULT_CAPACITY = 8
        private val POISON = Runnable { }
    }
}

/** 提交线程同步执行（JVM 测试确定性注入；生产/Lab 不使用）。 */
internal class DirectCommandExecutionQueue : CommandExecutionQueue {
    @Volatile private var running = false
    override fun start() { running = true }
    override fun submit(task: Runnable): Boolean {
        if (!running) return false
        task.run() // 异常向上传播（同历史同步执行行为）
        return true
    }
    override fun shutdown() { running = false }
}
