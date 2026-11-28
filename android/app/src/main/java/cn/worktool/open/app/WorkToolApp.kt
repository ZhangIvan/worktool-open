/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import android.app.Application

/**
 * 产品变体（debug/release）的进程入口（2026-11-28：采集校准档案构建期注入口的装载点）。
 *
 * 做且只做一件事：把 [ProductCaptureProfileAssembly] 给出的材料来源装进 [BundledCaptureProfiles.materialSource]。
 * - 默认构建（未带 -PworktoolCaptureProfile）：装配位是恒 null 形态 → 这里写入的是 null → 与没有本类时
 *   逐字等价（materialSource 默认就是 null；装配走生产常量 + APK 资产 → 采集关闭）。
 * - 带属性构建：装配位换成生成的「有提供者」形态 → 产品包携带一份已评审档案；它仍要过
 *   [BundledCaptureProfiles.load] 的全部校验，之后还要服务端授权 + 设备本机同意才会读到消息正文。
 *
 * labDebug 不运行本类：labDebug 清单叠加层把 application 指定为 LabApp（LabApp 自己装 LabCaptureProfile）。
 * 进程启动即装载（早于一切 Activity/Service/Receiver）：materialSource 是进程内易失态，只在某个页面装的话，
 * 进程重建后冷恢复的会话会误报「缺少审核通过的采集校准材料」（2026-11-28 独立审计在 lab 侧抓到过同一问题）。
 */
class WorkToolApp : Application() {

    override fun onCreate() {
        super.onCreate()
        BundledCaptureProfiles.materialSource = ProductCaptureProfileAssembly.source(this)
    }
}
