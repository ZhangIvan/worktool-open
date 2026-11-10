package cn.worktool.open.app

import cn.worktool.open.core.protocol.WeworkMessageBean
import cn.worktool.open.core.protocol.transport.Scheduler
import cn.worktool.open.core.protocol.transport.Cancellable
import kotlinx.serialization.json.JsonObject

/** Owns explicit synchronization only. No startup/reconnect auto-probe, no journal replay. */
internal class RuntimeCaptureConsent(
    private val consent:CaptureConsent,private val loop:DeviceSessionLoop,private val scheduler:Scheduler,
    private val refreshReview:()->((CaptureScope)->String?),
) {
    @Volatile private var stopped=false
    private var task:Cancellable?=null
    private val epoch=java.util.concurrent.atomic.AtomicLong()
    @Synchronized fun begin() {
        if(stopped)return
        task?.cancel()
        val ticket=epoch.incrementAndGet()
        task=scheduler.schedule(0) {
            if(stopped || ticket!=epoch.get())return@schedule
            val request=synchronized(this) {
                if(stopped || ticket!=epoch.get())null else consent.begin(loop.captureScopeGeneration())
            }
            send(request)
            scheduleTick(ticket)
        }
    }
    private fun send(request:Pair<Long,String>?) {
        if(request!=null && !loop.requestCaptureScope(request.first,request.second))consent.stop("范围请求未被接纳；不会重发，请明确重新刷新")
    }
    @Synchronized private fun scheduleTick(ticket:Long) {
        if(stopped || ticket!=epoch.get())return
        task=scheduler.schedule(1000) {
            if(stopped || ticket!=epoch.get())return@schedule
            val request=synchronized(this) {
                if(stopped || ticket!=epoch.get())null else consent.tick(loop.captureScopeGeneration())
            }
            send(request)
            // Inactive consent ticks do no I/O. Keep no polling after any failed/expired request.
            if(consent.isActive())scheduleTick(ticket)
        }
    }
    fun receive(generation:Long,body:JsonObject?) { if(!stopped)consent.receive(generation,body) }
    fun rows()=consent.rows(loop.captureScopeGeneration())
    fun diagnostic()=consent.diagnostic(loop.captureScopeGeneration())
    fun decide(id:String,allow:Boolean,result:(Boolean)->Unit) {
        if(!allow) { result(!stopped && consent.decide(loop.captureScopeGeneration(),id,false));return }
        val ticket=epoch.get()
        scheduler.schedule(0) {
            val fresh=runCatching { refreshReview() }.getOrNull()
            val accepted=synchronized(this) {
                !stopped && ticket==epoch.get() && fresh!=null && consent.decide(loop.captureScopeGeneration(),id,true,fresh)
            }
            result(accepted)
        }
    }
    @Synchronized fun revoke() { epoch.incrementAndGet();consent.revokeAll();synchronized(this){task?.cancel();task=null} }
    fun allowed(a:MessageCaptureApproval,i:MessageCalibrationIdentity)=!stopped && consent.allowed(loop.captureScopeGeneration(),a,i)
    fun admit(generation:Long,bean:WeworkMessageBean)=!stopped && loop.admitLeasedObservation(generation,bean) {
        !stopped && consent.allowsBean(generation,bean)
    }
    @Synchronized fun stop() { stopped=true;epoch.incrementAndGet();task?.cancel();task=null;consent.stop("会话已停止，本机同意已清除") }
}
