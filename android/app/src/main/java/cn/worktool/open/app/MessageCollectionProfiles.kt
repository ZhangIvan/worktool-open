package cn.worktool.open.app

import android.content.Context
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.core.protocol.WeworkMessageBean
import kotlinx.serialization.json.JsonPrimitive

internal data class MessageCalibrationIdentity(val versionName:String,val versionCode:Long,val assetSha256:String)
internal data class VerifiedRoom(val title:String,val roomType:Int)
internal data class ApprovedMessageTextProfile(val identity:MessageCalibrationIdentity,val readRoom:(UiNode)->VerifiedRoom?)

/** Exact-match reviewed registry; production intentionally has no approved installed-version entry. */
internal class MessageCollectionProfiles(private val approved:List<ApprovedMessageTextProfile>) {
    fun create(identity:MessageCalibrationIdentity,capture:()->UiNode?):VerifiedMessageExtractor? {
        val profile=approved.singleOrNull { it.identity==identity } ?: return null
        check(Regex("[0-9a-f]{64}").matches(identity.assetSha256))
        return VerifiedMessageExtractor { event ->
            check(event.packageName=="com.tencent.wework" && event.className?.substringAfterLast('.') in ACTIVITIES)
            val root=capture() ?: error("No active tree")
            check(root.packageName=="com.tencent.wework" && root.windowId!=null && root.windowId==event.windowId)
            val room=profile.readRoom(root) ?: error("Unverified conversation")
            check(room.title.isNotBlank())
            val messages=OriginalApkTextTreeProfile.parse(root)
            if(messages.isEmpty()) return@VerifiedMessageExtractor emptyList()
            val after=capture() ?: error("Window disappeared")
            check(after.packageName==root.packageName && after.windowId==root.windowId && profile.readRoom(after)==room) { "Window or room changed" }
            listOf(WeworkMessageBean(type=101,roomType=room.roomType,subMessageList=messages,
                extras=mapOf("targetRoom" to JsonPrimitive(room.title))))
        }
    }
    companion object {
        private val ACTIVITIES=setOf("ExternalGroupMessageListActivity","ExternalWechatUserMessageListActivity","MessageListActivity")
        private val PRODUCTION_APPROVALS=emptyList<ApprovedMessageTextProfile>()
        fun production(context:Context,capture:()->UiNode?):VerifiedMessageExtractor? {
            if(PRODUCTION_APPROVALS.isEmpty())return null // no package query or tree capture while closed
            val installed=context.packageManager.getPackageInfo("com.tencent.wework",0)
            val candidate=PRODUCTION_APPROVALS.singleOrNull { it.identity.versionName==installed.versionName && it.identity.versionCode==installed.versionCode.toLong() } ?: return null
            val descriptor=context.assets.open("message-text-original-profile.json").use { it.readBytes() }
            val actualHash=java.security.MessageDigest.getInstance("SHA-256").digest(descriptor).joinToString("") { "%02x".format(it) }
            val actualIdentity=candidate.identity.copy(assetSha256=actualHash)
            return MessageCollectionProfiles(PRODUCTION_APPROVALS).create(actualIdentity) {
                val now=context.packageManager.getPackageInfo("com.tencent.wework",0)
                check(now.versionName==candidate.identity.versionName && now.versionCode.toLong()==candidate.identity.versionCode)
                capture()
            }
        }
    }
}
