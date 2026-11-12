package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.*
import org.junit.Assert.*
import org.junit.Test

class RecentQueryResultTest {
    private fun check(names: List<String>, success: Boolean, container: Boolean = true,
        title: String = "消息", outside: List<String> = emptyList(), duplicateContainer: Boolean = false,
        duplicateTitle: Boolean = false, loading: Boolean = false, tabId: Boolean = true) {
        val root = fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(text = title, resId = "com.tencent.wework:id/o6j"))
            // G5 校准 2026-11-12：Tab 定位以底栏容器 `ibe` 限定（顶栏 o6j「消息」与 Tab 同文）。
            add(
                fakeNode(cls = "android.widget.LinearLayout", resId = "com.tencent.wework:id/ibe") {
                    add(fakeNode(text = "消息", resId = if (tabId) "com.tencent.wework:id/ibi" else null))
                    add(fakeNode(text = "通讯录"))
                },
            )
            if (duplicateTitle) add(fakeNode(text = title, resId = "com.tencent.wework:id/o6j"))
            if (container) add(fakeNode(cls = "androidx.recyclerview.widget.RecyclerView", resId = "com.tencent.wework:id/db5") {
                names.forEach { add(fakeNode(text = it, resId = "com.tencent.wework:id/n45")) }
                if (loading) add(fakeNode(cls = "android.widget.ProgressBar"))
            })
            if (duplicateContainer) add(fakeNode(cls = "androidx.recyclerview.widget.RecyclerView", resId = "com.tencent.wework:id/db5"))
            outside.forEach { add(fakeNode(text = it, resId = "com.tencent.wework:id/n45")) }
        }
        val sink = RecordingStructuredSink()
        val driver = FakeUiDriver().apply { show(FakeScreen("synthetic-home", root)) }
        val report = CommandRunner(driver, FakePauseGate()).execute(CommandIntent.GetRecentList(), ExecutorRegistry.of(GetRecentListExecutor(sink)))
        assertEquals(if (success) ExecutionStatus.SUCCEEDED else ExecutionStatus.FAILED, report.status)
        if (success) {
            val (type, body) = sink.results.single()
            assertEquals(505, type)
            assertEquals(setOf("messageList"), body.keys)
            assertEquals(names.map { it.trim() }.distinct(), (body["messageList"] as kotlinx.serialization.json.JsonArray).map { (it as kotlinx.serialization.json.JsonPrimitive).content })
        } else assertTrue(sink.results.isEmpty())
    }
    @Test fun oneActualNameWithoutTabIdStillReturnsBody() = check(listOf("synthetic-a"), true, tabId=false)
    @Test fun zeroRowsIsNotProvenEmpty() = check(emptyList(), false)
    @Test fun oneRowReturnsBody() = check(listOf("synthetic-a"), true)
    @Test fun twoRowsReturnBody() = check(listOf("synthetic-a", "synthetic-b"), true)
    @Test fun duplicateRowsPreserveSingleName() = check(listOf("synthetic-a", "synthetic-a"), true)
    @Test fun trimNames() = check(listOf(" synthetic-a "), true)
    @Test fun blankRowFails() = check(listOf(" "), false)
    @Test fun mixedBlankRowFails() = check(listOf("synthetic-a", " "), false)
    @Test fun missingContainerZeroFails() = check(emptyList(), false, container=false)
    @Test fun missingContainerOneFails() = check(emptyList(), false, container=false, outside=listOf("synthetic-a"))
    @Test fun missingContainerTwoFails() = check(emptyList(), false, container=false, outside=listOf("synthetic-a", "synthetic-b"))
    @Test fun outsideNamesAreExcluded() = check(listOf("synthetic-a"), true, outside=listOf("outside"))
    @Test fun wrongPageFails() = check(listOf("synthetic-a", "synthetic-b"), false, title="通讯录")
    @Test fun missingTitleFails() = check(listOf("synthetic-a", "synthetic-b"), false, title="")
    @Test fun ambiguousContainerFails() = check(listOf("synthetic-a", "synthetic-b"), false, duplicateContainer=true)
    @Test fun ambiguousTitleFails() = check(listOf("synthetic-a", "synthetic-b"), false, duplicateTitle=true)
    @Test fun loadingFails() = check(listOf("synthetic-a", "synthetic-b"), false, loading=true)
}
