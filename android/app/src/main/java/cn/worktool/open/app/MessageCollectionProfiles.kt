package cn.worktool.open.app

import android.content.Context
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
    val readRoom:(UiNode)->VerifiedRoom?,
)

/** Exact-match registry. Descriptor hash proves only the source algorithm asset, not calibration.
 * Review-record bytes are independently pinned to a reviewer-selected record, whose page/room
 * evidence must be checked offline. No production record or revocation synchronization exists yet:
 * the empty registry is intentional and cannot be activated by receiving a server grant.
 */
internal class MessageCollectionProfiles(private val approved:List<ApprovedMessageTextProfile>, private val clock:()->Long=System::currentTimeMillis) {
    fun create(identity:MessageCalibrationIdentity,reviewRecord:ByteArray?=null,capture:()->UiNode?):VerifiedMessageExtractor? {
        val profile=approved.singleOrNull { it.identity==identity } ?: return null
        val a=profile.approval
        val appVersion="${identity.versionName}(${identity.versionCode})"
        val hash=Regex("[0-9a-f]{64}")
        if(!hash.matches(identity.assetSha256) || !hash.matches(a.reviewRecordSha256) ||
            !hash.matches(a.pageEvidenceSha256) || !hash.matches(a.roomReaderEvidenceSha256) ||
            reviewRecord==null || sha256(reviewRecord)!=a.reviewRecordSha256 ||
            !Regex("[A-Za-z0-9_.:-]{1,128}").matches(a.profileId) || a.title.isBlank() ||
            !withinUtf8(a.title,1024) || a.roomType !in 1..4 || !withinUtf8(appVersion,128))return null
        fun allowed():Boolean {
            val now=clock()
            return a.scopeKind=="display_title_class" && a.allowVisibleSnapshots &&
                a.allowSameTitleRooms && a.validFrom<=now && now<a.expiresAt &&
                runCatching { profile.authorizationCurrent() }.getOrDefault(false)
        }
        // Revocation denies new admissions and final publication. An already admitted bounded
        // extraction can finish reading in memory; no lock is held across accessibility Binder reads.
        // We do not promise to interrupt an in-flight read or erase already-read memory immediately.
        return VerifiedMessageExtractor { event ->
            if(!allowed())return@VerifiedMessageExtractor emptyList() // no tree read before authorization
            check(event.packageName=="com.tencent.wework" && event.className?.substringAfterLast('.') in ACTIVITIES)
            val root=capture() ?: error("No active tree")
            check(root.packageName=="com.tencent.wework" && root.windowId!=null && root.windowId==event.windowId)
            val room=profile.readRoom(root) ?: error("Unverified conversation")
            if(room.title!=a.title || room.roomType!=a.roomType || !allowed())
                return@VerifiedMessageExtractor emptyList() // scope BEFORE any message body traversal
            val messages=OriginalApkTextTreeProfile.parse(root)
            if(messages.isEmpty()) return@VerifiedMessageExtractor emptyList()
            check(messages.size in 1..100)
            var contentBytes=0
            for(message in messages) {
                val names=message.nameList ?: error("Missing sender names")
                val items=message.itemMessageList ?: error("Missing text items")
                check(message.sender==0 && message.textType==1 && names.size in 1..16 && items.size in 1..17)
                check(names.all { it.isNotBlank() && withinUtf8(it,4096) })
                check(items.withIndex().all { (i,item) ->
                    item.feature==(if(i==items.lastIndex)2 else 0) &&
                        item.text?.let { it.isNotBlank() && withinUtf8(it,32768) }==true
                })
                contentBytes+=names.sumOf { it.toByteArray(Charsets.UTF_8).size }+
                    items.sumOf { it.text!!.toByteArray(Charsets.UTF_8).size }
                check(contentBytes<=128*1024) // bound aggregate allocation before JSON materialization
            }
            val after=capture() ?: error("Window disappeared")
            check(after.packageName==root.packageName && after.windowId==root.windowId && profile.readRoom(after)==room) { "Window or room changed" }
            if(!allowed())return@VerifiedMessageExtractor emptyList()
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
            val wire=Json.encodeToString(WeworkMessageBeanSerializer,bean)
            // Go's canonical JSON additionally escapes HTML characters and U+2028/U+2029.
            // Check both byte budgets; never truncate a snapshot to fit the server contract.
            check(withinUtf8(wire,128*1024))
            val canonical=wire.replace("<","\\u003c").replace(">","\\u003e").replace("&","\\u0026")
                .replace("\u2028","\\u2028").replace("\u2029","\\u2029")
            check(withinUtf8(canonical,128*1024))
            listOf(bean)
        }
    }
    companion object {
        private fun withinUtf8(value:String,max:Int)=value.length<=max && value.toByteArray(Charsets.UTF_8).size<=max
        internal fun sha256(bytes:ByteArray)=java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
        private val ACTIVITIES=setOf("ExternalGroupMessageListActivity","ExternalWechatUserMessageListActivity","MessageListActivity")
        private val PRODUCTION_APPROVALS=emptyList<ApprovedMessageTextProfile>()
        private fun reviewedProductionProfile(context:Context):Pair<ApprovedMessageTextProfile,ByteArray>? {
            if(PRODUCTION_APPROVALS.isEmpty())return null // no package/files/tree reads while uncalibrated
            return runCatching {
                val installed=context.packageManager.getPackageInfo("com.tencent.wework",0)
                val candidate=PRODUCTION_APPROVALS.singleOrNull { it.identity.versionName==installed.versionName && it.identity.versionCode==installed.versionCode.toLong() } ?: return null
                val descriptor=context.assets.open("message-text-original-profile.json").use { it.readBytes() }
                check(sha256(descriptor)==candidate.identity.assetSha256)
                val review=context.assets.open("message-capture-review-${candidate.approval.profileId}.json").use { it.readBytes() }
                check(MessageCollectionProfiles(listOf(candidate)).create(candidate.identity,review) { null }!=null)
                candidate to review
            }.getOrNull()
        }
        /** Prepared off the UI thread. A server profile hash cannot create a reviewed entry. */
        fun productionReviewResolver(context:Context):(CaptureScope)->String? {
            val reviewed=reviewedProductionProfile(context)?.first
            return { scope -> reviewed?.takeIf { p->
                p.approval.validFrom<=System.currentTimeMillis() && System.currentTimeMillis()<p.approval.expiresAt &&
                p.approval.scopeKind=="display_title_class" && p.approval.allowSameTitleRooms && p.approval.allowVisibleSnapshots &&
                p.approval.profileId==scope.string("profileId") && p.identity.assetSha256==scope.string("profileHash") &&
                "${p.identity.versionName}(${p.identity.versionCode})"==scope.string("appVersion") &&
                p.approval.title==scope.title && p.approval.roomType==scope.roomType
            }?.approval?.reviewRecordSha256 }
        }
        fun production(context:Context, authorization:(MessageCaptureApproval,MessageCalibrationIdentity)->Boolean={_,_->false},capture:()->UiNode?):VerifiedMessageExtractor? {
            val (candidate,review)=reviewedProductionProfile(context) ?: return null
            val scoped=candidate.copy(authorizationCurrent={authorization(candidate.approval,candidate.identity)})
            return MessageCollectionProfiles(listOf(scoped)).create(scoped.identity,review) {
                val now=context.packageManager.getPackageInfo("com.tencent.wework",0)
                check(now.versionName==candidate.identity.versionName && now.versionCode.toLong()==candidate.identity.versionCode)
                capture()
            }
        }
    }
}
