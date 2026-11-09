package cn.worktool.open.app

import org.junit.Assert.*
import org.junit.Test

/** Tests the shipped renderer with a synthetic view; not Android/device lifecycle execution. */
class RecentEventLogRendererTest {
    private class FakeView {
        val writes = mutableListOf<String>()
        var text = ""
        val renderer = RecentEventLogRenderer("本次运行暂未记录事件。", currentText = { text }) {
            text = it
            writes.add(it)
        }
    }

    @Test fun `first binding immediately displays already retained events`() {
        val view = FakeView()
        view.renderer.render(listOf("[10:00:00] before opening", "[10:00:01] retained"))
        assertEquals("[10:00:00] before opening\n[10:00:01] retained\n", view.text)
        assertEquals(1, view.writes.size)
    }

    @Test fun `new Activity renderer replays history without updating the old view`() {
        val oldView = FakeView()
        oldView.renderer.render(listOf("before recreation"))
        val replacement = FakeView()
        replacement.renderer.render(listOf("before recreation", "while Activity was absent"))
        assertEquals("before recreation\nwhile Activity was absent\n", replacement.text)
        assertEquals(listOf("before recreation\n"), oldView.writes)
    }

    @Test fun `returning after ticks were stopped replaces with all retained background events`() {
        val view = FakeView()
        view.renderer.render(listOf("foreground"))
        // No render calls while stopped. onStart supplies the latest Runtime copy.
        view.renderer.render(listOf("foreground", "background one", "background two"))
        assertEquals("foreground\nbackground one\nbackground two\n", view.text)
        assertEquals(2, view.writes.size)
    }

    @Test fun `equal fresh snapshots never rewrite selectable text`() {
        val view = FakeView()
        val snapshot = listOf("one", "two")
        view.renderer.render(snapshot)
        repeat(10) { view.renderer.render(snapshot.toList()) }
        assertEquals(listOf("one\ntwo\n"), view.writes)
    }

    @Test fun `resume repairs older externally restored view text even when snapshot is unchanged`() {
        val view = FakeView()
        val snapshot = listOf("before opening", "latest retained event")
        view.renderer.render(snapshot)
        // Simulate Android restoring an older saved TextView after onStart.
        view.text = "before opening\n"
        view.renderer.render(snapshot.toList())
        assertEquals("before opening\nlatest retained event\n", view.text)
        assertEquals(2, view.writes.size)
        view.renderer.render(snapshot.toList())
        assertEquals(2, view.writes.size)
    }

    @Test fun `displayed text determines changes rather than hidden older content`() {
        val view = FakeView()
        val tail = "x".repeat(4_000)
        view.renderer.render(listOf("old hidden prefix", tail))
        view.renderer.render(listOf("different hidden prefix", tail))
        assertEquals(1, view.writes.size)
        view.renderer.render(listOf("different hidden prefix", tail, "new"))
        assertEquals(2, view.writes.size)
        assertTrue(view.text.endsWith("\nnew\n"))
    }

    @Test fun `repeated lines and buffer order survive even when clock text moves backwards`() {
        val view = FakeView()
        val snapshot = listOf("[10:02] duplicate", "[10:02] duplicate", "[10:01] later insertion")
        view.renderer.render(snapshot)
        assertEquals(snapshot.joinToString("\n", postfix = "\n"), view.text)
        assertEquals(3, snapshot.size)
    }

    @Test fun `start stop entries remain in the same run snapshot without session filtering`() {
        val view = FakeView()
        view.renderer.render(listOf("start A", "stop A", "start B"))
        assertEquals("start A\nstop A\nstart B\n", view.text)
    }

    @Test fun `two hundred retained entries stay bounded and oldest entries leave first`() {
        val view = FakeView()
        val entries = (1..200).map { "event $it" }
        view.renderer.render(entries)
        assertEquals(entries.joinToString("\n", postfix = "\n"), view.text)
        val overCapacity = entries + "event 201"
        view.renderer.render(overCapacity)
        assertEquals(overCapacity.takeLast(200).joinToString("\n", postfix = "\n"), view.text)
        assertEquals(200, view.text.count { it == '\n' })
        assertEquals("event 1", entries.first())
    }

    @Test fun `long event text keeps the existing four thousand character tail`() {
        val view = FakeView()
        val longLine = "old" + "界".repeat(4_100) + "new"
        view.renderer.render(listOf(longLine))
        assertEquals((longLine + "\n").takeLast(4_000), view.text)
        assertEquals(4_000, view.text.length)
    }

    @Test fun `tail boundary never starts with a severed surrogate pair`() {
        val view = FakeView()
        // 4001 UTF-16 code units including newline: the naive tail starts on the low surrogate.
        view.renderer.render(listOf("\uD83D\uDE00" + "x".repeat(3_998)))
        assertEquals("x".repeat(3_998) + "\n", view.text)
        assertFalse(Character.isLowSurrogate(view.text.first()))
        // A complete pair that fits at the boundary is preserved.
        view.renderer.render(listOf("\uD83D\uDE00" + "x".repeat(3_997)))
        assertTrue(view.text.startsWith("\uD83D\uDE00"))
        assertEquals(4_000, view.text.length)
    }

    @Test fun `empty process snapshot says only that this run has no recorded events`() {
        val view = FakeView()
        view.renderer.render(emptyList())
        view.renderer.render(emptyList())
        assertEquals(listOf("本次运行暂未记录事件。"), view.writes)
        view.renderer.render(listOf("first event"))
        assertEquals("first event\n", view.text)
    }

    @Test fun `one oversized latest event never reads or concatenates earlier entries`() {
        val view = FakeView()
        val latest = "x".repeat(1_000_000)
        val reads = mutableListOf<Int>()
        val events = object : AbstractList<String>() {
            override val size = 200
            override fun get(index: Int): String {
                reads.add(index)
                check(index == 199) { "Older text is outside the visible tail" }
                return latest
            }
        }
        repeat(5) { view.renderer.render(events) }
        assertEquals(List(5) { 199 }, reads)
        assertEquals("x".repeat(3_999) + "\n", view.text)
        assertEquals(1, view.writes.size)
    }

    @Test fun `last available character can be an older newline without reading its text`() {
        val view = FakeView()
        val events = object : AbstractList<String>() {
            override val size = 200
            override fun get(index: Int): String {
                check(index == 199) { "Only the older separator is visible" }
                return "x".repeat(3_998)
            }
        }
        view.renderer.render(events)
        assertEquals("\n" + "x".repeat(3_998) + "\n", view.text)
    }

    @Test fun `two hundred long entries still render only the necessary latest suffix`() {
        val view = FakeView()
        val events = List(200) { "$it:" + "界".repeat(6_000) }
        view.renderer.render(events)
        assertEquals("界".repeat(3_999) + "\n", view.text)
        assertEquals(4_000, view.text.length)
    }

    @Test fun `bounded collection matches reference output for mixed lines and Unicode`() {
        val random = java.util.Random(492)
        val pieces = listOf("a", "界", "\uD83D\uDE00", "\n", "", "\uD83D", "\uDE00")
        repeat(80) { case ->
            val events = List(if (case == 0) 0 else random.nextInt(260)) {
                buildString { repeat(random.nextInt(60)) { append(pieces[random.nextInt(pieces.size)]) } }
            }
            val full = if (events.isEmpty()) "本次运行暂未记录事件。" else
                events.takeLast(200).joinToString(separator = "\n", postfix = "\n")
            var start = (full.length - 4_000).coerceAtLeast(0)
            if (start > 0 && Character.isLowSurrogate(full[start]) && Character.isHighSurrogate(full[start - 1])) start++
            val view = FakeView()
            view.renderer.render(events)
            assertEquals("reference case $case", full.substring(start), view.text)
        }
    }
}
