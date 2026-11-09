package cn.worktool.open.app

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Static source guard, not dynamic wiring or full-chain evidence. Never instantiate SessionRuntime/DeviceSessionLoop. */
class LocalResultSourceWiringTest {
    private val source = File("src/main/java/cn/worktool/open/app")
    private fun read(name: String) = File(source, name).readText().replace("\r\n", "\n")
    private val richInvocation = "onLocalExecResult?.invoke(commandId, commandType, errorCode, success, deviceDryRun, localTextSent)"
    private fun forwardsExactFlags(report: String) = report.lineSequence().any { it.trim() == richInvocation }

    @Test fun reportForwardsItsOwnFlagsAfterExistingAdmissionAndLegacyObserver() {
        val loop = read("DeviceSessionLoop.kt")
        val report = loop.substringAfter("    private fun reportResult(").substringBefore("    /**")
        val legacy = "onExecResult?.invoke(commandId, commandType, errorCode, success)"
        val rich = "onLocalExecResult?.invoke(commandId, commandType, errorCode, success, deviceDryRun, localTextSent)"
        assertTrue("Rich observer must receive this report's arguments", report.contains(rich))
        assertTrue(report.indexOf(rich) > report.indexOf(legacy))
        assertTrue(report.indexOf(legacy) > report.indexOf("onQueryAdmitted?.invoke()"))
        assertTrue(report.indexOf("onQueryAdmitted?.invoke()") > report.indexOf("terminal_result_not_persisted"))
        assertFalse(report.contains("dryRunGate"))
        assertFalse(report.contains("dryRunEnabled"))
        assertTrue(loop.contains("private val onLocalExecResult:"))
        val ctor = loop.substringBefore(") {\n\n    private val codec")
        assertTrue(ctor.substringAfter("private val onLocalExecResult:").contains("= null"))
    }

    @Test fun runtimeStoresAllSourceFieldsUnderExistingLockAndBothScreensConsumeCatalog() {
        val runtime = read("SessionRuntime.kt")
        val observer = runtime.substringAfter("onLocalExecResult = {").substringBefore("dryRunGate =")
        assertTrue("Installed runtime must bind rich observer", runtime.contains("onLocalExecResult = {"))
        assertFalse(runtime.contains("onExecResult = {"))
        assertTrue(observer.contains("synchronized(lock)"))
        assertTrue(observer.contains("commandType = commandType"))
        assertTrue(observer.contains("deviceDryRun = deviceDryRun"))
        assertTrue(observer.contains("localTextSent = localTextSent"))
        assertTrue(observer.contains("lastOutcome.size > 64"))
        assertFalse(observer.contains("dryRunEnabled"))
        assertTrue(runtime.contains("synchronized(lock) { lastOutcome.toMap() }"))
        val activity = read("MainActivity.kt")
        assertEquals(2, Regex(Regex.escape("CommandCatalog.lastStatusText(row.lastOutcome)")).findAll(activity).count())
        assertTrue(activity.contains("CommandCatalog.p0("))
    }

    @Test fun staticGuardRejectsDroppedSwappedOrCurrentSettingFlags() {
        val report = read("DeviceSessionLoop.kt").substringAfter("    private fun reportResult(").substringBefore("    /**")
        assertTrue(forwardsExactFlags(report))
        val substitutions = listOf(
            "deviceDryRun, localTextSent" to "false, false",
            "deviceDryRun, localTextSent" to "localTextSent, deviceDryRun",
            "deviceDryRun, localTextSent" to "dryRunGate?.invoke() == true, localTextSent",
            richInvocation to "// $richInvocation",
        )
        substitutions.forEach { (from, to) -> assertFalse(forwardsExactFlags(report.replace(from, to))) }
    }

    @Test fun catalogRendererDoesNotReadLiveSettingsOrMutateSnapshots() {
        val catalog = read("CommandCatalog.kt")
        val render = catalog.substringAfter("    fun lastStatusText(").substringBefore("    /**")
        for (forbidden in listOf("dryRunEnabled", "dryRunGate", "AppSettings", "SessionRuntime", "System.currentTimeMillis")) {
            assertFalse(render.contains(forbidden))
        }
        assertTrue(catalog.contains("lastOutcomeByType[primary]?.copy(commandType = primary)"))
        assertFalse(catalog.contains("lastOutcomeByType[primary] ="))
    }
}
