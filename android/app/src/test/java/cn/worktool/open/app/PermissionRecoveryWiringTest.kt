package cn.worktool.open.app

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Wiring checks supplement injected behavior tests; not Android lifecycle/Keystore hardware proof. */
class PermissionRecoveryWiringTest {
    private fun source(name:String)=File("src/main/java/cn/worktool/open/app/$name.kt").readText()
    @Test fun guidePollingNeverDecryptsAndCompletionRequiresCurrentReadonlySnapshot() {
        val guide=source("SetupGuideActivity")
        assertFalse(guide.contains("OnboardingForms.launchRoute"))
        val render=guide.substringAfter("private fun render()").substringBefore("// ---- 各卡动作")
        assertFalse(render.contains("CredentialStore"));assertFalse(render.contains(".load()"))
        val check=guide.substringAfter("private fun checkPairingRoute(").substringBefore("private fun navigateAfterGuide")
        assertTrue(check.contains("routePreparation.start"))
        assertTrue(check.contains("CredentialCommitAuthority.snapshot(AndroidKeystoreCredentialStore(app))"))
        assertTrue(check.contains("routeGeneration.markApplied"))
        assertTrue(check.contains("snapshot.current(settings.serverAddress, CredentialCommitAuthority.revision())"))
        assertTrue(check.contains("!resumed"))
        val failure=check.substringAfter("if (snapshot == null").substringBefore("paired = snapshot.paired")
        assertFalse(failure.contains("navigateAfterGuide"))
    }
    @Test fun realAndroidStoreUsesStrictReadForUiAndServiceStartup() {
        assertTrue(source("CredentialCommitAuthority").contains("store.loadForRestore() to revision.get()"))
        val runtime=source("SessionRuntime")
        val restore=runtime.substringAfter("fun startStoredSessionByUser").substringBefore("private fun enqueueStart")
        assertFalse(restore.contains("CredentialStore(appContext).load()"))
        assertTrue(restore.contains("CredentialStore(appContext).loadForRestore()"))
        val service=source("SessionForegroundService")
        assertTrue(service.contains("ForegroundRecovery.start"));assertTrue(service.contains("START_NOT_STICKY"))
        assertTrue(service.contains("stopSelf(startId)"))
        assertFalse(service.contains("CredentialStore"))
    }
    @Test fun transportStopsBeforePlatformServiceCleanup() {
        val stop=source("SessionRuntime").substringAfter("fun stop() {").substringBefore("fun snapshotOutcomeByType")
        assertTrue(stop.contains("SessionStopCleanup.run("))
        assertFalse(stop.contains("detached ?: return"))
        assertTrue(stop.contains("transport = detached?.let"))
        assertTrue(stop.contains("foreground = { foreground?.stopRequested() }"))
    }
}
