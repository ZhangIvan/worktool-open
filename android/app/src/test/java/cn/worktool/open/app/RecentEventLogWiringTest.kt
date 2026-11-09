package cn.worktool.open.app

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Real Activity/source contracts; these do not execute Android lifecycle callbacks. */
class RecentEventLogWiringTest {
    private val source = listOf(File("src/main/java/cn/worktool/open/app"),
        File("android/app/src/main/java/cn/worktool/open/app"))
        .first { File(it, "MainActivity.kt").isFile }
    private val activity = File(source, "MainActivity.kt").readText()
    private fun section(start: String, end: String): String = activity.substringAfter(start).substringBefore(end)

    @Test fun `actual TextView is bound to snapshot renderer before initial render`() {
        val binding = section("private fun bindStatusTab()", "private fun renderSessionDetail(")
        assertTrue(binding.contains("eventLogRenderer = RecentEventLogRenderer"))
        assertTrue(binding.contains("eventLog.text = text"))
        assertTrue(binding.contains("currentText = { eventLog.text }"))
        assertTrue(binding.indexOf("eventLogRenderer =") < binding.indexOf("renderRecentEvents()"))
        assertTrue(section("private fun renderRecentEvents()", "// ----").contains(
            "eventLogRenderer.render(runtime.events())"))
    }

    @Test fun `start and existing main-looper tick replay snapshots without an event callback`() {
        assertTrue(activity.contains("Handler(Looper.getMainLooper())"))
        assertTrue(section("private val tick =", "// 状态卡").contains("renderRecentEvents()"))
        assertTrue(section("override fun onStart()", "override fun onResume()").contains("renderRecentEvents()"))
        assertTrue(section("override fun onResume()", "override fun onStop()").contains("renderRecentEvents()"))
        assertTrue(section("override fun onStop()", "override fun onDestroy()").contains("removeCallbacks(tick)"))
        assertFalse(activity.contains("runtime.onEventLine"))
        assertFalse(activity.contains("appendEventLine"))
    }

    @Test fun `runtime source retains an ordered bounded lock-protected copy across start and stop`() {
        val runtime = File(source, "SessionRuntime.kt").readText()
        assertTrue(runtime.contains("fun events(): List<String> = synchronized(lock) { eventBuffer.toList() }"))
        assertTrue(runtime.contains("eventBuffer.addLast(it)"))
        assertTrue(runtime.contains("while (eventBuffer.size > EVENT_BUFFER_MAX) eventBuffer.removeFirst()"))
        assertTrue(runtime.contains("const val EVENT_BUFFER_MAX = 200"))
        assertFalse(runtime.contains("eventBuffer.clear("))
        assertTrue(File(source, "SessionRuntimeHolder.kt").readText().contains("SessionRuntime(app)"))
    }

    @Test fun `detail still reads saved credentials and names the pairing source explicitly`() {
        assertTrue(activity.contains("renderSessionDetail(creds.deviceId, creds.sessionId)"))
        assertTrue(activity.contains("private fun renderSessionDetail(deviceId: String, pairedSessionId: String?)"))
        assertTrue(activity.contains("deviceId, pairedSessionId ?:"))
    }
}
