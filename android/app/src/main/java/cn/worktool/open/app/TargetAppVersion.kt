package cn.worktool.open.app

import android.content.Context
import android.os.Build

internal data class TargetAppVersion(val name: String, val code: Long) {
    override fun toString(): String = "$name($code)"
}

@Suppress("DEPRECATION")
internal fun installedTargetAppVersion(context: Context): TargetAppVersion? = runCatching {
    val installed = context.packageManager.getPackageInfo(WETARGET_PACKAGE, 0)
    val name = installed.versionName?.takeIf { it.isNotBlank() } ?: return null
    val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) installed.longVersionCode else installed.versionCode.toLong()
    if (code <= 0) return null
    TargetAppVersion(name, code)
}.getOrNull()
