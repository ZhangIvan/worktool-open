package cn.worktool.open.app

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import cn.worktool.open.app.WecomCompatCheck.Verdict

/** JVM-only query doubles. The SDK-boundary harness separately exercises getPackageInfo. */
class WecomDetectionStateTest {
    @Test fun `found package without version remains discovered but compatibility unknown`() {
        for (version in listOf(null, "", "  ", "unknown")) {
            var calls = 0
            val result = WecomCompatCheck.readInstalledResult { calls++; version }
            assertEquals(Verdict.UNKNOWN, result.verdict)
            assertEquals(version, result.versionName)
            assertEquals(1, calls)
        }
    }

    @Test fun `query denial and other failures cannot become absent or compatible`() {
        val denied = WecomCompatCheck.readInstalledResult { throw SecurityException("private-detail") }
        val failed = WecomCompatCheck.readInstalledResult { throw IllegalStateException("private-detail") }
        assertEquals(Verdict.QUERY_DENIED, denied.verdict)
        assertEquals(Verdict.QUERY_FAILED, failed.verdict)
        assertNull(denied.versionName)
        assertNull(failed.versionName)
    }

    @Test fun `success after failure and failure after success never retain stale version`() {
        assertEquals(Verdict.QUERY_FAILED,
            WecomCompatCheck.readInstalledResult { throw IllegalStateException() }.verdict)
        assertEquals(WecomCompatCheck.Result(Verdict.COMPATIBLE, "5.0.10"),
            WecomCompatCheck.readInstalledResult { "5.0.10" })
        assertEquals(WecomCompatCheck.Result(Verdict.QUERY_DENIED, null),
            WecomCompatCheck.readInstalledResult { throw SecurityException() })
    }

    @Test fun `fatal errors are not converted to a normal query result`() {
        val fatal = AssertionError("synthetic")
        try {
            WecomCompatCheck.readInstalledResult { throw fatal }
            fail("Fatal error was swallowed")
        } catch (caught: AssertionError) {
            assertSame(fatal, caught)
        }
    }

    @Test fun `found versions use unchanged classification including parser edge cases`() {
        for (version in listOf("4.1.8", "4.1.39", "5.0.0", "5.0.10", "4.0.2",
            "5.0.13", "4.0.1", "6.0.0", "5", "5.0", "5beta.0.10", "5.0.10.78")) {
            assertEquals(WecomCompatCheck.classify(version),
                WecomCompatCheck.readInstalledResult { version })
        }
    }

    @Test fun `activity refresh uses typed result in onStart and starts unchecked`() {
        val source = File("src/main/java/cn/worktool/open/app/MainActivity.kt").readText()
        assertTrue(source.contains("WecomCompatCheck.Verdict.NOT_CHECKED, null,"))
        val start = source.substringAfter("override fun onStart()").substringBefore("override fun onResume()")
        // D1：PackageManager 查询在 onStart 派发的后台线程内，结果回主线程缓存
        // （阻塞调用不再落主线程；查询仍随每次 onStart 刷新）。
        val backgroundBlock = start.substringAfter("Thread {").substringBefore("}.start()")
        assertTrue(backgroundBlock.contains("WecomCompatCheck.readInstalledResult(packageManager)"))
        assertTrue(backgroundBlock.contains("CredentialCommitAuthority.snapshot(credentialStore) to WecomCompatCheck.readInstalledResult(packageManager)"))
        val applied = backgroundBlock.substringAfter("mainHandler.post {")
        val assignment = applied.indexOf("wecomResult = data.second")
        assertTrue("Typed background result must update UI", assignment >= 0)
        val beforeAssignment = applied.substring(0, assignment)
        assertTrue("Stale startup/endpoint results must be rejected before applying", beforeAssignment.contains("startupLoad.markApplied(ticket, settings.serverAddress)"))
        assertTrue(beforeAssignment.contains("isFinishing || isDestroyed"))
        assertTrue(beforeAssignment.contains("val data = loaded.getOrNull()"))
        assertTrue(beforeAssignment.contains("if (data == null)"))
        assertTrue(beforeAssignment.contains("return@post"))
        assertFalse(source.contains("readInstalledVersion("))
        assertFalse(source.contains("Verdict.UNVERIFIED, WecomCompatCheck.Verdict.UNKNOWN"))
        for ((verdict, resource) in listOf("UNKNOWN" to "unknown", "QUERY_DENIED" to "query_denied",
            "QUERY_FAILED" to "query_failed", "NOT_CHECKED" to "not_checked")) {
            val branch = source.substringAfter("WecomCompatCheck.Verdict.$verdict -> {").substringBefore("\n            }")
            assertTrue("Missing UI branch $verdict", branch.contains("R.string.main_wecom_$resource"))
        }
    }

    @Test fun `unknown and failure resources do not claim compatibility or absence`() {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        val nodes = factory.newDocumentBuilder().parse(File("src/main/res/values/strings.xml"))
            .getElementsByTagName("string")
        val strings = (0 until nodes.length).associate {
            nodes.item(it).attributes.getNamedItem("name").nodeValue to nodes.item(it).textContent
        }
        assertEquals("已检测到企业微信，版本信息缺失或无法解析（%1\$s），兼容性未知", strings["main_wecom_unknown"])
        assertEquals("企业微信检测被系统拒绝，安装状态和版本未知", strings["main_wecom_query_denied"])
        assertEquals("企业微信检测失败，安装状态和版本未知", strings["main_wecom_query_failed"])
        assertEquals("未检测到企业微信", strings["main_wecom_not_installed"])
    }
}
