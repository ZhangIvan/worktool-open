package cn.worktool.open.core.protocol.android

import org.junit.Assert.*
import org.junit.Test

class CredentialRestoreReadTest {
    @Test fun onlyAbsentRecordIsUnpaired() {
        assertNull(CredentialRestoreRead.read<String>({false}) {error("absent record must not touch keystore")})
        assertEquals("original",CredentialRestoreRead.read({true}) {"original"})
    }
    @Test fun legacyNullDecodeCannotConvertExistingOrPartialRecordToUnpaired() {
        val result=runCatching { CredentialRestoreRead.read<String>({true}) {null} }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        // No clear, save or create-key callback is available in this read-only path.
        assertEquals("original",CredentialRestoreRead.read({true}) {"original"})
    }
    @Test fun preferenceOrKeystoreFailureRemainsFailure() {
        assertTrue(runCatching { CredentialRestoreRead.read<String>({error("storage")}) {null} }.isFailure)
        assertTrue(runCatching { CredentialRestoreRead.read<String>({true}) {error("keystore") } }.isFailure)
    }
}
