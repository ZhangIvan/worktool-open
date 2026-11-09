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
 * - 线程退出：毒丸 + running 标志双路径（take 阻塞中的 worker 由毒丸唤醒退出）；
 *   任务异常不杀 worker（记 [onFault] 后继续下一条）。
 *
 * 独审 MAJOR-1 修复（每代队列隔离）：start() 每次分配**新**积压队列并让新 worker
 * 只消费该队列；shutdown() 对旧队列 clear+毒丸后弃置。旧 worker 的毒丸/抽干只
 * 发生在自己的退役队列上（submit 在锁内取当前队列，新提交永不上旧队列），跨代
 * 无毒丸互抢。旧 worker 可能仍在执行 shutdown 前抢到的任务——该任务由
 * DeviceSessionLoop.runAdmitted 的回路代次复核拒绝（不触 UI），保证任一时刻至多
 * 一个「当前代次」任务执行 UI。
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

    private val lock = Any()
    private val taskExecutionLock = Any()
    private var running = false
    private var backlog = ArrayBlockingQueue<Runnable>(capacity.coerceAtLeast(1))
    private var worker: Thread? = null
    private val generation = AtomicLong(0)

    override fun start() {
        synchronized(lock) {
            if (running) return
            running = true
            // 每代新队列：旧 worker/旧积压与新 worker 完全隔离（毒丸不跨代）
            backlog = ArrayBlockingQueue(capacity.coerceAtLeast(1))
            val workerBacklog = backlog
            val workerGeneration = generation.incrementAndGet()
            worker = thread(isDaemon = true, name = "$threadName-$workerGeneration") {
                drainLoop(workerBacklog)
            }
        }
    }

    override fun submit(task: Runnable): Boolean = synchronized(lock) {
        if (!running) false else backlog.offer(task)
    }

    override fun shutdown() {
        synchronized(lock) {
            if (!running) return
            running = false
            val retiring = backlog
            backlog = ArrayBlockingQueue(capacity.coerceAtLeast(1)) // 后续误 submit 直接落新空队列（running=false 时 submit 已拒绝）
            retiring.clear()
            retiring.offer(POISON) // 唤醒旧 worker 的 take()（不中断正在执行的任务）
            worker = null
        }
    }

    /** 只消费本代 [own] 队列：take → 执行；毒丸后抽干退役队列残余再退出。 */
    private fun drainLoop(own: ArrayBlockingQueue<Runnable>) {
        while (true) {
            val task = try { own.take() } catch (_: InterruptedException) { return }
            if (task === POISON) {
                drainRemaining(own)
                return
            }
            synchronized(taskExecutionLock) {
                val active = synchronized(lock) { running && backlog === own }
                if (active) runTask(task)
            }
        }
    }

    /**
     * 毒丸后清空退役队列即退出——残余任务**丢弃不执行**（独审 MAJOR-1 第二段：
     * shutdown 后不得再执行任何积压任务；shutdown/submit 竞态窗内挤入的提交同样
     * 丢弃。已开跑的单个在途任务跑到自然结束，是唯一允许的跨代执行残留）。
     */
    private fun drainRemaining(own: ArrayBlockingQueue<Runnable>) {
        while (true) {
            val next = try { own.poll() } catch (_: InterruptedException) { return }
            if (next == null) return
            // 丢弃（含极窗竞态挤入的提交）：stop 语义 = 积压不执行不自动重跑
        }
    }

    private fun runTask(task: Runnable) {
        try {
            task.run()
        } catch (t: Throwable) {
            // 任务异常不杀 worker：记观测口后继续（线程存活语义明确）。
            try { onFault?.invoke(t) } catch (_: Throwable) { /* observers cannot kill the worker */ }
        }
    }

    /** 测试/诊断面：当前积压任务数。 */
    fun backlogSize(): Int = synchronized(lock) { backlog.size }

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
