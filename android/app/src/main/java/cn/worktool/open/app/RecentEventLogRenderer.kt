/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

/**
 * Activity-owned renderer for the process runtime's ordered event snapshot.
 * Call on the UI thread only. Runtime never retains this renderer or its view callback.
 * Lines are opaque: preserve their order and repetitions, without inferring task state.
 */
class RecentEventLogRenderer(
    private val emptyText: String,
    private val currentText: () -> CharSequence,
    private val renderText: (String) -> Unit,
) {
    private val tailBuffer = CharArray(MAX_CHARS)

    fun render(events: List<String>) {
        val text = if (events.isEmpty()) boundedTail(emptyText) else eventTail(events)
        // Android view restoration can bypass this renderer. Compare the actual view,
        // not a cached last snapshot, so onResume repairs stale restored text as well.
        if (text.contentEquals(currentText())) return
        // Unchanged ticks must not reset selection or disturb the surrounding ScrollView.
        renderText(text)
    }

    /** Copy only the visible suffix, never concatenate unbounded complete event strings. */
    private fun eventTail(events: List<String>): String {
        var offset = tailBuffer.size
        val firstIndex = (events.size - MAX_EVENTS).coerceAtLeast(0)
        for (index in events.lastIndex downTo firstIndex) {
            tailBuffer[--offset] = '\n'
            if (offset == 0) break // Only this older entry's separator fits; do not read its text.
            val line = events[index]
            val count = minOf(line.length, offset)
            val start = line.length - count
            line.toCharArray(tailBuffer, offset - count, start, line.length)
            offset -= count
            if (offset == 0) {
                if (start > 0 && Character.isLowSurrogate(tailBuffer[0]) &&
                    Character.isHighSurrogate(line[start - 1])) offset = 1
                break
            }
        }
        // String copies the filled range; later renders cannot change text already in the view.
        return String(tailBuffer, offset, tailBuffer.size - offset)
    }

    private fun boundedTail(text: String): String {
        var start = (text.length - MAX_CHARS).coerceAtLeast(0)
        // Keep the existing character limit without leaving half an emoji at the boundary.
        if (start > 0 && Character.isLowSurrogate(text[start]) && Character.isHighSurrogate(text[start - 1])) {
            start++
        }
        return text.substring(start)
    }

    private companion object {
        const val MAX_EVENTS = 200
        const val MAX_CHARS = 4_000
    }
}
