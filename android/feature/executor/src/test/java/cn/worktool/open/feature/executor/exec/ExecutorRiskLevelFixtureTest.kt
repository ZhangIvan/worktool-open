/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.exec

import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.feature.executor.fake.testBindings
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.intent.ExtendedCommandTypes
import cn.worktool.open.feature.executor.risk.RiskLevel
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 执行器自报风险级 vs 唯一事实源 protocol/fixtures/risk-levels.json（2026-11-26，FR-53 对齐）。
 * 以服务端为准：执行器若与服务端类型级不同，产品 App 目录（RiskLevels.of）、干跑报告与
 * 服务端审批面就会各说各话。207 的载荷级动态分级以执行器为单一事实源（含拉人 L1 / 仅公告 L0），
 * 用含拉人样本断言 L1。夹具外类型（设备扩展/未实现）必须 L2 fail-closed。
 */
class ExecutorRiskLevelFixtureTest {
    private val registry = ExecutorRegistry.defaultFullBatch(testBindings())

    /** 每个已登记执行器一条可构造的意图样本（与 FullBatchRegistryTest 同源，集中在此）。 */
    private val samples: Map<Int, CommandIntent> = mapOf(
        MessageTypes.STOP_AND_GO_HOME to CommandIntent.StopAndGoHome(),
        MessageTypes.LOOP_RECEIVE_NEW_MESSAGE to CommandIntent.ReceiveLoopSwitch(true),
        MessageTypes.SEND_MESSAGE to CommandIntent.SendText("群", "hi"),
        MessageTypes.REPLY_MESSAGE to CommandIntent.ReplyMessage(listOf("A"), "张三", "原文", 1, "回复"),
        MessageTypes.RELAY_MESSAGE to CommandIntent.RelayMessage(listOf("源"), "甲", "内容", 7, listOf("仑哥")),
        MessageTypes.INIT_GROUP to CommandIntent.InitGroup("新群"),
        MessageTypes.UPDATE_GROUP to CommandIntent.UpdateGroup("群", addMembers = listOf("张三")),
        MessageTypes.PUSH_MICRO_DISK_IMAGE to CommandIntent.PushMicroDiskImage(listOf("仑哥"), "logo2"),
        MessageTypes.PUSH_MICRO_DISK_FILE to CommandIntent.PushMicroDiskFile(listOf("仑哥"), "报告.pdf"),
        MessageTypes.PUSH_MICROPROGRAM to CommandIntent.UnimplementedCall(MessageTypes.PUSH_MICROPROGRAM),
        MessageTypes.PUSH_OFFICE to CommandIntent.UnimplementedCall(MessageTypes.PUSH_OFFICE),
        MessageTypes.PASS_ALL_FRIEND_REQUEST to CommandIntent.PassFriend(),
        MessageTypes.ADD_FRIEND_BY_PHONE to CommandIntent.AddFriendByPhone("13800000000", leavingMsg = "hi"),
        MessageTypes.SHOW_GROUP_INFO to CommandIntent.ShowGroupInfo("群"),
        MessageTypes.PUSH_FILE to CommandIntent.PushFile(listOf("仑哥"), "a.png", "https://x/a.png", "image"),
        MessageTypes.DISMISS_GROUP to CommandIntent.DismissGroup("群"),
        MessageTypes.ADD_FRIEND_BY_GROUP to CommandIntent.AddFriendByGroup("群", "成员"),
        MessageTypes.ADD_NEED_DEAL to CommandIntent.UnimplementedCall(MessageTypes.ADD_NEED_DEAL),
        MessageTypes.CLOCK_IN to CommandIntent.UnimplementedCall(MessageTypes.CLOCK_IN),
        MessageTypes.SWITCH_CORP to CommandIntent.SwitchCorp("B公司"),
        MessageTypes.PUSH_LINK to CommandIntent.PushLink(listOf("A"), "标题", "副标题", "https://x"),
        MessageTypes.MODIFY_GROUP_MEMBER_INFO to CommandIntent.ModifyGroupMemberInfo("群", "成员", markName = "m"),
        MessageTypes.RECALL_MESSAGE to CommandIntent.RecallMessage(listOf("A"), "原文", 1),
        MessageTypes.RELAY_MULTI_MESSAGE to CommandIntent.RelayMultiMessage(listOf("源"), listOf(CommandIntent.RelayItem("m", 1)), listOf("r")),
        MessageTypes.RELAY_MERGE_MESSAGE to CommandIntent.RelayMergeMessage(listOf("源"), listOf(CommandIntent.RelayItem("m", 1)), listOf("r")),
        MessageTypes.SEND_MULTI_MESSAGE to CommandIntent.SendMultiMessage(listOf(CommandIntent.OutboundMessage(1, "t")), listOf("r")),
        MessageTypes.SEND_MERGE_MESSAGE to CommandIntent.SendMergeMessage(listOf(CommandIntent.OutboundMessage(1, "t")), listOf("r")),
        MessageTypes.SCAN_QR_CODE to CommandIntent.UnimplementedCall(MessageTypes.SCAN_QR_CODE),
        MessageTypes.DELETE_CONTACT to CommandIntent.DeleteContact("联系人"),
        MessageTypes.ROBOT_LOG to CommandIntent.UnimplementedCall(MessageTypes.ROBOT_LOG),
        MessageTypes.ROBOT_ERROR_LOG to CommandIntent.UnimplementedCall(MessageTypes.ROBOT_ERROR_LOG),
        MessageTypes.ROBOT_CONTROLLER_TEST to CommandIntent.UnimplementedCall(MessageTypes.ROBOT_CONTROLLER_TEST),
        MessageTypes.ROBOT_QUEUE_CLEAR to CommandIntent.RobotQueueClear(),
        MessageTypes.GET_GROUP_INFO to CommandIntent.UnimplementedCall(MessageTypes.GET_GROUP_INFO),
        MessageTypes.GET_FRIEND_INFO to CommandIntent.UnimplementedCall(MessageTypes.GET_FRIEND_INFO),
        MessageTypes.GET_MY_INFO to CommandIntent.GetMyInfo(),
        MessageTypes.GET_GROUP_QRCODE to CommandIntent.UnimplementedCall(MessageTypes.GET_GROUP_QRCODE),
        MessageTypes.GET_RECENT_LIST to CommandIntent.UnimplementedCall(MessageTypes.GET_RECENT_LIST),
        MessageTypes.GET_CORP_LIST to CommandIntent.UnimplementedCall(MessageTypes.GET_CORP_LIST),
        MessageTypes.GET_ALL_FRIEND_INFO to CommandIntent.UnimplementedCall(MessageTypes.GET_ALL_FRIEND_INFO),
        MessageTypes.GET_ALL_GROUP_INFO to CommandIntent.UnimplementedCall(MessageTypes.GET_ALL_GROUP_INFO),
        MessageTypes.GET_LOCAL_FILE to CommandIntent.UnimplementedCall(MessageTypes.GET_LOCAL_FILE),
        MessageTypes.DEVICE_RUNTIME_WINDOW to CommandIntent.UnimplementedCall(MessageTypes.DEVICE_RUNTIME_WINDOW),
        MessageTypes.TYPE_CONSOLE_TOAST to CommandIntent.ConsoleToast(501013, "x"),
        ExtendedCommandTypes.DELETE_SINGLE_DIRECTIONAL_CONTACT to CommandIntent.DeleteSingleDirectionalContact(listOf("a", "b")),
        ExtendedCommandTypes.CLEAN_CACHE to CommandIntent.CleanCache(),
        ExtendedCommandTypes.SEND_BATCH_TEXT_MESSAGE to CommandIntent.SendBatchText(listOf("A"), listOf("t1", "t2")),
        ExtendedCommandTypes.CREATE_CUSTOMER_GROUP_LIVE_QRCODE to CommandIntent.CreateCustomerGroupLiveQrCode(null, emptyList(), "新客户群"),
        ExtendedCommandTypes.ADD_GROUP_BOARD_WEBPAGE to CommandIntent.AddGroupBoardWebpage("群", "https://x"),
        ExtendedCommandTypes.QR_CODE_JOIN_GROUP to CommandIntent.QrCodeJoinGroup("https://x/qr.jpg"),
        ExtendedCommandTypes.EXIT_GROUP to CommandIntent.ExitGroup("群"),
        ExtendedCommandTypes.DO_RECEIVE_NEW_MESSAGE to CommandIntent.TriggerReceiveNewMessage(),
        ExtendedCommandTypes.ROBOT_QUEUE_GET to CommandIntent.UnimplementedCall(ExtendedCommandTypes.ROBOT_QUEUE_GET),
        ExtendedCommandTypes.ROBOT_CONFIG_UPDATED to CommandIntent.UnimplementedCall(ExtendedCommandTypes.ROBOT_CONFIG_UPDATED),
        ExtendedCommandTypes.UPLOAD_LOG_FILE to CommandIntent.UnimplementedCall(ExtendedCommandTypes.UPLOAD_LOG_FILE),
        ExtendedCommandTypes.GET_MEETING_INFO to CommandIntent.UnimplementedCall(ExtendedCommandTypes.GET_MEETING_INFO),
        ExtendedCommandTypes.GET_GROUP_MEMBER_INFO to CommandIntent.UnimplementedCall(ExtendedCommandTypes.GET_GROUP_MEMBER_INFO),
        ExtendedCommandTypes.GET_DEVICE_RESOURCE to CommandIntent.UnimplementedCall(ExtendedCommandTypes.GET_DEVICE_RESOURCE),
        ExtendedCommandTypes.GET_LOG_SNIPPET to CommandIntent.UnimplementedCall(ExtendedCommandTypes.GET_LOG_SNIPPET),
        ExtendedCommandTypes.GET_GROUP_NAME_INFO to CommandIntent.UnimplementedCall(ExtendedCommandTypes.GET_GROUP_NAME_INFO),
    )

    private fun fixture(): Map<Int, String> {
        val file = File("../../../protocol/fixtures/risk-levels.json")
        if (!file.isFile) fail("fixture missing: ${file.absolutePath}")
        val obj = Json.parseToJsonElement(file.readText()).jsonObject
        val out = HashMap<Int, String>()
        for ((level, raw) in obj) {
            if (level == "_comment") continue
            (raw as JsonArray).forEach { out[it.jsonPrimitive.content.toInt()] = level }
        }
        return out
    }

    @Test
    fun `每个已登记执行器自报级别与夹具一致`() {
        val f = fixture()
        val checked = HashSet<Int>()
        val mismatches = ArrayList<String>()
        val missing = ArrayList<Int>()
        for ((type, intent) in samples) {
            val executor = registry.executorFor(type)
            if (executor == null) {
                // 样本存在但没有执行器：只有服务端未登记的类型才允许（否则是执行器缺失，不是分级问题）
                if (type in f) missing += type
                continue
            }
            checked += type
            val expected = f[type] ?: "L2"
            val got = executor.riskLevel(intent).name
            if (expected != got) mismatches += "type=$type ${executor.javaClass.simpleName}: 夹具=$expected 自报=$got"
        }
        val uncovered = (f.keys - checked).sorted()
        assertTrue("执行器缺失=$missing; 夹具类型未覆盖=$uncovered; 分级不符(${mismatches.size}):\n" + mismatches.joinToString("\n"),
            missing.isEmpty() && uncovered.isEmpty() && mismatches.isEmpty())
    }

    @Test
    fun `207 载荷级动态分级以执行器为单一事实源`() {
        val executor = registry.executorFor(MessageTypes.UPDATE_GROUP)!!
        assertEquals(RiskLevel.L0, executor.riskLevel(CommandIntent.UpdateGroup("群", addMembers = emptyList())))
        assertEquals(RiskLevel.L1, executor.riskLevel(CommandIntent.UpdateGroup("群", addMembers = listOf("张三"))))
    }

    @Test
    fun `夹具外类型一律L2`() {
        val f = fixture()
        val mismatches = ArrayList<String>()
        for (type in listOf(215, 216, 217, 231, 232, ExtendedCommandTypes.CLICK_RECOMMEND_ITEM, 305, 999)) {
            if (type in f) continue
            val executor = registry.executorFor(type) ?: continue
            val got = executor.riskLevel(CommandIntent.UnimplementedCall(type)).name
            if (got != "L2") mismatches += "type=$type ${executor.javaClass.simpleName}: 未登记须 L2, 自报=$got"
        }
        assertTrue("夹具外类型未 fail-closed:\n" + mismatches.joinToString("\n"), mismatches.isEmpty())
    }
}
