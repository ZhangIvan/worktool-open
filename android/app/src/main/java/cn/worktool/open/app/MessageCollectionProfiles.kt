package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.core.protocol.WeworkMessageBean
import cn.worktool.open.core.protocol.SubMessageBean
import cn.worktool.open.core.protocol.WeworkMessageBeanSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*

internal data class MessageCalibrationIdentity(val versionName:String,val versionCode:Long,val assetSha256:String)
internal data class VerifiedRoom(val title:String,val roomType:Int)
/** A display-title class deliberately includes current and future same-title rooms, not an identity. */
internal data class MessageCaptureApproval(
    val profileId:String, val reviewRecordSha256:String,
    val pageEvidenceSha256:String, val roomReaderEvidenceSha256:String,
    val title:String, val roomType:Int, val validFrom:Long, val expiresAt:Long,
    val scopeKind:String="", val allowVisibleSnapshots:Boolean=false, val allowSameTitleRooms:Boolean=false,
)
internal data class ApprovedMessageTextProfile(
    val identity:MessageCalibrationIdentity, val approval:MessageCaptureApproval,
    val authorizationCurrent:()->Boolean = { false },
    /** 该档案的校准读取结构：行解析的结构常数取自这里（缺省=合成草稿，仅测试）。
     *  放在 readRoom 之前，保持 `ApprovedMessageTextProfile(identity, approval) { … }` 的尾随 lambda 写法不变。 */
    val roomReaderSpec: RoomPageStructure = RoomPageStructure.SYNTHETIC_UNCALIBRATED,
    val readRoom:(UiNode)->RoomReadResult.Verified?,
)

/** Binds a verified calibration to the consent gate before acquiring an accessibility tree. */
internal class MessageCollectionProfiles(private val approved:List<ApprovedMessageTextProfile>, private val clock:()->Long=System::currentTimeMillis) {
    fun create(
        identity: MessageCalibrationIdentity,
        reviewRecord: ByteArray? = null,
        versionCurrent: () -> Boolean,
        openAttempt: (Long) -> CaptureObservationAttempt?,
        capture: (Int) -> MessageCaptureWindowLease?,
        reject: (String) -> Unit = {},
        roomRejection: () -> String? = { null },
        eventWindowActive: (Int) -> String? = { null },
    ): VerifiedMessageExtractor? {
        val profile=approved.singleOrNull { it.identity==identity } ?: return null
        val a=profile.approval
        val appVersion="${identity.versionName}(${identity.versionCode})"
        val hash=Regex("[0-9a-f]{64}")
        if(!hash.matches(identity.assetSha256) || !hash.matches(a.reviewRecordSha256) ||
            !hash.matches(a.pageEvidenceSha256) || !hash.matches(a.roomReaderEvidenceSha256) ||
            reviewRecord==null || sha256(reviewRecord)!=a.reviewRecordSha256 ||
            !Regex("[A-Za-z0-9_.:-]{1,128}").matches(a.profileId) || a.title.isBlank() ||
            !withinUtf8(a.title,1024) || a.roomType !in 1..4 || !withinUtf8(appVersion,128))return null
        // 单次提取内「先到的原因胜出」：allowed()/isCurrent()/admitted() 内部给出的细原因码，不得被调用点
        // 紧接着写的粗原因码覆盖（2026-11-28 独立审计：此前是单槽「最后写入胜出」，细原因码永远到不了诊断）。
        var firstReason: String? = null
        fun deny(reason: String) { if (firstReason == null) firstReason = reason }
        fun allowed():Boolean {
            val now=clock()
            if (!(a.scopeKind=="display_title_class" && a.allowVisibleSnapshots && a.allowSameTitleRooms)) { deny("approval-flags"); return false }
            if (!(a.validFrom<=now && now<a.expiresAt)) { deny("approval-validity-window"); return false }
            val auth = runCatching { profile.authorizationCurrent() }
                .onFailure { deny("runtime-authorization-threw: ${it.javaClass.simpleName}") }
                .getOrDefault(false)
            if (!auth) { deny("runtime-authorization-false (see device events for the reason)"); return false }
            return true
        }
        // Revocation denies new admissions and final publication. An already admitted bounded
        // extraction can finish reading in memory; no lock is held across accessibility Binder reads.
        // We do not promise to interrupt an in-flight read or erase already-read memory immediately.
        fun isCurrent() = allowed() && versionCurrent() && allowed()
        val body = VerifiedMessageExtractor { event, generation ->
            if (!allowed()) { deny("not-authorized-or-out-of-validity"); return@VerifiedMessageExtractor null }
            // 非会话窗口事件（输入法、弹窗、企微侧边栏小窗口，以及携带控件类名的内容变化事件）是常态：
            // 安静跳过并记原因，而不是抛异常——2026-11-27 真机：异常会把会话事件的处理结果从诊断里冲掉。
            // 会话事件的识别按校准描述：默认要求类名 ∈ 已评审的会话 Activity；校准为 true 时窗口状态事件（32）
            // 只看来源包（MIUI 实测这类事件携带 FrameLayout 而不是 Activity 类名）。
            // MIUI/Android 12 实测（2026-11-28 事件画像 + 窗口清单）：会话窗口进入前台不发带 Activity 类名的窗口状态事件；
            // 唯一的 FrameLayout/32 来自右缘侧栏把手窗口（非激活）。可靠信号是校准的消息列表容器（ListView）的
            // 内容变化事件（会话显示期间 89 个）。因此类名不可信时的触发源 = 窗口状态事件 或 列表容器内容变化事件；
            // 两者都要先过「事件所属窗口是当前激活+获焦应用窗口」的元数据预检，再占用额度。
            val eventClass = event.className?.substringAfterLast('.')
            val calibrated = profile.roomReaderSpec
            val conversationEvent = event.packageName == WETARGET_PACKAGE && (
                eventClass in ACTIVITIES && event.eventType in EVENTS ||
                    calibrated.windowStateEventIgnoresClass && eventClass !in calibrated.nonConversationWindowClasses &&
                        (event.eventType == 32 || event.eventType == 2048 && eventClass == calibrated.listClass.substringAfterLast('.')))
            if (!conversationEvent)
            { deny("event-shape: not a reviewed WeCom conversation window event"); return@VerifiedMessageExtractor null }
            val eventWindowId = event.windowId?.takeIf { it >= 0 } ?: error("Unknown event window")
            // 类名不可信的窗口状态事件：占用一次性快照额度之前，先用窗口元数据确认事件所属窗口就是
            // 当前唯一的前台窗口（激活+获焦+应用类型，与 queryWindowEndpoint 的选窗规则同口径）。
            // 2026-11-28 真机：企微打开会话时来了 4 个 FrameLayout/32，第一个来自别的窗口 →
            // WINDOW_ID_MISMATCH 却已占额，真正的会话窗口事件随后 no-open-attempt。
            val notActive = if (eventClass in ACTIVITIES) null else eventWindowActive(eventWindowId)
            if (notActive != null)
            { deny("event-window-not-active: $notActive"); return@VerifiedMessageExtractor null }
            if (!isCurrent()) { deny("authorization-or-version-changed"); return@VerifiedMessageExtractor null }
            val attempt = openAttempt(generation) ?: run { deny("no-open-attempt"); return@VerifiedMessageExtractor null }
            fun admitted() = allowed() && attempt.current()
            if (!isCurrent() || !admitted()) { deny("attempt-not-admitted"); return@VerifiedMessageExtractor null }
            val lease = capture(eventWindowId) ?: error("No active tree")
            lease.use {
                val root = lease.initialRoot
                check(root.packageName == WETARGET_PACKAGE && root.windowId == eventWindowId) { "root-window-mismatch" }
                if (!admitted()) { deny("attempt-not-admitted-before-read"); return@VerifiedMessageExtractor null }
                val observed=profile.readRoom(root) ?: error("Unverified conversation: ${roomRejection() ?: "unknown rejection"}")
                val room=observed.room
                if(room.title!=a.title || room.roomType!=a.roomType || !admitted()) { deny("scope-mismatch: page title/room type differs from the approved scope");
                    return@VerifiedMessageExtractor null } // scope BEFORE
                val messages=OriginalApkTextTreeProfile.parseVerifiedRows(observed.rows,profile.roomReaderSpec)
                if(messages.isEmpty()) { deny("no-capturable-row"); return@VerifiedMessageExtractor null }
                check(messages.size in 1..100) { "message-count" }
                var contentBytes=0
                for(message in messages) {
                    val names=message.nameList ?: error("Missing sender names")
                    val items=message.itemMessageList ?: error("Missing text items")
                    check(message.sender==0 && message.textType==1 && names.size in 1..16 && items.size in 1..17) { "message-shape" }
                    check(names.all { it.isNotBlank() && withinUtf8(it,4096) }) { "sender-name-shape" }
                    check(items.withIndex().all { (i,item) ->
                        item.feature==(if(i==items.lastIndex)2 else 0) &&
                            item.text?.let { it.isNotBlank() && withinUtf8(it,32768) }==true
                    })
                    contentBytes+=names.sumOf { it.toByteArray(Charsets.UTF_8).size }+
                        items.sumOf { it.text!!.toByteArray(Charsets.UTF_8).size }
                    check(contentBytes<=128*1024) { "content-budget" } // bound aggregate allocation before JSON materialization
                }
                if (!isCurrent() || !attempt.current()) { deny("changed-before-publish"); return@VerifiedMessageExtractor null }
                val after = lease.confirmRoot()
                if (!admitted()) { deny("attempt-not-admitted-after-root"); return@VerifiedMessageExtractor null }
                check(after.packageName==root.packageName && after.windowId==root.windowId && profile.readRoom(after)?.room==room) { "Window or room changed: ${roomRejection() ?: "room differs after re-read"}" }
                if(!admitted()) { deny("not-admitted-after-window-confirm"); return@VerifiedMessageExtractor null }
                val bean=WeworkMessageBean(type=101,roomType=room.roomType,extras=mapOf(
                    "titleList" to JsonArray(listOf(JsonPrimitive(room.title))),
                    "messageList" to Json.encodeToJsonElement(ListSerializer(SubMessageBean.serializer()),messages),
                    "capture" to buildJsonObject {
                        put("version",1);put("semantics","visible_incoming_text_snapshot")
                        put("scopeKind",a.scopeKind);put("profileId",a.profileId)
                        put("profileHash",identity.assetSha256)
                        put("appVersion",appVersion)
                        put("observedAt",clock())
                    }))
                check(wireFits(bean)) { "wire-budget" }
                if (!isCurrent() || !attempt.current()) { deny("changed-before-publish"); return@VerifiedMessageExtractor null }
                lease.checkpoint()
                VerifiedMessageObservation(bean, attempt)
            }
        }
        return VerifiedMessageExtractor { event, generation ->
            firstReason = null
            try { body.extract(event, generation) } finally { firstReason?.let(reject) }
        }
    }
    companion object {
        internal fun wireFits(bean: WeworkMessageBean): Boolean {
            val wire = Json.encodeToString(WeworkMessageBeanSerializer, bean)
            if (!withinUtf8(wire, 128 * 1024)) return false
            // Go also escapes HTML characters and U+2028/U+2029.
            val canonical = wire.replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")
                .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
            return withinUtf8(canonical, 128 * 1024)
        }

        private fun withinUtf8(value:String,max:Int)=value.length<=max && value.toByteArray(Charsets.UTF_8).size<=max
        internal fun sha256(bytes:ByteArray)=java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
        private val EVENTS = setOf(32, 2048) // Window state/content events from the service subscription.
        private val ACTIVITIES=setOf("ExternalGroupMessageListActivity","ExternalWechatUserMessageListActivity","MessageListActivity")
    }
}
