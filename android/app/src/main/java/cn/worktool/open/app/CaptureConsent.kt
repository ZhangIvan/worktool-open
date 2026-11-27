package cn.worktool.open.app

import cn.worktool.open.core.protocol.WeworkMessageBean
import kotlinx.serialization.json.*

/** Explicit zcode extension. A title class is NOT a stable conversation identity. */
internal data class CaptureScope(val raw:JsonObject) {
    val id get()=raw.getValue("grantId").jsonPrimitive.content
    val title get()=raw.getValue("title").jsonPrimitive.content
    val roomType get()=raw.getValue("roomType").jsonPrimitive.int
    val expiresAt get()=raw.getValue("expiresAt").jsonPrimitive.long
    val singleSnapshot get() = raw["captureMode"] == JsonPrimitive(SINGLE_SNAPSHOT)
    val serverSpent get() = raw["budgetSpent"] == JsonPrimitive(true)
    fun string(key:String)=raw.getValue(key).jsonPrimitive.content
    fun fingerprint(identity:String,review:String)=MessageCollectionProfiles.sha256(
        (identity+"\n"+review+"\n"+JsonObject(raw.toSortedMap()).toString()).toByteArray(Charsets.UTF_8))
    companion object {
        private val fields=setOf("grantId","profileId","profileHash","appVersion","title","roomType","scopeKind",
            "allowVisibleSnapshots","allowSameTitleRooms","approvedAt","expiresAt")
        const val SINGLE_SNAPSHOT = "single_snapshot_v1"
        private val budgetFields = setOf("captureMode", "budgetSpent")
        fun parse(value:JsonElement,serverTime:Long):CaptureScope {
            val o = value.jsonObject
            if (o.keys != fields) {
                check(o.keys == fields + budgetFields && o["captureMode"] == JsonPrimitive(SINGLE_SNAPSHOT))
                check(o["budgetSpent"] == JsonPrimitive(false) || o["budgetSpent"] == JsonPrimitive(true))
            }
            fun str(k:String):String { val p=o.getValue(k).jsonPrimitive;check(p.isString);return p.content }
            check(Regex("[0-9a-f]{32}").matches(str("grantId")))
            check(Regex("[A-Za-z0-9_.:-]{1,128}").matches(str("profileId")))
            check(Regex("[0-9a-f]{64}").matches(str("profileHash")))
            check(str("appVersion").isNotBlank() && str("appVersion").toByteArray(Charsets.UTF_8).size<=128)
            check(str("title").isNotBlank() && str("title").toByteArray(Charsets.UTF_8).size<=1024)
            check(str("scopeKind")=="display_title_class")
            for(k in listOf("allowVisibleSnapshots","allowSameTitleRooms"))check(o[k]==JsonPrimitive(true))
            for(k in listOf("roomType","approvedAt","expiresAt"))check(!o.getValue(k).jsonPrimitive.isString)
            check(o.getValue("roomType").jsonPrimitive.int in 1..4)
            val start=o.getValue("approvedAt").jsonPrimitive.long;val end=o.getValue("expiresAt").jsonPrimitive.long
            check(start>0 && start<=serverTime && end>serverTime && end-start<=86400000L)
            return CaptureScope(o)
        }
    }
}
internal data class CaptureConsentRow(
    val id: String,
    val title: String,
    val expiresAt: Long,
    val available: Boolean,
    val approved: Boolean,
    val profileId: String,
    val appVersion: String,
    internal val scopeFingerprint: String,
    internal val reviewFingerprint: String?,
    val singleSnapshot: Boolean = false,
    val serverSpent: Boolean = false,
    val localBudget: CaptureAttemptBudget.Status? = null,
    internal val decision: CaptureConsentDecision? = null,
)

/** Memory-only local consent. No network or disk work under this lock.
 * Lease expiration is anchored to request monotonic time, not response arrival. */
internal class CaptureConsent(
    private val identity:String,
    private val reviewFor:(CaptureScope)->String?,private val wall:()->Long,
    private val monotonic:()->Long,private val nonce:()->String={java.util.UUID.randomUUID().toString().replace("-","")},
) {
    private data class Approval(val fingerprint:String,val expiresAt:Long)
    // Grant IDs locate local decisions even when the current review is unavailable or changed.
    // The full fingerprint remains mandatory for every read/renewal authorization.
    private val approvals=mutableMapOf<String,Approval>()
    private var scopes=emptyList<CaptureScope>()
    private var active=false;private var generation:Long?=null;private var leaseEnd=0L
    private var pending:String?=null;private var requestAt=0L;private var nextAt=0L
    private var status="未同步：请明确刷新服务器范围；不会自动探测"
    @Synchronized fun stop(reason:String="已停止；需要明确重新刷新") {
        approvals.clear();active=false;generation=null;leaseEnd=0;pending=null;scopes=emptyList();status=reason
    }
    @Synchronized fun isActive()=active
    @Synchronized fun pendingMatches(current:Long,n:String)=active && generation==current && pending==n && monotonic()-requestAt in 0 until 10000
    @Synchronized fun rejectRequest(current:Long,n:String) {
        if(active && generation==current && pending==n)stop("范围请求未被接纳；不会重发，请明确重新刷新")
    }
    @Synchronized fun begin(current:Long?):Pair<Long,String>? {
        stop()
        if(current==null){status="不可同步：需要已确认的加密会话";return null}
        active=true;generation=current;return request(current)
    }
    private fun request(current:Long):Pair<Long,String> {
        val n=nonce();check(Regex("[0-9a-f]{32}").matches(n));pending=n;requestAt=monotonic();nextAt=requestAt+5000
        status="等待签名范围响应";return current to n
    }
    @Synchronized fun tick(current:Long?):Pair<Long,String>? {
        if(!active)return null
        if(current==null || current!=generation){stop("会话已断开或切换，范围已关闭");return null}
        val now=monotonic()
        if((pending!=null && now-requestAt>=10000) || (leaseEnd!=0L && now>=leaseEnd)) {
            stop("授权同步超时或短租约过期；请重新刷新");return null
        }
        return if(pending==null && now>=nextAt)request(current) else null
    }
    @Synchronized fun receive(current:Long,body:JsonObject?) {
        if(!active)return
        try {
            val receivedAt = monotonic()
            val previousLeaseEnd = leaseEnd
            check(previousLeaseEnd == 0L || receivedAt < previousLeaseEnd)
            check(current==generation && pending!=null && receivedAt-requestAt in 0 until 10000)
            val b=body ?: error("Invalid frame")
            check(b.keys==setOf("type","request","nonce","status","serverTime","leaseExpiresAt","scopes"))
            check(b["type"]==JsonPrimitive(904) && b["request"]==JsonPrimitive("capture_scope_v1") && b["nonce"]==JsonPrimitive(pending))
            pending=null // every matching response is single-use; failure below closes the whole lease
            val time=b.getValue("serverTime").jsonPrimitive;val end=b.getValue("leaseExpiresAt").jsonPrimitive
            check(!time.isString && !end.isString)
            val server=time.long;val expires=end.long
            check(server>0 && server in (wall()-30000)..(wall()+30000))
            val list=b.getValue("scopes").jsonArray;check(list.size<=16)
            if(b["status"]!=JsonPrimitive("ok")) {
                check(b["status"] in listOf(JsonPrimitive("disabled"),JsonPrimitive("unavailable")) && expires==server && list.isEmpty())
                approvals.clear();stop("服务器未开放此能力，已关闭本地范围");return
            }
            check(expires-server==10000L)
            val incoming=list.map { CaptureScope.parse(it,server) };check(incoming.map { it.id }.distinct().size==incoming.size)
            if(incoming.isEmpty()){approvals.clear();stop("服务器范围为空，已撤销本地读取资格");return}
            val validFingerprints = incoming.filterNot { it.serverSpent }
                .mapNotNull { scope -> reviewFor(scope)?.let { scope.fingerprint(identity, it) } }.toSet()
            val renewedLeaseEnd = requestAt + minOf(10_000L, incoming.minOf { it.expiresAt-server })
            val reviewedAt = monotonic()
            check(reviewedAt < renewedLeaseEnd && (previousLeaseEnd == 0L || reviewedAt < previousLeaseEnd))
            scopes=incoming
            approvals.entries.removeAll { it.value.fingerprint !in validFingerprints }
            leaseEnd=renewedLeaseEnd
            status="范围已同步；仍需本机明确同意，显示标题类包含同名会话"
        } catch(_:Exception) { stop("范围响应无效或过期；已停止同步与采集") }
    }
    private fun live(current:Long?):Boolean=active && generation==current && current!=null && monotonic()<leaseEnd
    @Synchronized fun diagnostic(current:Long?):String {
        if(active && (current!=generation || (leaseEnd!=0L && monotonic()>=leaseEnd)))stop("会话或租约失效，采集关闭")
        return status
    }
    @Synchronized fun rows(current:Long?):List<CaptureConsentRow> {
        if(!live(current))return emptyList()
        return scopes.map { scope ->
            val review = reviewFor(scope)
            CaptureConsentRow(
                scope.id, scope.title, scope.expiresAt, review != null && !scope.serverSpent,
                review != null && !scope.serverSpent && approved(scope, review),
                scope.string("profileId"), scope.string("appVersion"), scope.fingerprint(identity, ""), review,
                singleSnapshot = scope.singleSnapshot, serverSpent = scope.serverSpent,
            )
        }
    }

    private fun decisionScope(current: Long?, id: String, fingerprint: String): CaptureScope? =
        if (!live(current)) null else scopes.singleOrNull { it.id == id && it.fingerprint(identity, "") == fingerprint }

    @Synchronized fun decisionMatches(current: Long?, id: String, fingerprint: String, review: String?): Boolean {
        val scope = decisionScope(current, id, fingerprint) ?: return false
        return review == null || (!scope.serverSpent && runCatching { reviewFor(scope) == review }.getOrDefault(false))
    }

    @Synchronized fun decisionApplied(
        current: Long?, id: String, fingerprint: String, review: String?, allow: Boolean,
    ): Boolean {
        val scope = decisionScope(current, id, fingerprint) ?: return false
        if (!allow) return approvals[id] == null
        if (review == null || scope.serverSpent || !runCatching { reviewFor(scope) == review }.getOrDefault(false)) return false
        return approved(scope, review)
    }

    /** Explicit local action; never persisted or carried across disconnect/stop/restart. */
    @Synchronized fun decide(current:Long?,id:String,allow:Boolean,freshReview:(CaptureScope)->String?=reviewFor):Boolean {
        val scope=scopes.singleOrNull { it.id==id } ?: return false
        if(!allow) { approvals.remove(id);return true }
        if (scope.serverSpent) return false
        val review=reviewFor(scope) ?: return false
        val fp=scope.fingerprint(identity,review)
        if(!live(current) || freshReview(scope)!=review)return false
        approvals[id]=Approval(fp,scope.expiresAt)
        return true
    }
    @Synchronized fun revokeAll() { approvals.clear();stop("本机已撤销所有采集同意") }
    private fun approved(scope: CaptureScope, review: String): Boolean =
        approvals[scope.id] == Approval(scope.fingerprint(identity, review), scope.expiresAt)

    @Volatile private var lastDenial: String? = null
    /** 最近一次 allowed/approvedScope 为假的原因码（固定字符串，不含内容）；诊断用。 */
    fun denial(): String? = lastDenial

    @Synchronized fun allowed(current: Long?, a: MessageCaptureApproval, i: MessageCalibrationIdentity): Boolean =
        approvedScope(current, a, i) != null

    @Synchronized fun approvedScope(
        current: Long?, a: MessageCaptureApproval, i: MessageCalibrationIdentity,
    ): CaptureScope? {
        if (!live(current)) { lastDenial = "lease-or-generation (active=$active leaseLeft=${if (leaseEnd == 0L) "none" else (leaseEnd - monotonic()).coerceAtLeast(0)}ms genMatch=${current == generation} currentNull=${current == null})"; return null }
        val scope = scopes.singleOrNull {
            it.string("profileId") == a.profileId && it.string("profileHash") == i.assetSha256 &&
                it.string("appVersion") == "${i.versionName}(${i.versionCode})" && it.title == a.title && it.roomType == a.roomType
        } ?: run { lastDenial = "scope-match (scopes=${scopes.size})"; return null }
        if (scope.serverSpent) { lastDenial = "server-spent"; return null }
        val review = reviewFor(scope) ?: run { lastDenial = "review-mismatch"; return null }
        if (review != a.reviewRecordSha256) { lastDenial = "review-hash-mismatch"; return null }
        if (!approved(scope, review)) { lastDenial = "not-approved (fingerprint/expiry differ from the local decision)"; return null }
        lastDenial = null
        return scope
    }

    fun subjectDigest(scope: CaptureScope, approval: MessageCaptureApproval): String =
        scope.fingerprint(identity, approval.reviewRecordSha256)

    @Synchronized fun allowsBean(
        current: Long?, bean: WeworkMessageBean, attemptedScope: CaptureScope? = null,
    ): Boolean {
        if (!live(current)) return false
        val capture = bean.extras["capture"] as? JsonObject ?: return false
        val title = (bean.extras["titleList"] as? JsonArray)?.singleOrNull()?.jsonPrimitive?.content ?: return false
        val scope = scopes.singleOrNull {
            it.title == title && it.roomType == bean.roomType &&
                it.raw["profileId"] == capture["profileId"] && it.raw["profileHash"] == capture["profileHash"] &&
                it.raw["appVersion"] == capture["appVersion"]
        } ?: return false
        if (scope.serverSpent) return false
        if (scope.singleSnapshot) {
            if (scope != attemptedScope || capture["grantId"] != JsonPrimitive(scope.id) ||
                capture["captureMode"] != JsonPrimitive(CaptureScope.SINGLE_SNAPSHOT)) return false
        } else if ("grantId" in capture || "captureMode" in capture) {
            return false
        }
        return reviewFor(scope)?.let { approved(scope, it) } == true
    }
}
