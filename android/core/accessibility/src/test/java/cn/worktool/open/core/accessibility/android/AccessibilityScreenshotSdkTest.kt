package cn.worktool.open.core.accessibility.android

import android.os.Build
import cn.worktool.open.core.accessibility.ops.ScreenshotResult
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** JVM policy and source-wiring checks, not Android screenshot/Bitmap execution. */
class AccessibilityScreenshotSdkTest {
    @Test fun `API 26 rejects an injected API 30`() {
        assertFalse(supportsScreenshotSdk(26, 30))
    }
    @Test fun `API 29 rejects an injected future SDK`() {
        assertFalse(supportsScreenshotSdk(29, Int.MAX_VALUE))
    }
    @Test fun `API 30 boundary is supported`() {
        assertTrue(supportsScreenshotSdk(30, 30))
    }
    @Test fun `newer platform is supported`() {
        assertTrue(supportsScreenshotSdk(34, 34))
    }
    @Test fun `injected lower SDK can restrict actual API 30`() {
        assertFalse(supportsScreenshotSdk(30, 29))
    }
    @Test fun `newer platform still honors injected lower SDK`() {
        assertFalse(supportsScreenshotSdk(34, 26))
    }
    @Test fun `zero and negative SDK values fail closed`() {
        assertFalse(supportsScreenshotSdk(0, 30))
        assertFalse(supportsScreenshotSdk(30, -1))
    }
    @Test fun `actual low SDK availability does not touch service`() {
        // The local Android stub SDK is below R. No Android service is instantiated.
        assertTrue(Build.VERSION.SDK_INT < 30)
        val api = AccessibilityScreenshotApi({ error("service must not be read") }, 30)
        assertFalse(api.available)
    }
    @Test fun `actual low SDK take returns unsupported exactly once without service`() {
        assertTrue(Build.VERSION.SDK_INT < 30)
        val api = AccessibilityScreenshotApi({ error("service must not be read") }, Int.MAX_VALUE)
        val results = mutableListOf<ScreenshotResult>()
        api.take { results += it }
        assertEquals(listOf(ScreenshotResult.UnsupportedPlatform), results)
    }

    private val source: String
        get() = listOf(
            File("src/main/java/cn/worktool/open/core/accessibility/android/AccessibilityScreenshotApi.kt"),
            File("android/core/accessibility/src/main/java/cn/worktool/open/core/accessibility/android/AccessibilityScreenshotApi.kt"),
        ).first { it.isFile }.readText()

    // Deliberately narrow source contract. Behavioral SDK policy is tested above;
    // this proves the real adapter passes the actual runtime SDK and keeps its
    // low-version return ahead of service access and the annotated API30 helper.
    private fun hasSafeWiring(text: String): Boolean {
        val take = text.substringAfter("override fun take(").substringBefore("@TargetApi")
        val gate = take.indexOf("Build.VERSION.SDK_INT < Build.VERSION_CODES.R")
        val reject = take.indexOf("callback(ScreenshotResult.UnsupportedPlatform)")
        val stop = take.indexOf("return")
        val service = take.indexOf("val service = serviceRef()")
        val call = take.indexOf("Api30.take(service,")
        return text.contains("get() = supportsScreenshotSdk(Build.VERSION.SDK_INT, sdkInt) && serviceRef() != null") &&
            take.contains("!supportsScreenshotSdk(Build.VERSION.SDK_INT, sdkInt)") &&
            gate >= 0 && reject > gate && stop > reject && service > stop && call > service &&
            text.contains("@TargetApi(Build.VERSION_CODES.R)\n    private object Api30") &&
            text.indexOf("service.takeScreenshot(") > text.indexOf("private object Api30") &&
            text.indexOf("private fun convert(") > text.indexOf("private object Api30")
    }

    @Test fun `production adapter retains actual SDK gate and API30 isolation`() {
        assertTrue(hasSafeWiring(source.replace("\r\n", "\n")))
    }
    @Test fun `wiring contract rejects replacing actual SDK guard with injected SDK`() {
        assertFalse(hasSafeWiring(source.replace("\r\n", "\n").replace(
            "Build.VERSION.SDK_INT < Build.VERSION_CODES.R", "sdkInt < Build.VERSION_CODES.R")))
    }
    @Test fun `wiring contract rejects injected SDK as available platform`() {
        assertFalse(hasSafeWiring(source.replace("\r\n", "\n").replace(
            "get() = supportsScreenshotSdk(Build.VERSION.SDK_INT, sdkInt)",
            "get() = supportsScreenshotSdk(sdkInt, sdkInt)")))
    }
    @Test fun `wiring contract rejects missing low SDK return`() {
        assertFalse(hasSafeWiring(source.replace("\r\n", "\n").replaceFirst(
            "callback(ScreenshotResult.UnsupportedPlatform)\n            return",
            "callback(ScreenshotResult.UnsupportedPlatform)")))
    }
    @Test fun `wiring contract rejects missing helper API boundary`() {
        assertFalse(hasSafeWiring(source.replace("\r\n", "\n").replace(
            "@TargetApi(Build.VERSION_CODES.R)", "")))
    }
}
