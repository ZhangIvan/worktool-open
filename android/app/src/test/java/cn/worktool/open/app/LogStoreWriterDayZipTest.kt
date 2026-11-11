/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 510 SR-06 打包脱敏 characterization（裁决 A-510，契约 docs/10-PARITY-PLAN.md:54）：
 * dayZip 打包路径复用 514 同一规则集（[LogExportPolicy] 单源）——
 * ① 含敏感行的日志行入 zip 必须被整行排除（反例）；
 * ② 保留行经 LogRedactor 脱敏（手机号遮蔽等）；
 * ③ 超预算（128 KiB=514 同值）诚实截断：meta 尾行 truncated=true，不静默放大；
 * ④ 实体名=原日志文件名 / 无该日文件=null（既有语义回归锚定）。
 */
class LogStoreWriterDayZipTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun dayFile(dir: File, name: String = "worktool_(2026_11_02).log"): File =
        File(dir, name)

    /** 读 zip 首实体：实体名 → 解压文本。 */
    private fun unzipEntry(zip: ByteArray): Pair<String, String> {
        java.util.zip.ZipInputStream(zip.inputStream()).use { zis ->
            val entry = zis.nextEntry
            val text = zis.readBytes().toString(Charsets.UTF_8)
            return entry.name to text
        }
    }

    @Test
    fun `敏感行整行排除且保留行经LogRedactor脱敏`() {
        val dir = temp.newFolder("logs")
        dayFile(dir).writeText(
            listOf(
                "[11-02 10:00:00.000] type=303 selfcheck ok",
                "[11-02 10:00:01.000] Authorization: Bearer abc-private",
                "[11-02 10:00:02.000] password=pwd-private",
                "[11-02 10:00:03.000] callback phone=13812345678 done",
            ).joinToString("\n", postfix = "\n"),
            Charsets.UTF_8,
        )

        val zip = LogStoreWriter.dayZip(dir, "2026-11-02")
        assertNotNull(zip)
        val (entryName, body) = unzipEntry(zip!!)
        assertEquals("实体名=原日志文件名（既有契约不变）", "worktool_(2026_11_02).log", entryName)

        // 反例（A-510）：含敏感行的日志行入 zip 必须被排除。
        assertTrue("Bearer 凭据行不得入包", !body.contains("Bearer"))
        assertTrue("password 行不得入包", !body.contains("password"))
        assertTrue("pwd-private 值不得入包", !body.contains("pwd-private"))
        assertTrue("abc-private 值不得入包", !body.contains("abc-private"))

        // 保留行仍在，且经 LogRedactor 脱敏（手机号 138****78）。
        assertTrue(body.contains("type=303 selfcheck ok"))
        assertTrue("手机号须遮蔽", !body.contains("13812345678"))
        assertTrue("手机号遮蔽形态", body.contains("138****78"))

        // meta 尾行如实登记（与 514 meta 同语义）。
        assertTrue(body.contains("truncated=false"))
        assertTrue(body.contains("excludedSensitiveLines=2"))
    }

    @Test
    fun `超预算诚实截断不静默放大`() {
        val dir = temp.newFolder("logs")
        // 填充行避免 32+ 位连续字母数字串（该形态本身即敏感行规则，会被排除）。
        val line = "[11-02 10:00:00.000] pad 0001 0002 0003 0004 0005 0006 0007 0008"
        val budget = LogExportPolicy.MAX_RAW_BYTES
        val lines = List(budget / line.toByteArray(Charsets.UTF_8).size + 8) { line }
        dayFile(dir).writeText(lines.joinToString("\n", postfix = "\n"), Charsets.UTF_8)

        val zip = LogStoreWriter.dayZip(dir, "2026-11-02")
        assertNotNull(zip)
        val (_, body) = unzipEntry(zip!!)
        val rows = body.lineSequence().filter { it.isNotBlank() }.toList()
        val meta = rows.last()
        assertTrue("meta 尾行须登记截断", meta.contains("truncated=true"))
        assertTrue(meta.contains("budgetBytes=$budget"))

        val kept = rows.subList(0, rows.size - 1)
        assertTrue("须发生实际截断（保留行数 < 写入行数）", kept.size < lines.size)
        val rawBytes = kept.sumOf { (it + "\n").toByteArray(Charsets.UTF_8).size }
        assertTrue("未压缩字节不得超预算（实际=$rawBytes 上限=$budget）", rawBytes <= budget)
        // 截断诚实可见：被丢弃的首行之后不再出现（同一填充行以计数差锚定）。
        assertEquals(lines.size - kept.size > 0, true)
    }

    @Test
    fun `预算常量与514同值单源`() {
        assertEquals(
            "A-510：510 预算取 514 同值（LogExportPolicy 单源，不发明新值）",
            LogSnippetCollector.MAX_RAW_BYTES.toLong(),
            LogExportPolicy.MAX_RAW_BYTES.toLong(),
        )
    }

    @Test
    fun `无该日文件返回null`() {
        val dir = temp.newFolder("logs")
        assertNull(LogStoreWriter.dayZip(dir, "2026-11-02"))
    }
}
