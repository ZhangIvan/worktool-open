/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.core.task.ActionIntent
import cn.worktool.open.core.task.DryRunRunner
import cn.worktool.open.core.task.RiskLevel
import cn.worktool.open.core.task.RiskLevels
import cn.worktool.open.core.task.Source
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * 指令目录（产品冲刺 A 车道）：docs/05 §「P0 首批指令（v0.1.0）」行的端侧只读镜像
 * （[p0] 置顶快捷分组）+ 服务端权威目录 53 条（52 冻结基线+601 M3-4 追加）的同源全量镜像（[fixtureRows]，D2+P3）。
 *
 * 口径（如实登记）：
 * - P0 列出集 = docs/05 P0 行的全部指令号（101/102/203/206/207/225/212/501/502/509）；
 * - 全量目录数据源 = `protocol/fixtures/admin-command-examples.json`（单一事实源 =
 *   server/internal/admin/catalog.go adminCommandCatalog，Go 侧
 *   TestCatalogExamplesFixtureInSync 锁同步）；app 模块无法跨模块读 protocol/，
 *   故构建期双份拷贝：src/main/assets（APK 打包，运行时读取）+ src/test/resources
 *   （JVM 测试类路径），三份字节一致由 CommandCatalogFixtureTest 锁定；
 * - 风险级 = core:task-engine [RiskLevels]（FR-53 类型级兜底表，与服务端 guard.go
 *   两级命名统一）——**不在此另立分级**；101/102 为端→云上报类（无执行语义），
 *   不参与风险分级（risk=null，UI 显示「上报」）；全量目录行按同一 [RiskLevels]
 *   兜底（未登记类型如实显示 L2 fail-closed，不虚构降级）；
 * - 参数说明 = P0 行取 feature:executor [PayloadFields] 实际消费的候选字段；
 *   全量目录行取 fixture `example` 原文（最小可提交载荷，逐字节不漂移）；
 * - 「上次执行状态」由 SessionRuntime 从执行回执回调回填（无记录不代表未执行），
 *   本类只提供渲染归一 [lastStatusText]。
 */
object CommandCatalog {

    /** 一条目录行（对应指令列表页一行；101/102 等合并行按 docs/05 行式）。 */
    data class Row(
        /** 展示名（docs/05「能力」列）。 */
        val title: String,
        /** 指令号（多号合并行取主号）。 */
        val commandType: Int,
        /** 合并行全部指令号（如 101/102、501/502）。 */
        val allTypes: List<Int>,
        /** null = 上报类（无执行风险分级）。 */
        val risk: RiskLevel?,
        /** 参数说明（PayloadFields 候选字段口径）。 */
        val paramsNote: String,
        /** 上次执行回执：null = 内存快照中无执行结果记录，不能证明未执行。 */
        val lastOutcome: Outcome?,
    ) {
        /** Immutable, volatile UI record. Flags are evidence from that result, not settings. */
        data class Outcome(
            val success: Boolean,
            val errorCode: Int,
            val atMillis: Long,
            val commandType: Int? = null,
            val deviceDryRun: Boolean = false,
            val localTextSent: Boolean = false,
        )
    }

    /** P0 目录（docs/05 §P0 全行；顺序按 docs/05 表序）。 */
    fun p0(lastOutcomeByType: Map<Int, Row.Outcome> = emptyMap()): List<Row> = listOf(
        row(
            title = "新消息读取上报",
            primary = MessageTypes.TYPE_RECEIVE_MESSAGE_LIST,
            all = listOf(MessageTypes.TYPE_RECEIVE_MESSAGE_LIST, MessageTypes.TYPE_CONSOLE_TOAST),
            risk = null,
            note = "端→云自动上报（101 消息列表 / 102 控制台提示），无参数、不产生副作用",
            lastOutcomeByType = lastOutcomeByType,
        ),
        row(
            title = "发送消息（含@）",
            primary = MessageTypes.SEND_MESSAGE,
            all = listOf(MessageTypes.SEND_MESSAGE),
            risk = RiskLevels.of(MessageTypes.SEND_MESSAGE),
            note = "真实发送暂不可用：缺少可信发送证据适配器；干跑仅预览，不会发送。titleList（目标会话名单，单元素必填；候选别名 targetRoom 迁移期兼容）· receivedContent（正文，必填）· atList（@名单，可空）",
            lastOutcomeByType = lastOutcomeByType,
        ),
        row(
            title = "创建外部群",
            primary = MessageTypes.INIT_GROUP,
            all = listOf(MessageTypes.INIT_GROUP),
            risk = RiskLevels.of(MessageTypes.INIT_GROUP),
            note = "groupName（新群名，必填）· selectList（拉人名单，可空）· announcement（群公告，可空）",
            lastOutcomeByType = lastOutcomeByType,
        ),
        row(
            title = "修改群信息",
            primary = MessageTypes.UPDATE_GROUP,
            all = listOf(MessageTypes.UPDATE_GROUP),
            risk = RiskLevels.of(MessageTypes.UPDATE_GROUP),
            note = "groupName（目标群名；候选别名 targetRoom 迁移期兼容）· announcement（公告）· groupRemark（备注）· addMembers（拉人名单；拉人=L1）",
            lastOutcomeByType = lastOutcomeByType,
        ),
        row(
            title = "修改群成员（拉踢/备注）",
            primary = MessageTypes.MODIFY_GROUP_MEMBER_INFO,
            all = listOf(MessageTypes.MODIFY_GROUP_MEMBER_INFO),
            risk = RiskLevels.of(MessageTypes.MODIFY_GROUP_MEMBER_INFO),
            note = "groupName（目标群名，必填；候选别名 targetRoom 迁移期兼容）· memberName（成员名，必填）· markName（备注）· tagList（标签）",
            lastOutcomeByType = lastOutcomeByType,
        ),
        row(
            title = "新好友自动通过",
            primary = MessageTypes.PASS_ALL_FRIEND_REQUEST,
            all = listOf(MessageTypes.PASS_ALL_FRIEND_REQUEST),
            risk = RiskLevels.of(MessageTypes.PASS_ALL_FRIEND_REQUEST),
            note = "端侧本地规则动作（REST 不收，docs/05 AUD-WM3-09）；服务端下发的 212 同样由端侧全量通过",
            lastOutcomeByType = lastOutcomeByType,
        ),
        row(
            title = "群/好友列表查询",
            primary = MessageTypes.GET_GROUP_INFO,
            all = listOf(MessageTypes.GET_GROUP_INFO, MessageTypes.GET_FRIEND_INFO),
            risk = RiskLevels.of(MessageTypes.GET_GROUP_INFO),
            note = "只读查询（501 群列表 / 502 好友列表，分页上限 50 页）；结果经上报通道回传，不产生副作用",
            lastOutcomeByType = lastOutcomeByType,
        ),
        row(
            title = "上传本地文件/日志",
            primary = MessageTypes.GET_LOCAL_FILE,
            all = listOf(MessageTypes.GET_LOCAL_FILE),
            risk = RiskLevels.of(MessageTypes.GET_LOCAL_FILE),
            note = "filePath（目标文件路径；缺省 = 当前日志文件）——语义为上传指定文件（docs/05 F30）",
            lastOutcomeByType = lastOutcomeByType,
        ),
    )

    // ---- D2+P3 服务端权威目录同源（52 条全量镜像） ----

    /** fixture 目录条目（`admin-command-examples.json` commands 数组一项的只读形态）。 */
    data class FixtureEntry(
        val type: Int,
        val name: String,
        val example: String,
    )

    /**
     * 解析 fixture 文本（UTF-8 JSON，形状 = {"$comment":…, "commands":[{type,name,example}…]}）。
     * 形状/字段缺失 = 数据损坏，fail-loud 抛错（目录资产随 APK 打包且有三份字节锁，
     * 运行期不应损坏；静默吞错会让目录页凭空缺行且无从发现）。
     */
    fun parseFixture(fixtureText: String): List<FixtureEntry> {
        val commands = Json.parseToJsonElement(fixtureText).jsonObject["commands"]?.jsonArray
            ?: error("目录 fixture 缺 commands 数组")
        return commands.map { element ->
            val o = element.jsonObject
            val type = o["type"]?.jsonPrimitive?.longOrNull?.toInt()
                ?: error("目录 fixture 条目缺/非法 type：$o")
            FixtureEntry(
                type = type,
                name = o["name"]?.jsonPrimitive?.content ?: error("目录 fixture 条目 $type 缺 name"),
                example = o["example"]?.jsonPrimitive?.content ?: error("目录 fixture 条目 $type 缺 example"),
            )
        }
    }

    /**
     * 全量目录行（fixture 顺序逐条映射，D2+P3 主界面指令 tab 全量段数据源）：
     * - title = fixture `name`（名称不另译，防双名漂移）；
     * - paramsNote = fixture `example` 原文（说明 = 最小可提交载荷示例）；
     * - risk = [RiskLevels] 类型级兜底（未登记类型如实 L2 fail-closed）；
     * - lastOutcome 按 type 从执行回填快照查（与 P0 行同源，缺记录≠未执行）。
     */
    fun fixtureRows(
        fixtureText: String,
        lastOutcomeByType: Map<Int, Row.Outcome> = emptyMap(),
    ): List<Row> = fixtureRows(parseFixture(fixtureText), lastOutcomeByType)

    /** [fixtureRows] 的已解析条目形态（UI 每秒刷新复用解析缓存，不重复 parse）。 */
    fun fixtureRows(
        entries: List<FixtureEntry>,
        lastOutcomeByType: Map<Int, Row.Outcome> = emptyMap(),
    ): List<Row> = entries.map { entry ->
        Row(
            title = entry.name,
            commandType = entry.type,
            allTypes = listOf(entry.type),
            risk = RiskLevels.of(entry.type),
            paramsNote = entry.example,
            lastOutcome = lastOutcomeByType[entry.type]?.copy(commandType = entry.type),
        )
    }

    /** 目录行风险标签（UI 渲染；null=上报类）。 */
    fun riskLabel(risk: RiskLevel?): String = when (risk) {
        null -> "上报"
        RiskLevel.L0 -> "L0"
        RiskLevel.L1 -> "L1"
        RiskLevel.L2 -> "L2"
    }

    /** Local result meaning only; neither preview nor local observation confirms delivery. */
    fun lastStatusText(outcome: Row.Outcome?): String {
        if (outcome == null) return "暂无执行结果记录（不代表未执行）"
        val failure = "失败(code=${outcome.errorCode})"
        // Only 203 gains evidence semantics. Every other/unknown type keeps its old boolean status.
        if (outcome.commandType != MessageTypes.SEND_MESSAGE) {
            return if (outcome.success) "成功" else failure
        }
        // A 203 report must not hide failure evidence behind inconsistent success/observation flags.
        val failed = !outcome.success || outcome.errorCode != 0
        if (outcome.deviceDryRun) {
            val preview = "设备预览声明（非发送确认；收件方状态未知）"
            return if (failed) "$failure；$preview" else preview
        }
        val local = when {
            failed -> failure
            outcome.localTextSent -> "本机发送观察"
            else -> "本机报告成功"
        }
        return "$local（收件方状态未知）"
    }

    /**
     * 干跑预览（详情页「干跑」按钮）：task-engine [DryRunRunner]（FR-54 同引擎同路径，
     * 仅 policy 分叉）产出「将要做什么」报告，零副作用。注：服务端控制台的干跑
     * （docs/05 203/206/207/501/502/509 干跑取证 = 服务端代行）与端侧本地预览共用
     * 同一风险级口径 [RiskLevels]。
     */
    fun dryRunPreview(row: Row, clock: () -> Long): DryRunRunner.DryRunReport =
        DryRunRunner(clock).report(
            ActionIntent(
                commandType = row.commandType,
                source = Source.USER_TAKEOVER, // 用户在 App 详情页手动发起的预览
            ),
        )

    private fun row(
        title: String,
        primary: Int,
        all: List<Int>,
        risk: RiskLevel?,
        note: String,
        lastOutcomeByType: Map<Int, Row.Outcome>,
    ) = Row(title, primary, all, risk, note,
        // Older three-field records get their known command context from the catalog key.
        // Copying leaves the runtime snapshot and its historical flags untouched.
        lastOutcomeByType[primary]?.copy(commandType = primary),
    )
}
