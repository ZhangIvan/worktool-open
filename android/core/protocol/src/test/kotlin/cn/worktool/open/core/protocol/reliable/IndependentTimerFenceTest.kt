package cn.worktool.open.core.protocol.reliable
import cn.worktool.open.core.protocol.transport.*
import org.junit.Assert.*
import org.junit.Test
class IndependentTimerFenceTest {
 private class Timer:Scheduler { val callbacks=mutableListOf<()->Unit>();override fun schedule(delayMillis:Long,task:()->Unit):Cancellable {callbacks+=task;return object:Cancellable{override fun cancel(){callbacks.remove(task)}}} }
 private class Wire:WsTransport {var sends=0;var closes=0;override fun connect(url:String,listener:TransportListener){listener.onOpen()};override fun send(text:String):Boolean{sends++;return true};override fun close(code:Int,reason:String){closes++} }
 @Test fun cancelledOldHeartbeatCannotWriteToReplacementTransport(){
  val timer=Timer();val wires=mutableListOf<Wire>();var now=0L
  val c=ReconnectingWsClient(object:WsTransport.Factory{override fun create()=Wire().also{wires+=it}}, {"https://example.invalid"},onServerMessage={},heartbeatFrame={"synthetic"},heartbeatIntervalMillis=100,inactivityTimeoutMillis=1000,backoff=BackoffPolicy(),scheduler=timer,clock={now},strictSendLock=Any())
  c.start();val oldHeartbeat=timer.callbacks[0];c.stop();c.start();oldHeartbeat()
  println("newTransportSendsAfterStaleHeartbeat=${wires.last().sends}")
  assertEquals("cancelled callback from old generation must have no authority",0,wires.last().sends);c.stop()
 }
 @Test fun cancelledOldTimeoutCannotCloseReplacementTransport(){
  val timer=Timer();val wires=mutableListOf<Wire>();var now=0L
  val c=ReconnectingWsClient(object:WsTransport.Factory{override fun create()=Wire().also{wires+=it}}, {"https://example.invalid"},onServerMessage={},heartbeatFrame={"synthetic"},heartbeatIntervalMillis=100,inactivityTimeoutMillis=1000,backoff=BackoffPolicy(),scheduler=timer,clock={now},strictSendLock=Any())
  c.start();val oldTimeout=timer.callbacks[1];c.stop();c.start();now=1001;oldTimeout()
  println("newTransportClosesAfterStaleTimeout=${wires.last().closes}")
  assertEquals("cancelled callback from old generation must not close current socket",0,wires.last().closes);c.stop()
 }
}
