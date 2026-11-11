/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * FR-49 日期分区日志写入器（W-M6 落盘器，taskpack §3.2）：
 * - 文件名 `worktool_(yyyy_MM_dd).log`（**514 时间段模式的文件名正则依赖**——
 *   上游按 `…_(yyyy_MM_dd)_….log` 分区约定检索）；
 * - 30 天保留窗口（写入时惰性清理，无专职线程）；
 * - 供 [DevicePortImpls.Logs] 消费（301/302 尾读、510 打日包、514 双模式片段）。
 */
object LogStoreWriter {

    private const val RETAIN_DAYS = 30
    private const val MAX_FILE_BYTES = 8L * 1024 * 1024 // 单日护栏（尾部截断登记为截断场景）

    private fun fileNameFor(date: Date): String =
        // 2026-11-04 code review B1：原 "worktool_(yyyy_MM_dd).log" 传给 SimpleDateFormat
        // 时 o/l/g 为非法模式字符（构造即抛 IllegalArgumentException，被 runCatching
        // 吞掉 → 日志从未落盘）。改为日期段格式化 + 手工拼接常量部分。
        "worktool_(" + SimpleDateFormat("yyyy_MM_dd", Locale.US).format(date) + ").log"

    fun fileFor(dir: File, date: Date = Date()): File = File(dir, fileNameFor(date))

    /** 追加一行；建目录 + 跨天自动切文件 + 惰性清理旧窗口。 */
    fun appendLine(dir: File, clock: () -> Long, line: String) {
        runCatching { appendLineChecked(dir, clock, line) }
    }

    /** Strict consumer used when a command's success depends on the write, not best-effort telemetry. */
    @Synchronized
    fun appendLineChecked(dir: File, clock: () -> Long, line: String) {
        check(dir.isDirectory || dir.mkdirs()) { "Log directory unavailable" }
        val f = fileFor(dir, Date(clock()))
        if (f.isFile && f.length() > MAX_FILE_BYTES) {
            val keep = f.readLines().let { it.subList(it.size / 2, it.size) }
            f.writeText(keep.joinToString("\n", postfix = "\n"))
        }
        f.appendText(line + "\n")
        pruneOld(dir, clock)
    }

    /** 保留窗口清理（失败静默——日志面不阻断主流程）。 */
    private fun pruneOld(dir: File, clock: () -> Long) {
        runCatching {
            val cutoff = clock() - RETAIN_DAYS * 24L * 3600 * 1000
            dir.listFiles { f -> f.name.startsWith("worktool_(2") }?.forEach { f ->
                if (f.lastModified() < cutoff) f.delete()
            }
        }
    }

    /** 按契约日期（yyyy-MM-dd）取该日日志文件（不存在=null）。 */
    fun fileForContractDate(dir: File, logDate: String): File? {
        val name = "worktool_(" + logDate.replace("-", "_") + ").log"
        val f = File(dir, name)
        return f.takeIf { it.isFile }
    }

    /** 最近一个有内容的日志文件（301/302 尾读目标；无=null）。 */
    fun latestFile(dir: File): File? =
        dir.listFiles { f -> f.name.startsWith("worktool_(2") && f.length() > 0 }
            ?.maxByOrNull { it.name }

    /**
     * 510：单日打 zip（内层名 log_yyyy_MM_dd.zip 的实体=原日志文件名）。
     *
     * SR-06 打包脱敏（裁决 A-510，契约 docs/10-PARITY-PLAN.md:54「运维上报（脱敏 SR-06）」）：
     * 打包路径（非落盘路径）执行与 514 **同一规则集**（[LogExportPolicy] 单源，不另造规则）：
     * ① 敏感行整行排除（[LogExportPolicy.SENSITIVE_LINE]，反例=含敏感行的日志行入 zip 必须被排除）；
     * ② 保留行经 [LogRedactor.sanitize]（词表/手机号/长串遮蔽）；
     * ③ 容量预算=[LogExportPolicy.MAX_RAW_BYTES]（128 KiB，514 既有值——契约 docs/10:54 未定
     *    数值，按裁决取 514 同值，不发明新值）：原始（未压缩）字节超预算即**诚实截断**——
     *    停止纳入后续行并在包内追加 meta 尾行登记 truncated=true / excludedSensitiveLines /
     *    rawBytes / budgetBytes，不静默放大预算（514 诚实语义在 zip 文件通道的对应形态：
     *    514 经 meta.truncated 标记，510 经包内 meta 尾行标记）。
     * 输入侧无独立扫描预算：单日文件已由 [MAX_FILE_BYTES] 写入护栏约束（useLines 流式读取）。
     * 上传通道语义（W1 已接的真实 multipart 上传）不在本函数职责内——零改动。
     */
    fun dayZip(dir: File, logDate: String): ByteArray? {
        val f = fileForContractDate(dir, logDate) ?: return null
        return runCatching {
            java.io.ByteArrayOutputStream().use { bos ->
                ZipOutputStream(bos).use { zos ->
                    zos.putNextEntry(ZipEntry(f.name))
                    var rawBytes = 0L
                    var excludedSensitiveLines = 0
                    var truncated = false
                    f.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        for (line in lines) {
                            if (LogExportPolicy.SENSITIVE_LINE.containsMatchIn(line)) {
                                excludedSensitiveLines++
                                continue
                            }
                            val sanitized = cn.worktool.open.core.task.LogRedactor.sanitize(line)
                            val bytes = (sanitized + "\n").toByteArray(Charsets.UTF_8)
                            if (rawBytes + bytes.size > LogExportPolicy.MAX_RAW_BYTES) {
                                truncated = true
                                break
                            }
                            zos.write(bytes)
                            rawBytes += bytes.size
                        }
                    }
                    // meta 尾行（与 514 meta 同语义：truncated=false 也如实登记）。
                    val meta = "[ZCODE-LOG-PACKAGE] truncated=$truncated " +
                        "excludedSensitiveLines=$excludedSensitiveLines rawBytes=$rawBytes " +
                        "budgetBytes=${LogExportPolicy.MAX_RAW_BYTES} rules=LogExportPolicy(514-shared)"
                    zos.write((meta + "\n").toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                bos.toByteArray()
            }
        }.getOrNull()
    }
}
