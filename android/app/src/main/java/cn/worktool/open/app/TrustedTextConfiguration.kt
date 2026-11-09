package cn.worktool.open.app

import cn.worktool.open.feature.executor.commands.SendScope
import cn.worktool.open.feature.executor.commands.TrustedTextUi

/** Explicit evidence configuration, NOT constructed by SessionRuntime or Android accessibility. */
data class TrustedTextConfiguration(val scope: SendScope, val ui: TrustedTextUi)
