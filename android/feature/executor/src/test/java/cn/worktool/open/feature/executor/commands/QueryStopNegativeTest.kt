package cn.worktool.open.feature.executor.commands
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.*
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.query.QueryResult
import cn.worktool.open.feature.executor.runtime.*
import org.junit.Assert.*
import org.junit.Test
class QueryStopNegativeTest {
 @Test fun samePayloadAndSuccessCannotDescribeStopObservation() {
  fun run(pages: List<List<String>>, clearAfterFirst:Boolean=false): Pair<ExecutionReport,QueryResult> {
   val w=FriendListWorld(friendPages=pages);val sink=RecordingQuerySink()
   val driver=object:UiDriver by w.driver {
    override fun scroll(node:cn.worktool.open.core.accessibility.tree.UiNode,direction:cn.worktool.open.core.accessibility.tree.ScrollDirection):Boolean {
     if(clearAfterFirst) { w.contacts.friendList!!.children.removeAll { it.text != "企业通讯录" };return true }
     return w.driver.scroll(node,direction)
    }
   }
   val report=CommandRunner(driver,w.gate).execute(CommandIntent.GetFriendList(maxPages=3),ExecutorRegistry.of(GetFriendListExecutor(sink)))
   assertEquals(if(clearAfterFirst) 2 else 1,report.queryStopDiagnostics?.observedPages)
   assertEquals(if(clearAfterFirst) QueryStopReason.EMPTY_REGION else QueryStopReason.SCROLL_REJECTED, report.queryStopDiagnostics?.reason)
   return report to sink.results.single().second
  }
  val first=run(listOf(listOf("same")))
  val second=run(listOf(listOf("same")),clearAfterFirst=true)
  assertEquals(first.second,second.second)
  assertEquals(ExecutionStatus.SUCCEEDED,first.first.status)
  assertEquals(first.first.status,second.first.status)
  assertEquals(first.first.executedSteps.size,second.first.executedSteps.size)
  assertNotNull("Legacy report lacks stop reason and observed-page count despite indistinguishable results",ExecutionReport::class.java.methods.find { it.name=="getQueryStopDiagnostics" })
 }
}
