/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

/**
 * 可靠面装配位（Wave11 §3.2/§3.4）——labDebug 源集形态（替换非 Lab 恒关实现：
 * src/reliablePlaneOff 目录形态挂 debug/release；源集叠加式 ⇒ 以目录粒度隔离）。
 *
 * 读 generated res `wt_lab_reliable_plane`（GenerateLabReliablePlaneRes：
 * -PworktoolLabReliablePlane / WORKTOOL_LAB_RELIABLE_PLANE，默认 ""=off）——非空=on。
 * 该值仅是使能标记；身份（realm/incarnation/tokenVersion）只能来自协商配对断言
 * （ControlledReliablePlane.install），配置不携带身份字段（DEC-11.3：钉扎=复活标签冒充面）。
 */
internal object ReliablePlaneAssembly {
    fun assembled(context: android.content.Context): Boolean =
        enabled(context.getString(R.string.wt_lab_reliable_plane))

    /** 变体逻辑（JVM 可测）：空白=off。 */
    internal fun enabled(labFlag: String): Boolean = labFlag.isNotBlank()
}
