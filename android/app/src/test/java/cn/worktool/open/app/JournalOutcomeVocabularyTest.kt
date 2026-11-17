package cn.worktool.open.app

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP-5（2026-11-17）：904 journal outcome 词表的端侧绑定。
 * protocol/fixtures/journal-outcome-vocabulary.json 是端云唯一词表源；本测试静态扫描
 * DeviceSessionLoop.kt 全部 outcome 字面量，断言它们恰为词表子集且拒绝类全在场——
 * 端侧新增词表外 outcome 时此处先红。服务端行为合同在 Go journal_outcome_test.go。
 */
class JournalOutcomeVocabularyTest {
    @Test fun deviceOutcomeLiteralsStayInsideTheSharedVocabulary() {
        val fixtures = generateSequence(File(".").canonicalFile) { it.parentFile }
            .map { File(it, "protocol/fixtures/journal-outcome-vocabulary.json") }
            .first { it.isFile }
        val vocab = (Json.parseToJsonElement(fixtures.readText()).jsonObject.getValue("outcomes") as JsonArray)
            .map { it.jsonObject.getValue("value").jsonPrimitive.content }.toSet()
        assertEquals(
            setOf(
                "", "success", "failure", "never_started", "result_persisted",
                "skipped_expired", "refused_queue_full", "unsupported_query_receipt",
                "dropped_stopped", "refused_connection_superseded", "device_dry_run",
            ),
            vocab,
        )

        val source = generateSequence(File(".").canonicalFile) { it.parentFile }
            .map { File(it, "src/main/java/cn/worktool/open/app/DeviceSessionLoop.kt") }
            .first { it.isFile }
            .readText()
        val outcomes = Regex("""outcome\s*=\s*"([a-z_]*)"|put\("outcome",\s*(?:if\s*\(command\.state==CommandState\.COMPLETED\)\s*)?"([a-z_]*)"|outcome\s*=\s*if\s*\(outcome\.success\)\s*"([a-z_]*)"\s*else\s*"([a-z_]*)"\s*""")
        val literals = buildSet {
            for (m in outcomes.findAll(source)) {
                for (g in m.groupValues.drop(1)) if (g.isNotEmpty()) add(g)
            }
        }
        // "" 不以字面量出现在赋值点（started-only 分支用变量/条件），词表仍需包含它。
        assertTrue("端侧 outcome 字面量必须全部在共享词表内: $literals", literals.all { it in vocab })
        for (required in listOf(
            "skipped_expired", "refused_queue_full", "unsupported_query_receipt",
            "dropped_stopped", "refused_connection_superseded", "device_dry_run", "never_started",
            "success", "failure", "result_persisted",
        )) {
            assertTrue("端侧必须仍在产生词表值 $required（缺失即词表漂移）", required in literals)
        }
    }
}
