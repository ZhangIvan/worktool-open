package cn.worktool.open.core.protocol.android

import cn.worktool.open.core.protocol.DeviceCredentials
import org.junit.Assert.*
import org.junit.Test

class SigningBindingCodecTest {
    private fun record(publicKey: String?): RecoveryInstallationRecord {
        val owner = RecoveryOwner("https://synthetic.invalid", "a".repeat(64), "synthetic-device", "b".repeat(64), 1)
        return RecoveryInstallationRecord(1,
            DeviceCredentials(owner.deviceId, "c".repeat(64), 1, pairedSigningPublicKeyHex = publicKey),
            owner, listOf(PreparedRecoveryPartition("d".repeat(32), owner)))
    }
    @Test fun optionalLocalBindingRoundTrips() {
        val value = record("e".repeat(64))
        assertEquals(value, RecoveryRecordCodec.decode(RecoveryRecordCodec.encode(value)))
    }
    @Test fun oldRecordRemainsUnboundWithoutBackfill() {
        val value = record(null)
        val bytes = RecoveryRecordCodec.encode(value)
        assertFalse(bytes.toString(Charsets.UTF_8).contains("pairedSigningPublicKey"))
        assertNull(RecoveryRecordCodec.decode(bytes).credentials.pairedSigningPublicKeyHex)
    }
}
