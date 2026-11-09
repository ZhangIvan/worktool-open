package cn.worktool.open.feature.executor.report

import cn.worktool.open.core.accessibility.event.AccessibilityEventSnapshot
import org.junit.Assert.*
import org.junit.Test

/** FR-01 display parsing only: no claim of verified room/message identity. */
class AccessibilityMessageSeparatorTest {
    private fun event(text: String) = AccessibilityEventSnapshot(2048, "com.tencent.wework",
        "android.widget.ListView", listOf(text), 1_234)
    private fun parsed(text: String) = AccessibilityMessageParser().parse(event(text))!!

    @Test fun `earlier fullwidth separator wins over ascii separator in body`() {
        val result = parsed("Synthetic room：Error: timeout")
        assertEquals("Synthetic room", result.targetRoom)
        assertEquals("Error: timeout", result.content)
    }

    @Test fun `earlier ascii separator preserves fullwidth separator in body`() {
        val result = parsed("Synthetic room: Error：timeout")
        assertEquals("Synthetic room", result.targetRoom)
        assertEquals("Error：timeout", result.content)
    }

    @Test fun `repeated mixed delimiters preserve complete body suffix`() {
        val result = parsed("Synthetic room：first：second: third: fourth")
        assertEquals("Synthetic room", result.targetRoom)
        assertEquals("first：second: third: fourth", result.content)
    }

    @Test fun `blank title before earliest delimiter is refused instead of shifting boundary`() {
        assertNull(AccessibilityMessageParser().parse(event("：body: trailing")))
    }

    @Test fun `first occurrence of the same delimiter remains the boundary`() {
        assertEquals("first: second", parsed("Room: first: second").content)
        assertEquals("first：second", parsed("Room：first：second").content)
    }

    @Test fun `trimming applies only around boundary not inside body`() {
        val result = parsed("  Synthetic room  ：  Error: timeout  ")
        assertEquals("Synthetic room", result.targetRoom)
        assertEquals("Error: timeout", result.content)
    }

    @Test fun `unrecognized or incomplete observations stay rejected`() {
        for (text in listOf("No separator", "Room:", "Room：", ": body", "   "))
            assertNull(text, AccessibilityMessageParser().parse(event(text)))
    }

    @Test fun `main report mapper preserves mixed delimiter body`() {
        val bean = parsed("Synthetic room：Error: timeout").toReportBean()
        assertEquals("\"Synthetic room\"", bean.extras.getValue("targetRoom").toString())
        assertEquals("Error: timeout", bean.subMessageList!!.single().itemMessageList!!.single().text)
        assertEquals(0, bean.subMessageList!!.single().sender)
    }
}
