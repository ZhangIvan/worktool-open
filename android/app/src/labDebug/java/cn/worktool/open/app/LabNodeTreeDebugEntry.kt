/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import android.content.Intent
import android.view.View
import android.widget.Button

/**
 * DEC-4/E8（2026-11-14）：[NodeTreeDebugActivity] 迁 labDebug 源集后的 lab 专属
 * 入口装配。由 LabApp.onCreate 安装到 [labNodeTreeDebugEntryBinder]；MainActivity
 * 在 bindSettingsTab 把设置页调试按钮置 gone 后调用绑定器——lab 变体在此恢复
 * 按钮可见并绑定跳转。
 *
 * 产品变体（debug/release）不装载本文件：binder 恒 null → 按钮保持 gone、无活动
 * 类、清单无声明（三层一致，release 点击崩溃隐患随迁清偿）。
 */
fun installLabNodeTreeDebugEntry() {
    labNodeTreeDebugEntryBinder = { activity ->
        activity.findViewById<Button>(R.id.main_btn_open_debug)?.apply {
            visibility = View.VISIBLE
            setOnClickListener {
                activity.startActivity(Intent(activity, NodeTreeDebugActivity::class.java))
            }
        }
    }
}
