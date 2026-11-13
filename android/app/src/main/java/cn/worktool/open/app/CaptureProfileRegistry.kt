/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import android.content.Context

/**
 * W1 block 2a — 校准 profile 的安装/审核/选择/撤销生命周期（V2 合同 §四.W5：
 * 「校准配置的安装/选择/撤销」+ Codex 缺口 B）。
 *
 * 现状与不变量（缺省即正确）：
 * - registry 缺省**为空** = 未具备生产采集（`MessageCollectionProfiles` 的
 *   PRODUCTION_APPROVALS 恒空、assets 无真实 review 记录 → resolver 恒 null）；
 * - 没有任何生产代码路径调用 [install]——真实安装属于未来实机校准流程（需要
 *   CALIBRATION-C/D/E 证据链落地），本类交付的是**真实生命周期代码路径 + 隔离测试**；
 * - SYNTHETIC_TEST 出身、或房间读取器结构仍是 [RoomPageStructure.SYNTHETIC_UNCALIBRATED]
 *   的材料永远不能进入 ACTIVE/生产 resolution——合成 profile 不得宣称真实可用
 *   （与 [MessageRoomReader.asApprovedReadRoom] 的 F-6 未校准守卫同向）。
 *
 * 生命周期（单向；REVOKED 终态）：
 * ```
 * install(材料完整且校验通过) → INSTALLED
 *   → review(显式评审签署) → REVIEWED
 *     → select(未过期) → ACTIVE（全局至多一个；前一个降回 REVIEWED）
 *       → revoke → REVOKED（同 profileId 永不接受重装）
 * ```
 *
 * 审核硬门（缺一即拒）：
 * 1. review 记录经 [MessageCaptureReviewValidator] 全量校验（schema/防伪哈希/范围）；
 * 2. 描述符哈希 = 安装材料内描述符字节的重算 SHA-256（不信任记录自述）；
 * 3. 出身 [Provenance.DEVICE_CALIBRATED] 要求房间读取器结构 ≠ SYNTHETIC_UNCALIBRATED
 *    （合成结构装不进真实出身）；
 * 4. W4-L3：实机出身必须携带恰好绑定本材料的 [CalibrationProvenanceSignOff]
 *    （signed-by/at/version；密封出身类型使无签署的实机出身在编译期不可构造，
 *    见 [CaptureInstallOrigin]）；select（ACTIVE 唯一铸造点）复验签署存在、
 *    绑定与非未来时刻——无签署的 DEVICE_CALIBRATED 出身**不可 ACTIVE**；
 * 5. profileId 已 REVOKED → 一律拒绝（防撤销后换材料回装）。
 *
 * 全部状态在内存（无磁盘/网络），与 [CaptureConsent] 的 memory-only 纪律一致；
 * 生命周期事件仅含 profileId/事件/时间戳（metadata-only 铁律，无正文）。
 */
/**
 * W4-L3（W6 W1 审计 INFO-1 升级）——出身标记面改为 sealed 层级：**编译期**不再存在
 * 「裸 [RoomPageStructure] + 自报 [CaptureProfileRegistry.Provenance]」的配对入口。
 * 宣称实机校准出身的唯一类型 [CaptureInstallOrigin.DeviceCalibrated] 在类型层面就
 * 必须同时携带 [CalibrationProvenanceSignOff]（人工签署面），无签署的实机出身不可
 * 构造、不可表达。
 *
 * 诚实边界：Kotlin/JVM 无法在编译期证明「某个值来自真实设备树」——
 * `SYNTHETIC_UNCALIBRATED.copy(...)` 仍能装进 DeviceCalibrated（运行时结构门与签署
 * 绑定校验仍负责拒绝精确常量与未绑定签署）。编译期强化买到的是：合成排除的逃逸口
 * 从「任意调用点自报出身」收窄为「必须持有一个经校验工厂铸造的签署标记」。
 */
internal sealed interface CaptureInstallOrigin {
    val roomReaderSpec: RoomPageStructure
    val provenance: CaptureProfileRegistry.Provenance

    /** 合成测试材料（诚实车道：data class 可复制；永不可 ACTIVE——select 出身门不变）。 */
    data class SyntheticTest(override val roomReaderSpec: RoomPageStructure) : CaptureInstallOrigin {
        override val provenance get() = CaptureProfileRegistry.Provenance.SYNTHETIC_TEST
    }

    /**
     * 实机校准出身：必须携带 [signOff]。非 data class（无 copy 逃逸）；signOff 只能经
     * [CalibrationProvenanceSignOff.of] 校验铸造；与材料的绑定（profileId+descriptor
     * 哈希）由 registry 在 install/select 双重校验。
     */
    class DeviceCalibrated(
        override val roomReaderSpec: RoomPageStructure,
        val signOff: CalibrationProvenanceSignOff,
    ) : CaptureInstallOrigin {
        override val provenance get() = CaptureProfileRegistry.Provenance.DEVICE_CALIBRATED
    }
}

/**
 * 人工签署面标记类型（W4-L3）：signed-by / at / version + 材料绑定
 * （profileId + descriptorSha256）。私有构造器 + [of] 校验工厂——空白/超预算签署人、
 * 非正 version/signedAt、非法绑定格式的标记**不可铸造**；非 data class（无 copy 逃逸）。
 * 结构校验只证明标记形状合法；它是否对应真实人工签署属 DEC-2/CALIB-C/D/E 流程事实，
 * 由授权操作员与证据链负责（本类型不伪造该事实）。
 */
internal class CalibrationProvenanceSignOff private constructor(
    val signedBy: String,
    val signedAtMillis: Long,
    val version: Int,
    val profileId: String,
    val descriptorSha256: String,
) {
    /** 绑定判定：签署是否恰好属于这份材料（profileId 与描述符哈希都相等）。 */
    fun binds(profileId: String, descriptorSha256: String): Boolean =
        this.profileId == profileId && this.descriptorSha256 == descriptorSha256

    override fun equals(other: Any?): Boolean = other is CalibrationProvenanceSignOff &&
        other.signedBy == signedBy && other.signedAtMillis == signedAtMillis &&
        other.version == version && other.profileId == profileId &&
        other.descriptorSha256 == descriptorSha256

    override fun hashCode(): Int = listOf(signedBy, signedAtMillis, version, profileId, descriptorSha256).hashCode()

    override fun toString(): String = "CalibrationProvenanceSignOff(version=$version, bound=$profileId)"

    companion object {
        private val DESCRIPTOR_SHA = Regex("[0-9a-f]{64}")

        /** 唯一铸造口：结构校验失败返回 null（绝不抛出、绝不降级为部分合法标记）。 */
        fun of(
            profileId: String,
            descriptorSha256: String,
            signedBy: String,
            signedAtMillis: Long,
            version: Int,
        ): CalibrationProvenanceSignOff? {
            if (profileId.isBlank() || profileId.toByteArray(Charsets.UTF_8).size > 128) return null
            if (!DESCRIPTOR_SHA.matches(descriptorSha256)) return null
            if (signedBy.isBlank() || signedBy.toByteArray(Charsets.UTF_8).size > 128) return null
            if (signedAtMillis <= 0) return null
            if (version <= 0) return null
            return CalibrationProvenanceSignOff(signedBy, signedAtMillis, version, profileId, descriptorSha256)
        }
    }
}

internal class CaptureProfileRegistry(private val clock: () -> Long = System::currentTimeMillis) {

    /** Provenance of the install material; only DEVICE_CALIBRATED may ever go ACTIVE. */
    enum class Provenance { DEVICE_CALIBRATED, SYNTHETIC_TEST }

    enum class State { INSTALLED, REVIEWED, ACTIVE, REVOKED }

    sealed interface InstallResult {
        data class Accepted(val profileId: String) : InstallResult
        data class Rejected(val reason: Rejection) : InstallResult
    }

    enum class Rejection {
        MALFORMED_MATERIAL,
        HASH_MISMATCH,
        IDENTITY_MISMATCH,
        SYNTHETIC_SPEC_FOR_REAL_PROVENANCE,
        SIGNOFF_NOT_BOUND_TO_MATERIAL,
        ALREADY_REVOKED,
    }

    /** Install material: descriptor bytes + review record bytes + sealed origin (structure+provenance+sign-off). */
    data class InstallMaterial(
        val profileId: String,
        val descriptorBytes: ByteArray,
        val reviewRecordBytes: ByteArray,
        val origin: CaptureInstallOrigin,
    ) {
        val roomReaderSpec: RoomPageStructure get() = origin.roomReaderSpec
        val provenance: Provenance get() = origin.provenance
    }

    /** Lifecycle event for the bounded audit log (metadata only). */
    data class LifecycleEvent(val profileId: String, val event: String, val atMillis: Long)

    private data class Entry(
        val identity: MessageCalibrationIdentity,
        val approval: MessageCaptureApproval,
        val reviewRecordBytes: ByteArray,
        val roomReaderSpec: RoomPageStructure,
        val provenance: Provenance,
        val signOff: CalibrationProvenanceSignOff? = null,
        var state: State,
        var reviewedAt: Long? = null,
        var activatedAt: Long? = null,
        var revokedAt: Long? = null,
    )

    private val entries = LinkedHashMap<String, Entry>()
    private val audit = ArrayDeque<LifecycleEvent>()

    @Synchronized
    fun install(material: InstallMaterial): InstallResult {
        // fileName check is deliberately skipped here: the record's own profileId is
        // compared against the install material below (mismatch = IDENTITY_MISMATCH,
        // not a malformed record).
        val validation = MessageCaptureReviewValidator.validate(material.reviewRecordBytes)
        val reviewed = (validation as? MessageCaptureReviewValidation.Valid)?.record
            ?: return InstallResult.Rejected(Rejection.MALFORMED_MATERIAL)
        if (reviewed.profileId != material.profileId) return InstallResult.Rejected(Rejection.IDENTITY_MISMATCH)
        // The descriptor hash is recomputed from the provided bytes — a self-declared
        // hash in the record never authorizes different material.
        val descriptorSha = MessageCollectionProfiles.sha256(material.descriptorBytes)
        if (descriptorSha != reviewed.descriptorSha256) return InstallResult.Rejected(Rejection.HASH_MISMATCH)
        // 合成房间读取器结构装不进实机校准出身（F-6 同向：合成 ≠ 真实可用）。
        if (material.provenance == Provenance.DEVICE_CALIBRATED &&
            material.roomReaderSpec == RoomPageStructure.SYNTHETIC_UNCALIBRATED)
            return InstallResult.Rejected(Rejection.SYNTHETIC_SPEC_FOR_REAL_PROVENANCE)
        // W4-L3 签署面绑定校验：实机出身必须携带恰好绑定本材料的签署标记（profileId
        // 与重算 descriptor 哈希都一致）。密封类型使「无签署的实机出身」不可构造——
        // 本检查拒绝的是「为他份材料铸造的签署被挪用」（含 null 兜底，防反射/未来扩展面）。
        val signOff = (material.origin as? CaptureInstallOrigin.DeviceCalibrated)?.signOff
        if (material.provenance == Provenance.DEVICE_CALIBRATED &&
            (signOff == null || !signOff.binds(material.profileId, descriptorSha)))
            return InstallResult.Rejected(Rejection.SIGNOFF_NOT_BOUND_TO_MATERIAL)
        if (entries[material.profileId]?.state == State.REVOKED)
            return InstallResult.Rejected(Rejection.ALREADY_REVOKED)
        val identity = MessageCalibrationIdentity(
            versionName = reviewed.versionName,
            versionCode = reviewed.versionCode,
            assetSha256 = descriptorSha,
        )
        val approval = MessageCaptureApproval(
            profileId = reviewed.profileId,
            reviewRecordSha256 = MessageCollectionProfiles.sha256(material.reviewRecordBytes),
            pageEvidenceSha256 = reviewed.pageEvidenceSha256,
            roomReaderEvidenceSha256 = reviewed.roomReaderEvidenceSha256,
            title = reviewed.title,
            roomType = reviewed.roomType,
            validFrom = reviewed.validFrom,
            expiresAt = reviewed.expiresAt,
            scopeKind = reviewed.scopeKind,
            allowVisibleSnapshots = reviewed.allowVisibleSnapshots,
            allowSameTitleRooms = reviewed.allowSameTitleRooms,
        )
        val existing = entries[material.profileId]
        if (existing != null) {
            // Idempotent re-install of identical material; different material for the same id is refused.
            val same = existing.identity == identity && existing.approval == approval &&
                existing.roomReaderSpec == material.roomReaderSpec
            return if (same && existing.state != State.REVOKED) InstallResult.Accepted(material.profileId)
            else InstallResult.Rejected(Rejection.IDENTITY_MISMATCH)
        }
        entries[material.profileId] = Entry(identity, approval, material.reviewRecordBytes,
            material.roomReaderSpec, material.provenance,
            (material.origin as? CaptureInstallOrigin.DeviceCalibrated)?.signOff, State.INSTALLED)
        record(material.profileId, "install:${material.provenance}")
        return InstallResult.Accepted(material.profileId)
    }

    /** Explicit review sign-off: INSTALLED -> REVIEWED. The reviewer label binds the audit entry. */
    @Synchronized
    fun review(profileId: String, reviewer: String): Boolean {
        val entry = entries[profileId] ?: return false
        if (entry.state != State.INSTALLED) return false
        if (reviewer.isBlank() || reviewer.toByteArray(Charsets.UTF_8).size > 128) return false
        entry.state = State.REVIEWED
        entry.reviewedAt = clock()
        record(profileId, "review")
        return true
    }

    /**
     * REVIEWED + unexpired + DEVICE_CALIBRATED + bound, non-future sign-off -> ACTIVE
     * (single active slot). ACTIVE 的唯一铸造点：出身门（W1 第一层）与签署门（W4-L3：
     * 无签署/错绑/未来时刻签署的实机出身一律不可 ACTIVE）都在这里强制。
     */
    @Synchronized
    fun select(profileId: String): Boolean {
        val entry = entries[profileId] ?: return false
        if (entry.state != State.REVIEWED) return false
        if (entry.provenance != Provenance.DEVICE_CALIBRATED) {
            record(profileId, "select-refused:synthetic-provenance")
            return false
        }
        // 签署门（防御纵深：密封类型下 signOff 为 null 的实机出身不可构造，本分支
        // 兜底反射/未来扩展面；错绑在 install 已拒，此处复验不变量）。
        val signOff = entry.signOff
        if (signOff == null || !signOff.binds(entry.approval.profileId, entry.identity.assetSha256)) {
            record(profileId, "select-refused:unsigned-calibrated-origin")
            return false
        }
        val now = clock()
        if (!(entry.approval.validFrom <= now && now < entry.approval.expiresAt)) {
            record(profileId, "select-refused:expired")
            return false
        }
        // 未来时刻签署（相对 registry 时钟）不可铸 ACTIVE：签署必须已是既成事实。
        if (signOff.signedAtMillis > now) {
            record(profileId, "select-refused:signoff-future")
            return false
        }
        entries.values.filter { it.state == State.ACTIVE }.forEach {
            it.state = State.REVIEWED
            record(it.approval.profileId, "deactivated")
        }
        entry.state = State.ACTIVE
        entry.activatedAt = now
        record(profileId, "select")
        return true
    }

    /** Any state -> REVOKED (terminal). */
    @Synchronized
    fun revoke(profileId: String): Boolean {
        val entry = entries[profileId] ?: return false
        if (entry.state == State.REVOKED) return false
        entry.state = State.REVOKED
        entry.revokedAt = clock()
        record(profileId, "revoke")
        return true
    }

    /**
     * The single ACTIVE profile with its review bytes, room-reader adapter and the
     * provenance sign-off (signed-by/at/version, material-bound), or null
     * (empty registry = uncalibrated; production keeps exactly that default).
     * Expiry is re-checked at read time; an expired ACTIVE resolves nothing.
     */
    @Synchronized
    fun activeProfile(): ActiveCaptureProfile? {
        val entry = entries.values.singleOrNull { it.state == State.ACTIVE } ?: return null
        val now = clock()
        if (!(entry.approval.validFrom <= now && now < entry.approval.expiresAt)) return null
        val profile = ApprovedMessageTextProfile(
            identity = entry.identity,
            approval = entry.approval,
            authorizationCurrent = { false },
            readRoom = MessageRoomReader.asApprovedReadRoom(entry.roomReaderSpec),
        )
        return ActiveCaptureProfile(profile, entry.reviewRecordBytes, entry.signOff)
    }

    /** Active profile material consumed by the production assembly. */
    data class ActiveCaptureProfile(
        val profile: ApprovedMessageTextProfile,
        val reviewRecordBytes: ByteArray,
        val signOff: CalibrationProvenanceSignOff? = null,
    )

    @Synchronized
    fun snapshotStates(): List<Triple<String, State, Provenance>> =
        entries.values.map { Triple(it.approval.profileId, it.state, it.provenance) }

    @Synchronized
    fun auditLog(): List<LifecycleEvent> = audit.toList()

    private fun record(profileId: String, event: String) {
        audit.addLast(LifecycleEvent(profileId, event, clock()))
        while (audit.size > AUDIT_MAX) audit.removeFirst()
    }

    private companion object {
        const val AUDIT_MAX = 128
    }
}

/**
 * 生产 resolution 组合面（W1 block 2a 接线）：
 * 1) registry ACTIVE profile（DEVICE_CALIBRATED 出身，经完整生命周期）优先；
 * 2) 回退 [MessageCollectionProfiles.productionReviewResolver]（assets 静态审批，
 *    当前恒空 = 未校准）。
 * 两者都空 → 恒 null → 未授权读取恒关闭（块 2b 前置检查不变）。
 */
internal object CaptureProfileRegistryHolder {
    @Volatile
    private var registry: CaptureProfileRegistry = CaptureProfileRegistry()

    fun get(): CaptureProfileRegistry = registry

    /** Isolated-test harness replacement; production keeps the default empty registry. */
    fun replaceForIsolatedHarness(replacement: CaptureProfileRegistry) {
        registry = replacement
    }

    fun restoreDefault() {
        registry = CaptureProfileRegistry()
    }

    /**
     * Review-record resolver composed with the existing assets path (W6 LOW-3a: the
     * registry-first order lives in exactly one place — [composedReviewResolver]).
     */
    fun reviewResolver(context: Context): (CaptureScope) -> String? =
        composedReviewResolver(MessageCollectionProfiles.productionReviewResolver(context))

    /**
     * The single composition point for the resolver order: registry ACTIVE profile first,
     * assets fallback only on a registry miss. The [assetsFallback] seam exists so the
     * order itself is regression-tested against a controlled fallback (the production
     * entry always passes the real assets resolver).
     */
    fun composedReviewResolver(assetsFallback: (CaptureScope) -> String?): (CaptureScope) -> String? {
        return { scope ->
            val active = registry.activeProfile()?.profile
            val fromRegistry = active?.takeIf { p ->
                p.approval.profileId == scope.string("profileId") &&
                    p.identity.assetSha256 == scope.string("profileHash") &&
                    "${p.identity.versionName}(${p.identity.versionCode})" == scope.string("appVersion") &&
                    p.approval.title == scope.title && p.approval.roomType == scope.roomType &&
                    p.approval.validFrom <= System.currentTimeMillis() &&
                    System.currentTimeMillis() < p.approval.expiresAt
            }?.approval?.reviewRecordSha256
            fromRegistry ?: assetsFallback(scope)
        }
    }

    /**
     * Extractor assembly: ACTIVE registry profile first, then null (the caller falls
     * back to the existing assets path, also null today). `authorization` is the
     * consent+grant gate the extractor re-checks BEFORE any tree read (block 2b).
     */
    fun extractor(
        context: Context,
        authorization: (MessageCaptureApproval, MessageCalibrationIdentity) -> Boolean,
        capture: () -> cn.worktool.open.core.accessibility.tree.UiNode?,
    ): VerifiedMessageExtractor? {
        val active = registry.activeProfile() ?: return null
        val (profile, reviewBytes) = active.profile to active.reviewRecordBytes
        val scoped = profile.copy(authorizationCurrent = { authorization(profile.approval, profile.identity) })
        return MessageCollectionProfiles(listOf(scoped)).create(scoped.identity, reviewBytes) {
            // Same installed-version recheck as the assets path; the tree read itself
            // stays behind the extractor's allowed() gate (consent+grant FIRST).
            val now = runCatching {
                context.packageManager.getPackageInfo("com.tencent.wework", 0)
            }.getOrNull() ?: return@create null
            check(now.versionName == scoped.identity.versionName && now.versionCode.toLong() == scoped.identity.versionCode)
            capture()
        }
    }
}
