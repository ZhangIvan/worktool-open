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
 * 4. profileId 已 REVOKED → 一律拒绝（防撤销后换材料回装）。
 *
 * 全部状态在内存（无磁盘/网络），与 [CaptureConsent] 的 memory-only 纪律一致；
 * 生命周期事件仅含 profileId/事件/时间戳（metadata-only 铁律，无正文）。
 */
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
        ALREADY_REVOKED,
    }

    /** Install material: descriptor bytes + review record bytes + room-reader structure + provenance. */
    data class InstallMaterial(
        val profileId: String,
        val descriptorBytes: ByteArray,
        val reviewRecordBytes: ByteArray,
        val roomReaderSpec: RoomPageStructure,
        val provenance: Provenance,
    )

    /** Lifecycle event for the bounded audit log (metadata only). */
    data class LifecycleEvent(val profileId: String, val event: String, val atMillis: Long)

    private data class Entry(
        val identity: MessageCalibrationIdentity,
        val approval: MessageCaptureApproval,
        val reviewRecordBytes: ByteArray,
        val roomReaderSpec: RoomPageStructure,
        val provenance: Provenance,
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
            material.roomReaderSpec, material.provenance, State.INSTALLED)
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

    /** REVIEWED + unexpired + DEVICE_CALIBRATED -> ACTIVE (single active slot). */
    @Synchronized
    fun select(profileId: String): Boolean {
        val entry = entries[profileId] ?: return false
        if (entry.state != State.REVIEWED) return false
        if (entry.provenance != Provenance.DEVICE_CALIBRATED) {
            record(profileId, "select-refused:synthetic-provenance")
            return false
        }
        val now = clock()
        if (!(entry.approval.validFrom <= now && now < entry.approval.expiresAt)) {
            record(profileId, "select-refused:expired")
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
     * The single ACTIVE profile with its review bytes and room-reader adapter, or null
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
        return ActiveCaptureProfile(profile, entry.reviewRecordBytes)
    }

    /** Active profile material consumed by the production assembly. */
    data class ActiveCaptureProfile(
        val profile: ApprovedMessageTextProfile,
        val reviewRecordBytes: ByteArray,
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
