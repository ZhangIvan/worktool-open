package cn.worktool.open.app
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LogStoreWriterCheckedTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun strictAppendPersistsReadableLineAndFailsWhenPathIsNotDirectory() {
        val dir = temp.newFolder("logs")
        val clock = { 1794268800000L }
        LogStoreWriter.appendLineChecked(dir, clock, "controller-test type=303 echoPresent=true echoBytes=8")
        assertTrue(LogStoreWriter.fileFor(dir, java.util.Date(clock())).readText().contains("type=303"))
        val notDir = temp.newFile("not-directory")
        try { LogStoreWriter.appendLineChecked(notDir, clock, "not-written"); fail("must fail") }
        catch (_: IllegalStateException) { }
        assertEquals("", notDir.readText())
    }
}
