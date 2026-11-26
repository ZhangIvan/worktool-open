/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.task

import cn.worktool.open.core.protocol.MessageTypes

/**
 * 动作来源与优先级（docs/02 §5.2 冻结序：**用户接管 > 服务端指令 > 本地规则**）。
 */
enum class Source {
    /** 用户手动接管操作（悬浮窗/控制台一键接管，FR-52）。 */
    USER_TAKEOVER,

    /** 服务端下发指令（模式 B 在线指令）。 */
    SERVER_COMMAND,

    /** 本地规则产物（关键词回复/好友通过/本地 cron，模式 A 核心）。 */
    LOCAL_RULE,
}

/** 来源优先级常量（数值大者胜出；docs/02 §5.2 优先级行，T3.3 ④ 冻结为常量）。 */
object SourcePriority {
    const val USER_TAKEOVER: Int = 300
    const val SERVER_COMMAND: Int = 200
    const val LOCAL_RULE: Int = 100

    fun of(source: Source): Int = when (source) {
        Source.USER_TAKEOVER -> USER_TAKEOVER
        Source.SERVER_COMMAND -> SERVER_COMMAND
        Source.LOCAL_RULE -> LOCAL_RULE
    }
}

/** 指令风险分级（docs/01 FR-53：L0 普通 / L1 批量发送、建群、拉人 / L2 解散群、删联系人、清队列）。 */
enum class RiskLevel { L0, L1, L2 }

/**
 * 协议指令 type → 风险级映射（FR-53 分级表；兜底口径三段式，对齐服务端
 * scheduler guard.go ClassifyRisk：分级表内→对应级；**端侧已实现**普通指令→L0；
 * 未登记类型→L2 fail-closed——docs/01 FR-53 裁决②「未登记类型默认按 L2
 * fail-closed」，原「未列入=按 L0」的 L0-default 已废止，登记后方可降级）。
 *
 * 定位（CR-t31-T31-R3 风险级口径对齐）：本表是**类型级兜底**——同一指令号的
 * **载荷级动态分级**（如 207 含拉人 → L1，见 feature:executor
 * UpdateGroupExecutor.riskLevel）更贴 FR-53 原文，以执行器侧为准；本表仅在
 * 执行器不可得时兜底，且须与服务端类型级表（server scheduler guard.go
 * riskClassByType，两级命名统一 L0/L1/L2）保持一致，不得同指令不同级。
 */
object RiskLevels {
    // 扩展段常量定义在 feature:executor（本模块不可依赖）→ 按号登记；名称见各自行尾注。
    private const val DELETE_SINGLE_DIRECTIONAL_CONTACT = 236
    private const val CLEAN_CACHE = 237
    private const val SEND_BATCH_TEXT_MESSAGE = 238
    private const val CREATE_CUSTOMER_GROUP_LIVE_QRCODE = 239
    private const val ADD_GROUP_BOARD_WEBPAGE = 240
    private const val EXIT_GROUP = 244
    private const val DO_RECEIVE_NEW_MESSAGE = 283
    private const val ROBOT_QUEUE_GET = 306
    private const val ROBOT_CONFIG_UPDATED = 307
    private const val UPLOAD_LOG_FILE = 510
    private const val GET_MEETING_INFO = 511
    private const val GET_GROUP_MEMBER_INFO = 512
    private const val GET_DEVICE_RESOURCE = 513
    private const val GET_LOG_SNIPPET = 514
    private const val GET_GROUP_NAME_INFO = 515

    fun of(commandType: Int): RiskLevel = when (commandType) {
        // L1：建群/拉人/加好友、批量发送、批量转发（FR-53 裁决①）
        MessageTypes.INIT_GROUP,
        MessageTypes.UPDATE_GROUP,
        MessageTypes.ADD_FRIEND_BY_PHONE,
        MessageTypes.ADD_FRIEND_BY_GROUP,
        MessageTypes.RELAY_MULTI_MESSAGE,
        MessageTypes.RELAY_MERGE_MESSAGE,
        MessageTypes.SEND_MULTI_MESSAGE,
        MessageTypes.SEND_MERGE_MESSAGE,
        -> RiskLevel.L1

        // L2：解散群、删联系人/单向好友、清队列、危险清理、批量文本、客户群活码、
        // 群公告网页、退群（FR-53 裁决②；236~244 为 REV-SRV-05 等显式裁决的 L2 门）
        MessageTypes.DISMISS_GROUP,
        MessageTypes.DELETE_CONTACT,
        MessageTypes.ROBOT_QUEUE_CLEAR,
        DELETE_SINGLE_DIRECTIONAL_CONTACT,
        CLEAN_CACHE,
        SEND_BATCH_TEXT_MESSAGE,
        CREATE_CUSTOMER_GROUP_LIVE_QRCODE,
        ADD_GROUP_BOARD_WEBPAGE,
        EXIT_GROUP,
        -> RiskLevel.L2

        // L0：已实现且服务端已登记的普通指令（FR-53 裁决③「其余已实现指令=L0」）。
        // 2026-11-26 对齐：此前本表只显式登记 11 型，其余 31 个已实现类型落 else→L2，
        // 与服务端 guard.go ClassifyRisk「同指令不同级」（产品 App 目录的风险标签随之显示 L2）。
        // 现按唯一事实源 protocol/fixtures/risk-levels.json 全量对齐（服务端权威）；
        // 两端各有对照测试（scheduler TestRiskLevelsFixtureParity / task-engine RiskLevelsFixtureTest），
        // 任一端单独改表即红。
        MessageTypes.STOP_AND_GO_HOME,
        MessageTypes.LOOP_RECEIVE_NEW_MESSAGE,
        MessageTypes.SEND_MESSAGE,
        MessageTypes.REPLY_MESSAGE,
        MessageTypes.RELAY_MESSAGE,
        MessageTypes.PUSH_MICRO_DISK_IMAGE,
        MessageTypes.PUSH_MICRO_DISK_FILE,
        MessageTypes.PUSH_MICROPROGRAM,
        MessageTypes.PUSH_OFFICE,
        MessageTypes.PASS_ALL_FRIEND_REQUEST,
        MessageTypes.SHOW_GROUP_INFO,
        MessageTypes.PUSH_FILE,
        MessageTypes.ADD_NEED_DEAL,
        MessageTypes.CLOCK_IN,
        MessageTypes.SWITCH_CORP,
        MessageTypes.PUSH_LINK,
        MessageTypes.MODIFY_GROUP_MEMBER_INFO,
        MessageTypes.RECALL_MESSAGE,
        MessageTypes.SCAN_QR_CODE,
        DO_RECEIVE_NEW_MESSAGE,
        MessageTypes.ROBOT_LOG,
        MessageTypes.ROBOT_ERROR_LOG,
        MessageTypes.ROBOT_CONTROLLER_TEST,
        ROBOT_QUEUE_GET,
        ROBOT_CONFIG_UPDATED,
        MessageTypes.GET_GROUP_INFO,
        MessageTypes.GET_FRIEND_INFO,
        MessageTypes.GET_MY_INFO,
        MessageTypes.GET_GROUP_QRCODE,
        MessageTypes.GET_RECENT_LIST,
        MessageTypes.GET_CORP_LIST,
        MessageTypes.GET_ALL_FRIEND_INFO,
        MessageTypes.GET_ALL_GROUP_INFO,
        MessageTypes.GET_LOCAL_FILE,
        UPLOAD_LOG_FILE,
        GET_MEETING_INFO,
        GET_GROUP_MEMBER_INFO,
        GET_DEVICE_RESOURCE,
        GET_LOG_SNIPPET,
        GET_GROUP_NAME_INFO,
        MessageTypes.DEVICE_RUNTIME_WINDOW,
        MessageTypes.TYPE_CONSOLE_TOAST,
        -> RiskLevel.L0

        // 未登记类型 → L2 fail-closed（FR-53 裁决②；与服务端 riskUnregistered
        // →RiskL2 一致，防新指令未分级裸奔。305 移除待执行指令刻意不登记：
        // 服务端 REV-SRV-05「305 同 304 L2 门」，端侧兜底同 L2。）
        else -> RiskLevel.L2
    }
}

/**
 * 运行期动作意图（规则/服务端指令归一后的执行单元）。
 * [commandType] = 协议指令 type（protocol/spec.md §4.2）。
 */
data class ActionIntent(
    val commandType: Int,
    val targetRoom: String? = null,
    val content: String? = null,
    val at: List<String> = emptyList(),
    /** 产生该意图的本地规则（服务端指令/用户接管为 null）。 */
    val ruleId: String? = null,
    val source: Source = Source.LOCAL_RULE,
)

/** 入站聊天消息事件快照（T3.1 消息监听 FR-01 的纯数据输入，JVM 可测）。 */
data class MessageEvent(
    val roomType: Int,
    val textType: Int,
    /** 会话名（候选字段 targetRoom，spec §4.4 待 T3.2 冻结）。 */
    val targetRoom: String?,
    /** 发送人显示名列表（spec §4.3 nameList）。 */
    val senderNames: List<String>,
    val text: String,
    val eventTimeMillis: Long,
)

/** 新好友请求事件快照（FR-15 输入；对应 Friend.newFriend/leavingMsg，spec §4.3）。 */
data class FriendRequestEvent(
    val friendName: String,
    val leavingMsg: String?,
    val eventTimeMillis: Long,
)

/** 服务端下发指令（模式 B 在线指令，引擎侧门禁/入队用）。 */
data class ServerCommand(
    val commandId: String,
    val commandType: Int,
    val targetRoom: String? = null,
    val content: String? = null,
    val receivedAtMillis: Long,
)

/** [RuleAction] → [ActionIntent] 归一（本地规则产物固定 source=LOCAL_RULE）。 */
fun RuleAction.toIntent(ruleId: String, fallbackTargetRoom: String? = null): ActionIntent = when (this) {
    is SendMessageAction -> ActionIntent(
        commandType = MessageTypes.SEND_MESSAGE,
        targetRoom = targetRoom ?: fallbackTargetRoom,
        content = content,
        at = at,
        ruleId = ruleId,
        source = Source.LOCAL_RULE,
    )
    is PassFriendAction -> ActionIntent(
        commandType = MessageTypes.PASS_ALL_FRIEND_REQUEST,
        content = greeting,
        ruleId = ruleId,
        source = Source.LOCAL_RULE,
    )
}
