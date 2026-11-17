package cn.worktool.open.app
import java.io.File
import org.junit.Assert.*
import org.junit.Test
class SessionStartupWiringTest {
    private fun source(name: String) = File("src/main/java/cn/worktool/open/app/$name.kt").readText()
    @Test fun runtimePreparesOffThreadBeforeActivation() {
        val runtime = source("SessionRuntime")
        val enqueue = runtime.substringAfter("private fun enqueueStart").substringBefore("private fun assembleStart")
        assertTrue(enqueue.contains("startupWorker.execute"))
        // 2026-11-17：R1（896254f）给 assembleStart 增加了 requireReliable 换发围栏参数；
        // 本文本断言当时未同步且未进该轮定向回归（预存在红，本轮全量回归捕获后修正）。
        assertTrue(enqueue.contains("assembleStart(loaded.first, loaded.second, ticket, pairedCrypto, identityRevision, requireReliable)"))
        assertTrue(runtime.indexOf("l.prepareStart()") < runtime.indexOf("startGate.activate(ticket)"))
        val activation = runtime.substringAfter("startGate.activate(ticket)").substringBefore("catch (error:")
        assertFalse(activation.contains("loadSeed"))
        assertFalse(activation.contains("prepareStart()"))
        assertTrue(activation.contains("l.startPrepared()"))
    }
    @Test fun onlyCommittedPairingExplicitlySupersedesPendingIdentity() {
        val runtime = source("SessionRuntime")
        assertTrue(runtime.contains("replacePendingAfterPairing: Boolean = false"))
        val pairing = source("PairingActivity")
        assertTrue(pairing.indexOf("persistPairedCredentials(") < pairing.indexOf("replacePendingAfterPairing = true"))
        assertFalse(source("MainActivity").contains("replacePendingAfterPairing = true"))
        assertFalse(source("SessionForegroundService").contains("replacePendingAfterPairing = true"))
    }
    @Test fun revokedUiConsumerRechecksNoticeAndNeverClearsCredentialsOnMainThread() {
        val ui = source("MainActivity").substringAfter("runtime.onCredentialRevoked =").substringBefore("bindStatusCard()")
        assertTrue(ui.contains("mainHandler.post"))
        assertTrue(ui.contains("notice.isCurrent()"))
        assertFalse(ui.contains("runtime.stop()"))
        assertFalse(ui.contains("credentialStore.clear()"))
        val revoke = source("DeviceSessionLoop").substringAfter("MessageTypes.CREDENTIAL_REVOKED ->").substringBefore("MessageTypes.RESYNC_REQUEST")
        assertTrue(revoke.indexOf("stop()") < revoke.indexOf("onCredentialRevoked?.invoke()"))
    }
    @Test fun serviceRestoreRechecksActiveLoopUnderTicketGate() {
        val restore = source("SessionRuntime").substringAfter("fun restoreStoredSession(").substringBefore("private fun enqueueStart")
        assertTrue(restore.contains("startGate.request(restore = true, available = { !isRunning() })"))
    }
    @Test fun pairedCryptoUsesExistingEphemeralMaterialAndColdRestoreDoesNotInventKeys() {
        val pairing = source("PairingActivity")
        assertTrue(pairing.contains("PairedSessionCrypto.derive(credentials, baseUrl, ephemeralPair.private)"))
        assertTrue(pairing.contains("replacePendingAfterPairing = true, pairedCrypto = pairedCrypto"))
        val runtime = source("SessionRuntime")
        assertTrue(runtime.contains("sessionCrypto = pairedCrypto?.forSession(credentials, baseUrl)"))
        val restore = runtime.substringAfter("fun restoreStoredSession(").substringBefore("private fun enqueueStart")
        assertFalse(restore.contains("PairedSessionCrypto.derive"))
        assertFalse(restore.contains("postCreateSession"))
    }
    @Test fun deliberateConnectButtonRechecksStoredIdentityWithoutPairingOrAutomaticRetry() {
        val ui = source("MainActivity")
        assertTrue(ui.contains("runtime.startStoredSessionByUser(startupOwner)"))
        val runtime = source("SessionRuntime")
        val start = runtime.substringAfter("fun startStoredSessionByUser").substringBefore("/** Boot/service")
        assertTrue(start.contains("startGate.request(owner = owner, available = { !isRunning() })"))
        assertFalse(start.contains("replacePending = true"))
        assertTrue(runtime.contains("sameCredentialIdentity(stored, loaded.first)"))
        assertTrue(runtime.contains("CredentialCommitAuthority.withRevision(identityRevision) { startGate.activate(ticket)"))
    }

    @Test fun serviceAndBootDoNotDecryptOnCallbackThread() {
        assertFalse(source("SessionForegroundService").contains("CredentialStore"))
        assertTrue(source("SessionForegroundService").contains("runtime.restoreStoredSession"))
        assertFalse(source("BootCompletedReceiver").contains("CredentialStore"))
        assertTrue(source("BootCompletedReceiver").contains("SessionForegroundService.start(app)"))
    }
    @Test fun activityStopCancelsPendingRuntimePreparationAndFailuresDoNotRePair() {
        val activity = source("MainActivity")
        assertTrue(activity.substringAfter("override fun onStop()").substringBefore("override fun onDestroy()").contains("runtime.cancelPendingStart(startupOwner)"))
        val failure = activity.substringAfter("if (data == null)").substringBefore("wecomResult = data.second")
        assertTrue(failure.contains("main_session_load_failed"))
        assertFalse(failure.contains("PairingActivity"))
        assertFalse(failure.contains("credentialStore.clear"))
    }
}
