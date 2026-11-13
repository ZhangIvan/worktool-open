/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.core.task.ActionExecutor
import cn.worktool.open.core.task.ActionIntent
import cn.worktool.open.core.task.ExecOutcome
import cn.worktool.open.core.task.LocalTaskEngine
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus

/**
 * T3.1 指令执行框架 ↔ T3.3 本地任务引擎 的装配适配器（app 接线层，车道合流点）。
 *
 * 职责（docs/02 §3 分工）：
 * - 把 T3.1 `CommandRunner/ExecutorRegistry`（意图→执行器路由→暂停门→计划执行）
 *   包成本引擎的 [ActionExecutor] 端口按指令号注册——本地规则（关键词回复 FR-39 /
 *   新好友通过 FR-15 / 本地 cron FR-38）产出的 [ActionIntent] 经同一执行面落地；
 * - FR-52 暂停语义分层：引擎侧（[cn.worktool.open.core.task.PauseManager]）管
 *   「在线指令只入队 + 显式确认恢复」，T3.1 `CommandRunner` 侧管「执行前/步间断点
 *   零副作用」——两侧经同一暂停状态源（app 装配时把引擎的 PauseManager 传给
 *   CommandRunner 的只读暂停门实现）保持一致；
 * - 真机 UiDriver = T3.1 侧接口（设备驱动归后续任务卡/W-M3R），本适配器只做
 *   意图映射与结果回传，不引入设备耦合。
 *
 * DEC-6 / CAP-LOCALRULE=RETIRED-BY-USER（2026-11-14 WAVE4-L2）：本地规则→执行面
 * 绑定随 LocalMode 一并退役，随迁 labDebug 源集（测试随迁 testLabDebug 不删：
 * LocalModeTest/FeatureExecutorBindingTest/SendTextBindingSafetyTest——其中
 * SendTextBindingSafetyTest 的「本地绑定不得绕过生产 203 拒绝」安全断言在 lab 侧继续生效）。
 */
object FeatureExecutorBinding {

    /** T3.1 执行面 → 引擎 ActionExecutor（单指令号一实例）。 */
    class RunnerActionExecutor(
        private val runner: CommandRunner,
        private val registry: ExecutorRegistry,
        override val supportedType: Int,
    ) : ActionExecutor {

        override fun execute(intent: ActionIntent): ExecOutcome {
            val normalized = mapIntent(intent)
                ?: return ExecOutcome(
                    success = false,
                    // 10xxx=格式/权限族（spec §4.3）；具体值暂定（错误码全表待 T3.2 冻结，spec §9 Q2）
                    errorCode = 101010,
                    errorReason = "本地规则意图 ${intent.commandType} 不在 T3.1 P0 意图映射内",
                )
            val report = runner.execute(normalized, registry)
            return when (report.status) {
                ExecutionStatus.SUCCEEDED -> ExecOutcome.OK
                // PAUSED 非 error 语义（FR-52）：错误码透传（PAUSED_BY_USER_TAKEOVER），
                // 引擎侧记账/上报保留「已尝试-被暂停」事实。
                ExecutionStatus.PAUSED, ExecutionStatus.FAILED -> ExecOutcome(
                    success = false,
                    errorCode = report.errorCode,
                    errorReason = report.errorReason,
                )
            }
        }
    }

    /** T3.1 只读暂停门 ← 引擎 PauseManager（app 装配时传给 CommandRunner 构造器）。 */
    class EnginePauseGate(private val engine: LocalTaskEngine) :
        cn.worktool.open.feature.executor.runtime.PauseManager {
        override fun isPaused(): Boolean = engine.pauseManager().isPaused
        override fun pauseSource(): String? = engine.pauseManager().pauseSource()
    }

    /**
     * 把 T3.1 注册面全部指令号绑定进引擎（幂等：后注册覆盖同号适配器）。
     * mapIntent 精确映射面（D4，2026-11-10 扩面）：docs/05 P0 首批中
     * [ActionIntent] 字段（targetRoom/content/at）可**无损确定**表达的 6 类——
     * 203 → SendText、212 → PassFriend、206 → InitGroup、501/502/509 查询面。
     *
     * fail-closed 保留面（mapIntent 返回 null → 执行面 101010）：
     * - 207 UpdateGroup：目标群可从 targetRoom 映射，但 upstream 契约要求
     *   announcement/groupRemark/addMembers 至少一项变更，[ActionIntent] 无任何一项的
     *   承载字段 → 映射只能产出零变更意图（IntentNormalizer 同型载荷亦判 Invalid
     *   「至少一项变更」），保持 fail-closed；
     * - 225 ModifyGroupMemberInfo：必填 memberName（及 markName/tagList 至少一项）
     *   在 [ActionIntent] 无承载字段 → 无法构造合法意图，保持 fail-closed；
     * - 其余 defaultFullBatch 类型：[ActionIntent] 窄字段面无法无损表达（如 227/228
     *   转发消息列表、229/230 批量结构、202 布尔开关），一律 fail-closed，
     *   待引擎意图面扩字段后逐类放开（非永久限制，CR 收口 C2 登记）。
     */
    fun bind(engine: LocalTaskEngine, runner: CommandRunner, registry: ExecutorRegistry) {
        registry.supportedTypes.forEach { type ->
            engine.registerExecutor(RunnerActionExecutor(runner, registry, type))
        }
    }

    /**
     * 引擎意图 → T3.1 强类型意图（映射面见 [bind] 精确清单；未覆盖返回 null →
     * 执行面报 101010 不支持，fail-closed）。
     *
     * 映射口径（原 APK 语义对照 docs/07 FR-02/09/15 行 + upstream 契约名，见
     * intent/PayloadFields 2026-11-05 冻结注）：只做**字段承载关系确定**的映射，
     * 不臆测（content≠公告/路径、at≠拉人名单）。
     */
    internal fun mapIntent(intent: ActionIntent): CommandIntent? = when (intent.commandType) {
        MessageTypes.SEND_MESSAGE -> intent.targetRoom?.let { room ->
            CommandIntent.SendText(
                targetRoom = room,
                content = intent.content ?: "",
                atList = intent.at,
            )
        }
        // FR-15：通过当前全部待处理好友请求（T3.1 语义；greeting 在 UI 自动化面无对应步骤）
        MessageTypes.PASS_ALL_FRIEND_REQUEST -> CommandIntent.PassFriend()
        // D4：206 建群——upstream 必填字段仅 groupName（新群名），ActionIntent.targetRoom
        // 即目标承载（与 203 同一承载语义）；selectList/announcement 无承载字段 → 缺省
        // （空拉人名单/无公告，均为 upstream 可选字段），不臆测 content→公告、at→拉人。
        // targetRoom 缺失/空白 = 必填字段不可得 → null（fail-closed）。
        MessageTypes.INIT_GROUP -> intent.targetRoom?.takeIf { it.isNotBlank() }?.let { name ->
            CommandIntent.InitGroup(groupName = name)
        }
        // D4：501 按名单查询——targetRoom 单名 → 单元素名单（同 203 titleList 单元素语义）；
        // 无 targetRoom = 空名单（IntentNormalizer 同型接受，执行器如实报「无枚举入口」
        // 失败，非静默虚构枚举）。
        MessageTypes.GET_GROUP_INFO -> CommandIntent.GetGroupList(
            groupNames = intent.targetRoom?.takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList(),
        )
        // D4：502 好友列表查询——无参意图，全默认（分页护栏取执行器侧 DEFAULT_MAX_PAGES）。
        MessageTypes.GET_FRIEND_INFO -> CommandIntent.GetFriendList()
        // D4：509 上传本地文件——filePath 无承载字段（content 不臆测映射为路径）→
        // null = 默认当前日志文件（upstream 语义，audit/02 F30）。
        MessageTypes.GET_LOCAL_FILE -> CommandIntent.GetLocalFile()
        else -> null
    }
}
