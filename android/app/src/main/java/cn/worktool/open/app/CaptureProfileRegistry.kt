/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app


/** Calibrated material has a source-reviewed binding. Synthetic fixtures cannot be selected. */
internal sealed interface CaptureInstallOrigin {
    val roomReaderSpec: RoomPageStructure
    val provenance: CaptureProfileRegistry.Provenance

    /** 合成测试材料（诚实车道：data class 可复制；永不可 ACTIVE——select 出身门不变）。 */
    data class SyntheticTest(override val roomReaderSpec: RoomPageStructure) : CaptureInstallOrigin {
        override val provenance get() = CaptureProfileRegistry.Provenance.SYNTHETIC_TEST
    }

    class DeviceCalibrated(
        override val roomReaderSpec: RoomPageStructure,
        val signOff: CalibrationProvenanceSignOff,
    ) : CaptureInstallOrigin {
        override val provenance get() = CaptureProfileRegistry.Provenance.DEVICE_CALIBRATED
    }
}

/**
 * Metadata pins bundled by the app for the exact descriptor, review and reader.
 * The reviewer label and timestamp are locally declared metadata.
 */
internal class CalibrationProvenanceSignOff private constructor(
    val signedBy: String,
    val signedAtMillis: Long,
    val version: Int,
    val profileId: String,
    val descriptorSha256: String,
    val reviewRecordSha256: String,
    private val reader: RoomPageStructure,
) {
    fun binds(
        profileId: String,
        descriptorSha256: String,
        reviewRecordSha256: String,
        reader: RoomPageStructure,
    ): Boolean = this.profileId == profileId && this.descriptorSha256 == descriptorSha256 &&
        this.reviewRecordSha256 == reviewRecordSha256 && this.reader == reader

    override fun equals(other: Any?): Boolean = other is CalibrationProvenanceSignOff &&
        other.signedBy == signedBy && other.signedAtMillis == signedAtMillis &&
        other.version == version && other.binds(profileId, descriptorSha256, reviewRecordSha256, reader)

    override fun hashCode(): Int =
        listOf(signedBy, signedAtMillis, version, profileId, descriptorSha256, reviewRecordSha256, reader).hashCode()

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
            reviewRecordSha256: String,
            reader: RoomPageStructure,
        ): CalibrationProvenanceSignOff? {
            if (profileId.isBlank() || profileId.toByteArray(Charsets.UTF_8).size > 128) return null
            if (!DESCRIPTOR_SHA.matches(descriptorSha256) || !DESCRIPTOR_SHA.matches(reviewRecordSha256)) return null
            if (signedBy.isBlank() || signedBy.toByteArray(Charsets.UTF_8).size > 128) return null
            if (signedAtMillis <= 0) return null
            if (version <= 0) return null
            return CalibrationProvenanceSignOff(
                signedBy, signedAtMillis, version, profileId, descriptorSha256, reviewRecordSha256, reader.snapshot(),
            )
        }
    }
}

// 签署快照必须密封结构里的**每一个**集合字段：调用方此后改它手里的 Set，不能改变已签署的结构
//（binds 用 == 比较；2026-11-28 独立审计：nonConversationWindowClasses 加入后漏封）。
private fun RoomPageStructure.snapshot(): RoomPageStructure =
    copy(
        placeholderTexts = java.util.Collections.unmodifiableSet(LinkedHashSet(placeholderTexts)),
        nonConversationWindowClasses = java.util.Collections.unmodifiableSet(LinkedHashSet(nonConversationWindowClasses)),
    )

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
        var activation: Any? = null,
        var revokedAt: Long? = null,
    )

    private val entries = LinkedHashMap<String, Entry>()
    private val audit = ArrayDeque<LifecycleEvent>()

    @Synchronized
    fun install(material: InstallMaterial): InstallResult {
        // fileName check is deliberately skipped here: the record's own profileId is
        // compared against the install material below (mismatch = IDENTITY_MISMATCH,
        // not a malformed record).
        val reviewBytes = material.reviewRecordBytes.copyOf()
        val roomReader = material.roomReaderSpec.snapshot()
        val validation = MessageCaptureReviewValidator.validate(reviewBytes)
        val reviewed = (validation as? MessageCaptureReviewValidation.Valid)?.record
            ?: return InstallResult.Rejected(Rejection.MALFORMED_MATERIAL)
        if (reviewed.profileId != material.profileId) return InstallResult.Rejected(Rejection.IDENTITY_MISMATCH)
        // The descriptor hash is recomputed from the provided bytes — a self-declared
        // hash in the record never authorizes different material.
        val descriptorSha = MessageCollectionProfiles.sha256(material.descriptorBytes)
        if (descriptorSha != reviewed.descriptorSha256) return InstallResult.Rejected(Rejection.HASH_MISMATCH)
        // 合成房间读取器结构装不进实机校准出身（F-6 同向：合成 ≠ 真实可用）。
        if (material.provenance == Provenance.DEVICE_CALIBRATED &&
            roomReader == RoomPageStructure.SYNTHETIC_UNCALIBRATED)
            return InstallResult.Rejected(Rejection.SYNTHETIC_SPEC_FOR_REAL_PROVENANCE)
        val reviewSha = MessageCollectionProfiles.sha256(reviewBytes)
        val signOff = (material.origin as? CaptureInstallOrigin.DeviceCalibrated)?.signOff
        if (material.provenance == Provenance.DEVICE_CALIBRATED &&
            (signOff == null || !signOff.binds(material.profileId, descriptorSha, reviewSha, roomReader))
        ) return InstallResult.Rejected(Rejection.SIGNOFF_NOT_BOUND_TO_MATERIAL)
        if (roomReader.roomType != reviewed.roomType)
            return InstallResult.Rejected(Rejection.IDENTITY_MISMATCH)
        if (entries[material.profileId]?.state == State.REVOKED)
            return InstallResult.Rejected(Rejection.ALREADY_REVOKED)
        val identity = MessageCalibrationIdentity(
            versionName = reviewed.versionName,
            versionCode = reviewed.versionCode,
            assetSha256 = descriptorSha,
        )
        val approval = MessageCaptureApproval(
            profileId = reviewed.profileId,
            reviewRecordSha256 = reviewSha,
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
                existing.roomReaderSpec == roomReader && existing.provenance == material.provenance &&
                existing.signOff == signOff
            return if (same && existing.state != State.REVOKED) InstallResult.Accepted(material.profileId)
            else InstallResult.Rejected(Rejection.IDENTITY_MISMATCH)
        }
        entries[material.profileId] = Entry(
            identity, approval, reviewBytes, roomReader, material.provenance, signOff, State.INSTALLED,
        )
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
        if (signOff == null || !signOff.binds(
                entry.approval.profileId, entry.identity.assetSha256, entry.approval.reviewRecordSha256, entry.roomReaderSpec,
            )
        ) {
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
            it.activation = null
            record(it.approval.profileId, "deactivated")
        }
        entry.state = State.ACTIVE
        entry.activation = Any()
        record(profileId, "select")
        return true
    }

    /** Any state -> REVOKED (terminal). */
    @Synchronized
    fun revoke(profileId: String): Boolean {
        val entry = entries[profileId] ?: return false
        if (entry.state == State.REVOKED) return false
        entry.state = State.REVOKED
        entry.activation = null
        entry.revokedAt = clock()
        record(profileId, "revoke")
        return true
    }

    @Synchronized
    fun activeProfile(): ActiveCaptureProfile? {
        val entry = entries.values.singleOrNull { it.state == State.ACTIVE } ?: return null
        val activation = entry.activation ?: return null
        if (!isCurrent(entry, activation)) return null
        val reader = MessageRoomReader.asApprovedReadRoom(
            entry.roomReaderSpec, VerifiedRoom(entry.approval.title, entry.approval.roomType),
        )
        val profile = ApprovedMessageTextProfile(
            identity = entry.identity,
            approval = entry.approval,
            readRoom = reader,
            roomReaderSpec = entry.roomReaderSpec.snapshot(),
        )
        return ActiveCaptureProfile(profile, entry.reviewRecordBytes.copyOf(), entry.signOff, roomRejection = { reader.lastRejection }) {
            isCurrent(entry, activation)
        }
    }

    @Synchronized
    private fun isCurrent(entry: Entry, activation: Any): Boolean {
        if (entry.state != State.ACTIVE || entry.activation !== activation) return false
        val now = clock()
        val signOffCurrent = entry.signOff?.let { it.signedAtMillis <= now } == true
        if (signOffCurrent && now in entry.approval.validFrom until entry.approval.expiresAt) return true
        entry.state = State.REVIEWED
        entry.activation = null
        record(entry.approval.profileId, if (signOffCurrent) "validity-ended" else "signoff-not-current")
        return false
    }

    /** A session retains one activation. Re-selection requires a new session and consent. */
    class ActiveCaptureProfile(
        val profile: ApprovedMessageTextProfile,
        val reviewRecordBytes: ByteArray,
        val signOff: CalibrationProvenanceSignOff?,
        /** 最近一次 readRoom 被拒的原因（枚举+固定说明，不含内容）；null = 上次读取通过。诊断用。 */
        val roomRejection: () -> String? = { null },
        val isCurrent: () -> Boolean,
    ) {
        fun reviewFor(scope: CaptureScope): String? {
            val (identity, approval) = profile
            return approval.reviewRecordSha256.takeIf {
                isCurrent() && approval.profileId == scope.string("profileId") &&
                    identity.assetSha256 == scope.string("profileHash") &&
                    TargetAppVersion(identity.versionName, identity.versionCode).toString() == scope.string("appVersion") &&
                    approval.title == scope.title && approval.roomType == scope.roomType
            }
        }

        fun extractor(
            clock: () -> Long,
            installedVersion: () -> TargetAppVersion?,
            authorization: (MessageCaptureApproval, MessageCalibrationIdentity) -> Boolean,
            openAttempt: (Long, MessageCaptureApproval, MessageCalibrationIdentity) -> CaptureObservationAttempt?,
            capture: (Int) -> MessageCaptureWindowLease?,
            reject: (String) -> Unit = {},
            eventWindowActive: (Int) -> String? = { null },
        ): VerifiedMessageExtractor? {
            val (identity, approval) = profile
            val expectedVersion = TargetAppVersion(identity.versionName, identity.versionCode)
            val scoped = profile.copy(authorizationCurrent = { isCurrent() && authorization(approval, identity) })
            return MessageCollectionProfiles(listOf(scoped), clock).create(
                identity, reviewRecordBytes, versionCurrent = { installedVersion() == expectedVersion },
                openAttempt = { generation -> openAttempt(generation, approval, identity) }, capture = capture,
                reject = reject, roomRejection = roomRejection, eventWindowActive = eventWindowActive,
            )
        }
    }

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
