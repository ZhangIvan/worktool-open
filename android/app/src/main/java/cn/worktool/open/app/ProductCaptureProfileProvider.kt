/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import android.content.Context

/**
 * 产品变体「已评审采集校准档案」的构建期注入口（2026-11-28）。
 *
 * 一份档案 = [BundledCaptureProfiles.CaptureMaterialSource]（档案包 + 描述档/复核记录的字节来源，二者成对）。
 * 本接口的实现**不在源码树里**：它由 `scripts/release/gen-capture-profile.py` 按已评审的档案 JSON 生成到一个
 * 目录，再以 `-PworktoolCaptureProfile=<目录>`（或环境变量 WORKTOOL_CAPTURE_PROFILE）在构建期加进 debug/release
 * 两个产品变体的 Kotlin 源集。不带属性 = 不编译任何实现：[ProductCaptureProfileAssembly] 取恒 null 形态，
 * [BundledCaptureProfiles.materialSource] 保持 null，产品行为逐字不变。
 *
 * 装载点：[WorkToolApp.onCreate] → [ProductCaptureProfileAssembly.source]。labDebug 永远不挂注入目录
 * （lab 验收走 LabCaptureProfile 自己的装配位，避免双份）。材料仍要过生产同一条装配路径的全部校验
 * （描述档键集/目标版本/复核记录哈希/有效期/签署），本接口不提供任何绕过；之后还要服务端授权 + 设备本机同意。
 * 流程与安全边界见 docs/ops/CAPTURE-PROFILE.md。
 */
internal interface ProductCaptureProfileProvider {
    /** 本包携带的档案材料来源；返回 null = 不装载（采集保持关闭）。[context] 供需要读 APK 资产的实现使用。 */
    fun source(context: Context): BundledCaptureProfiles.CaptureMaterialSource?
}
