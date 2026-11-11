/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

/**
 * 应用静态标识（T1.2）。
 * 包名遵循 ADR-04：`cn.worktool.open`（上游包名保留给上游，见 docs/00 §ADR）。
 */
object AppInfo {

    /**
     * Read the installed variant, including its Lab suffix.
     *
     * 2026-11-11 热修（P0-B 装后核验实证）：候选构建把完整 40 位 commit hash 嵌入
     * versionName（49 字符）→ hello capabilities.clientVersion 违反服务端冻结规则
     * 1~32 字符（4400 拒绝循环，设备日志 worktool_(2026_11_11).log 09:07 段）。
     * 协议规则权威不放松：客户端在边界处收敛——空白回退 [VERSION]、超长截断至 32
     * 字符（保语义前缀，丢 hash 尾部无损——完整身份以 APK sha256 为准）。
     */
    fun installedVersion(context: android.content.Context): String =
        sanitizeClientVersion(
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: VERSION,
        )

    /** hello clientVersion 边界收敛：非空、长度 ≤32（服务端 spec 冻结规则）。 */
    fun sanitizeClientVersion(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return VERSION
        return if (trimmed.length <= MAX_CLIENT_VERSION_CHARS) trimmed
        else trimmed.take(MAX_CLIENT_VERSION_CHARS)
    }

    /** 服务端 hello 校验上限（protocol spec：clientVersion 1~32 字符）。 */
    const val MAX_CLIENT_VERSION_CHARS: Int = 32

    /** applicationId，与 AndroidManifest/build.gradle.kts 保持一致。 */
    const val APPLICATION_ID: String = "cn.worktool.open"

    /** 里程碑版本（docs/03 §4：v0.1.0 = M4）。 */
    const val VERSION: String = "0.1.0"
}
