package cn.worktool.open.app

import cn.worktool.open.core.protocol.WeworkMessageBean
import cn.worktool.open.core.protocol.transport.Scheduler
import cn.worktool.open.core.protocol.transport.Cancellable
import kotlinx.serialization.json.JsonObject

/** Lock order: protocol -> capture boundary -> consent. State mutations only take boundary -> consent.
 * Never acquire protocol or perform calibration I/O while holding the capture boundary. */
internal class RuntimeCaptureConsent(
    private val consent:CaptureConsent,private val loop:DeviceSessionLoop,private val scheduler:Scheduler,
    private val profileUnavailable: String? = null,
    private val refreshReview:()->((CaptureScope)->String?),
) {
    private var stopped=false // all access under capture boundary
    private var epoch=0L
    private var decisionEpoch=0L
    private var taskGeneration=0L
    private val task=java.util.concurrent.atomic.AtomicReference<Cancellable?>()
    fun begin() {
        if (profileUnavailable != null) return
        val pending=loop.withCaptureBoundary {
            if(stopped)null else { epoch++;decisionEpoch++;taskGeneration++;consent.stop();epoch to task.getAndSet(null) }
        } ?: return
        pending.second?.cancel()
        val ticket=pending.first
        scheduleOwned(0,ticket) {
            val generation=loop.captureScopeGeneration()
            val request=loop.withCaptureBoundary {
                if(stopped || ticket!=epoch)null else consent.begin(generation)
            }
            send(request,ticket);scheduleTick(ticket)
        }
    }
    private fun scheduleOwned(delay:Long,ticket:Long,action:()->Unit) {
        val slot=loop.withCaptureBoundary { if(stopped || ticket!=epoch)null else ++taskGeneration } ?: return
        val scheduled=scheduler.schedule(delay,action)
        var old:Cancellable?=null
        val installed=loop.withCaptureBoundary {
            if(stopped || ticket!=epoch || slot!=taskGeneration)false
            else { old=task.getAndSet(scheduled);true }
        }
        // A synchronously fired callback may already own a successor slot. Never replace it.
        if(installed)old?.cancel() else scheduled.cancel() // cancellation stays outside boundary
    }
    private fun send(request:Pair<Long,String>?,ticket:Long) {
        if(request!=null && !loop.requestCaptureScope(request.first,request.second) {
            // Protocol already holds this same boundary through build and ws.send.
            !stopped && ticket==epoch && consent.pendingMatches(request.first,request.second)
        })loop.withCaptureBoundary { consent.rejectRequest(request.first,request.second) }
    }
    private fun scheduleTick(ticket:Long) {
        if(!loop.withCaptureBoundary { !stopped && ticket==epoch && consent.isActive() })return
        scheduleOwned(1000,ticket) {
            val generation=loop.captureScopeGeneration()
            val request=loop.withCaptureBoundary {
                if(stopped || ticket!=epoch)null else consent.tick(generation)
            }
            send(request,ticket);scheduleTick(ticket)
        }
    }
    fun receive(generation:Long,body:JsonObject?)=loop.withCaptureBoundary {
        if(!stopped)consent.receive(generation,body)
    }
    fun rows():List<CaptureConsentRow> {
        val generation=loop.captureScopeGeneration()
        return loop.withCaptureBoundary { consent.rows(generation) }
    }
    fun diagnostic():String {
        profileUnavailable?.let { return it }
        val generation=loop.captureScopeGeneration()
        return loop.withCaptureBoundary { consent.diagnostic(generation) }
    }
    fun decide(id:String,allow:Boolean,result:(Boolean)->Unit) {
        val generation=loop.captureScopeGeneration()
        val ticket=loop.withCaptureBoundary {
            decisionEpoch++
            if(!allow) { Triple(epoch,decisionEpoch,!stopped && consent.decide(generation,id,false)) }
            else Triple(epoch,decisionEpoch,false)
        }
        if(!allow){result(ticket.third);return}
        scheduler.schedule(0) {
            val fresh=runCatching { refreshReview() }.getOrNull() // package/assets checked outside all locks
            val current=loop.captureScopeGeneration()
            val accepted=loop.withCaptureBoundary {
                !stopped && ticket.first==epoch && ticket.second==decisionEpoch && fresh!=null && consent.decide(current,id,true,fresh)
            }
            result(accepted)
        }
    }
    fun revoke() {
        val old=loop.withCaptureBoundary { epoch++;decisionEpoch++;taskGeneration++;consent.revokeAll();task.getAndSet(null) }
        old?.cancel()
    }
    fun allowed(a:MessageCaptureApproval,i:MessageCalibrationIdentity):Boolean {
        val generation=loop.captureScopeGeneration()
        return loop.withCaptureBoundary { !stopped && consent.allowed(generation,a,i) }
    }
    fun admit(generation: Long, bean: WeworkMessageBean, bindingCurrent: () -> Boolean = { true }) =
        loop.admitLeasedObservation(generation, bean) {
            bindingCurrent() && !stopped && consent.allowsBean(generation, bean)
    }
    fun stop() {
        val old=loop.withCaptureBoundary { stopped=true;epoch++;decisionEpoch++;taskGeneration++;consent.stop("会话已停止，本机同意已清除");task.getAndSet(null) }
        old?.cancel()
    }
}
