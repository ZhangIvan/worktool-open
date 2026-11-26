/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.task.RiskLevel
import cn.worktool.open.core.task.RiskLevels
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D2+P3 指令目录同源锁（2026-11-10）：端侧全量目录与服务端权威目录
 * `protocol/fixtures/admin-command-examples.json`（单一事实源 =
 * server/internal/admin/catalog.go，53 条[52 冻结基线+601 M3-4 设备域试点追加，2026-11-14 WAVE5-T2a]）逐字节/逐条一致。
 *
 * app 模块无法跨模块读 protocol/，fixture 以三份形态存在：
 * 1. `protocol/fixtures/admin-command-examples.json` —— 权威源（server Go 侧锁同步）；
 * 2. `src/main/assets/admin-command-examples.json` —— APK 打包（运行时目录数据源）；
 * 3. `src/test/resources/admin-command-examples.json` —— JVM 测试类路径。
 *
 * 本测试锁：三份字节一致（任一份漂移即红）+ 目录条数=fixture 条数 + fixture→UI 行
 * 映射逐条断言（type/名称/说明/风险级不漂移）+ P0 置顶分组与全量段的装配形态。
 */
class CommandCatalogFixtureTest {

    private val fixtureName = "admin-command-examples.json"

    /** 权威源（协议夹具；向上定位仓库根，同 core:protocol FixtureFiles 策略）。 */
    private fun protocolFixtureBytes(): ByteArray {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val f = File(dir, "protocol/fixtures/$fixtureName")
            if (f.isFile) return f.readBytes()
            dir = dir.parentFile
        }
        error("未找到仓库根（protocol/fixtures 不存在）")
    }

    /** APK 打包份（src/main/assets；运行时 MainActivity 经 assets.open 读的就是这份）。 */
    private fun mainAssetsBytes(): ByteArray =
        File("src/main/assets/$fixtureName").takeIf { it.isFile }?.readBytes()
            ?: error("缺 src/main/assets/$fixtureName（D2+P3 双份拷贝之一）")

    /** JVM 测试类路径份（src/test/resources；按真实消费方式经 classloader 读）。 */
    private fun testResourceBytes(): ByteArray =
        javaClass.getResourceAsStream("/$fixtureName")?.use { it.readBytes() }
            ?: error("缺测试类路径资源 /$fixtureName（src/test/resources 双份拷贝之一）")

    @Test
    fun `三份目录fixture字节一致（权威源-assets-测试资源）`() {
        val authority = protocolFixtureBytes()
        val assets = mainAssetsBytes()
        val resources = testResourceBytes()
        assertArrayEquals("src/main/assets 份与 protocol 权威源字节漂移", authority, assets)
        assertArrayEquals("src/test/resources 份与 protocol 权威源字节漂移", authority, resources)
    }

    @Test
    fun `目录条数与fixture一致且类型不重复`() {
        val entries = CommandCatalog.parseFixture(testResourceBytes().toString(Charsets.UTF_8))
        assertEquals("目录条数应等于 fixture commands 条数（53=52 冻结基线+601 M3-4 追加）", 53, entries.size)
        assertEquals("目录 type 不得重复", 53, entries.map { it.type }.toSet().size)
    }

    @Test
    fun `fixture到UI行映射逐条断言（type-名称-说明-风险级）`() {
        val text = testResourceBytes().toString(Charsets.UTF_8)
        val entries = CommandCatalog.parseFixture(text)
        val rows = CommandCatalog.fixtureRows(text)
        assertEquals(entries.size, rows.size)
        rows.zip(entries).forEachIndexed { index, (row, entry) ->
            assertEquals("第${index}行指令号漂移", entry.type, row.commandType)
            assertEquals("第${index}行展示名漂移", entry.name, row.title)
            assertEquals("第${index}行说明（example 原文）漂移", entry.example, row.paramsNote)
            assertEquals("第${index}行指令号集合漂移", listOf(entry.type), row.allTypes)
            assertEquals("第${index}行风险级未走 RiskLevels 权威表", RiskLevels.of(entry.type), row.risk)
            assertEquals("第${index}行无执行记录时不得伪造 outcome", null, row.lastOutcome)
        }
    }

    @Test
    fun `fixture到UI行映射执行回填按type注入`() {
        val text = testResourceBytes().toString(Charsets.UTF_8)
        val type = CommandCatalog.parseFixture(text).first { it.type == 203 }.type
        val outcome = CommandCatalog.Row.Outcome(success = true, errorCode = 0, atMillis = 7L)
        val row = CommandCatalog.fixtureRows(text, mapOf(type to outcome)).single { it.commandType == type }
        assertEquals(outcome.copy(commandType = type), row.lastOutcome)
    }

    @Test
    fun `关键字段锚点不漂移（首条-P0首批指令-末条）`() {
        val entries = CommandCatalog.parseFixture(testResourceBytes().toString(Charsets.UTF_8))
        // fixture 顺序锚点
        assertEquals(201, entries.first().type)
        assertEquals("停止任务回首页", entries.first().name)
        // 末条=601（M3-4 设备域试点纯追加于 515 之后；515 为冻结基线末条锚改次末校验）
        assertEquals(601, entries.last().type)
        assertEquals("设备运行时段配置下发", entries.last().name)
        assertEquals(515, entries[entries.size - 2].type)
        // docs/05 P0 首批指令号全部在目录内且名称/示例逐字冻结
        val byType = entries.associateBy { it.type }
        for ((type, name, exampleContains) in listOf(
            Triple(203, "发送文本消息", "\"titleList\":[\"成员甲\"]"),
            // 以下三条为 W4 AD-3 用户裁定值（2026-11-14"REC 按建议"）后的契约锚：
            // 206 行名去"备注"（REC-206）；225 Required 改 memberName 主名（D7）；
            // 206/207 示例含 selectList/removeMembers（207 踢人面 W3R4）。
            Triple(206, "创建群（拉人/公告）", "\"groupName\":\"交付群\""),
            Triple(207, "修改群配置（含拉人/踢人）", "\"announcement\":\"新公告\""),
            Triple(225, "修改群成员备注/标签", "\"memberName\":\"成员乙\""),
            Triple(212, "通过全部待处理好友请求", "{\"type\":212}"),
            Triple(501, "查询群信息（按名单）", "\"selectList\":["),
            Triple(502, "查询好友列表", "{\"type\":502}"),
            Triple(509, "上传本地文件/日志", "\"filePath\":\"/sdcard/Download/文件.pdf\""),
        )) {
            val entry = byType[type] ?: error("目录缺 docs/05 P0 首批指令 $type")
            assertEquals("指令 $type 名称漂移", name, entry.name)
            assertTrue("指令 $type 示例载荷漂移", entry.example.contains(exampleContains))
        }
        // 风险级锚点：P0 首批分级与类型级兜底表一致。201 自 R12 起端侧已实现（真机 5/5）且
        // 服务端 plannedActionNames 已登记 → L0（2026-11-26 对齐前此锚点把 201 当「未登记长尾」
        // 断言 L2，产品目录据此向用户显示了错误的 L2）。未登记长尾仍如实 L2，见 RiskLevelsFixtureTest。
        assertEquals(RiskLevel.L1, RiskLevels.of(206))
        assertEquals(RiskLevel.L0, RiskLevels.of(203))
        assertEquals(RiskLevel.L0, RiskLevels.of(201))
        assertEquals(RiskLevel.L2, RiskLevels.of(305))
    }

    @Test
    fun `主界面装配-P0置顶快捷位不变加全量目录段（fixture顺序）`() {
        // 源码形态锁（同 WecomDetectionStateTest 的既有形态断言风格）：
        // 指令 tab = P0 快捷段（既有 8 条快捷位）在前 + fixture 全量段在后。
        val source = File("src/main/java/cn/worktool/open/app/MainActivity.kt").readText()
        val adapter = source.substringAfter("private inner class CommandListAdapter")
        val refreshBlock = adapter.substringAfter("fun refresh(").substringBefore("override fun getCount")
        val p0Call = refreshBlock.indexOf("CommandCatalog.p0(outcomes)")
        val fixtureCall = refreshBlock.indexOf("CommandCatalog.fixtureRows(catalogFixtureEntries, outcomes)")
        assertTrue("目录适配器须仍以 CommandCatalog.p0 构建置顶快捷段", p0Call >= 0)
        assertTrue("目录适配器须以 fixture 条目构建全量段", fixtureCall >= 0)
        assertTrue("P0 置顶分组须在全量目录段之前（快捷位不变）", p0Call < fixtureCall)
        assertTrue(
            "全量段标题须暴露 fixture 条数",
            source.contains("R.string.catalog_section_full, fixtureRows.size"),
        )
        // 资产读取入口存在且只读一次（bindCommandsTab 解析缓存，tick 不重复 parse）
        assertTrue(source.contains("assets.open(CATALOG_FIXTURE_ASSET)"))
    }

    @Test
    fun `P0置顶8行仍为docs05首批快捷面（不被全量段替换）`() {
        val p0Types = CommandCatalog.p0().flatMap { it.allTypes }.toSet()
        assertEquals(
            setOf(101, 102, 203, 206, 207, 225, 212, 501, 502, 509),
            p0Types,
        )
        // P0 行与 fixture 行互不替代：全量段行来自 fixture（单号行），P0 合并行（101/102、501/502）保留
        val fixtureTypes = CommandCatalog.parseFixture(testResourceBytes().toString(Charsets.UTF_8))
            .map { it.type }.toSet()
        assertNotEquals(fixtureTypes, p0Types) // fixture 无 101/102，P0 行形态保持独立
    }
}
