package cn.worktool.open.app

import cn.worktool.open.core.protocol.WeworkMessageBean
import cn.worktool.open.core.protocol.transport.Scheduler
import cn.worktool.open.core.protocol.transport.Cancellable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal sealed interface CaptureConsentDecision

internal fun dispatchCaptureConsentDecision(
    current: () -> RuntimeCaptureConsent?,
    row: CaptureConsentRow,
    allow: Boolean,
    result: (Boolean) -> Unit,
) {
    val controller = current()
    if (controller == null) result(false)
    else controller.decide(row.decision, allow, { current() === controller }, result)
}

/** Lock order: protocol -> capture boundary -> consent. State mutations only take boundary -> consent.
 * Never acquire protocol or perform calibration I/O while holding the capture boundary. */
internal class RuntimeCaptureConsent(
    private val consent:CaptureConsent,private val loop:DeviceSessionLoop,private val scheduler:Scheduler,
    private val profileUnavailable: String? = null,
    private val attemptBudget: CaptureAttemptBudget? = null,
    private val refreshReview:()->((CaptureScope)->String?),
) {
    private inner class Decision(
        val epoch: Long,
        val generation: Long,
        val id: String,
        val scope: String,
        val review: String?,
        val singleSnapshot: Boolean,
    ) : CaptureConsentDecision {
        val owner = this@RuntimeCaptureConsent
    }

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
        val generation = loop.captureScopeGeneration() ?: return emptyList()
        return loop.withCaptureBoundary {
            if (stopped) emptyList()
            else consent.rows(generation).map { row ->
                val local = if (row.singleSnapshot) budgetStatus(row.id) else null
                val available = row.available && (local == null || local == CaptureAttemptBudget.Status.AVAILABLE)
                row.copy(
                    available = available,
                    approved = row.approved && available,
                    localBudget = local,
                    decision = Decision(epoch, generation, row.id, row.scopeFingerprint, row.reviewFingerprint, row.singleSnapshot),
                )
            }
        }
    }
    fun diagnostic():String {
        profileUnavailable?.let { return it }
        val generation=loop.captureScopeGeneration()
        return loop.withCaptureBoundary { consent.diagnostic(generation) }
    }
    private fun owns(handle: Decision, generation: Long?): Boolean =
        !stopped && handle.owner === this && handle.epoch == epoch && handle.generation == generation

    private fun budgetStatus(id: String): CaptureAttemptBudget.Status =
        attemptBudget?.status(id) ?: CaptureAttemptBudget.Status.UNKNOWN

    private fun mayDecide(handle: Decision, generation: Long?, allow: Boolean): Boolean =
        owns(handle, generation) && (!allow || (handle.review != null &&
            (!handle.singleSnapshot || budgetStatus(handle.id) == CaptureAttemptBudget.Status.AVAILABLE))) &&
            consent.decisionMatches(generation, handle.id, handle.scope, handle.review.takeIf { allow })

    fun decisionApplied(
        decision: CaptureConsentDecision?, allow: Boolean, controllerCurrent: () -> Boolean,
    ): Boolean {
        val handle = decision as? Decision ?: return false
        val generation = loop.captureScopeGeneration()
        return loop.withCaptureBoundary {
            controllerCurrent() && mayDecide(handle, generation, allow) &&
                consent.decisionApplied(generation, handle.id, handle.scope, handle.review, allow)
        }
    }

    fun decide(
        decision: CaptureConsentDecision?, allow: Boolean, controllerCurrent: () -> Boolean, result: (Boolean) -> Unit,
    ) {
        val handle = decision as? Decision ?: return result(false)
        if (handle.owner !== this) return result(false)
        val generation = loop.captureScopeGeneration()
        if (!allow) {
            val revoked = loop.withCaptureBoundary {
                if (!controllerCurrent() || !mayDecide(handle, generation, allow = false)) false
                else {
                    decisionEpoch++
                    consent.decide(generation, handle.id, false)
                }
            }
            result(revoked)
            return
        }
        val ticket = loop.withCaptureBoundary {
            if (!controllerCurrent() || !mayDecide(handle, generation, allow = true)) null else ++decisionEpoch
        } ?: return result(false)
        scheduler.schedule(0) {
            val before = loop.captureScopeGeneration()
            val live = loop.withCaptureBoundary {
                controllerCurrent() && ticket == decisionEpoch && mayDecide(handle, before, allow = true)
            }
            if (!live) return@schedule result(false)
            val fresh = runCatching { refreshReview() }.getOrNull() // package/assets checked outside all locks
            val after = loop.captureScopeGeneration()
            val accepted = loop.withCaptureBoundary {
                controllerCurrent() && ticket == decisionEpoch && fresh != null &&
                    mayDecide(handle, after, allow = true) &&
                    consent.decide(after, handle.id, true) { scope -> fresh(scope).takeIf { it == handle.review } }
            }
            result(accepted)
        }
    }
    fun revoke() {
        val old=loop.withCaptureBoundary { epoch++;decisionEpoch++;taskGeneration++;consent.revokeAll();task.getAndSet(null) }
        old?.cancel()
    }
    @Volatile private var lastDenial: String? = null
    /** 最近一次 allowed() 为假的原因（controller-stopped 或 CaptureConsent.denial）；诊断用。 */
    fun denial(): String? = lastDenial
    fun allowed(a:MessageCaptureApproval,i:MessageCalibrationIdentity):Boolean {
        val generation=loop.captureScopeGeneration()
        val ok = loop.withCaptureBoundary { !stopped && consent.allowed(generation,a,i) }
        if (!ok) lastDenial = if (loop.withCaptureBoundary { stopped }) "controller-stopped" else "consent: ${consent.denial()}"
        return ok
    }
    fun openAttempt(
        generation: Long,
        approval: MessageCaptureApproval,
        identity: MessageCalibrationIdentity,
        bindingCurrent: () -> Boolean,
    ): CaptureObservationAttempt? {
        if (!bindingCurrent() || loop.observationGeneration() != generation) return null
        val captured = loop.withCaptureBoundary {
            if (stopped || !bindingCurrent()) null
            else consent.approvedScope(generation, approval, identity)?.let { epoch to it }
        } ?: return null
        val (captureEpoch, scope) = captured
        if (scope.singleSnapshot &&
            attemptBudget?.claim(scope.id, consent.subjectDigest(scope, approval), scope.expiresAt) != true
        ) return null

        fun stillAuthorized(): Boolean = !stopped && bindingCurrent() && epoch == captureEpoch &&
            consent.approvedScope(generation, approval, identity) == scope

        val attempt = CaptureObservationAttempt(
            current = {
                loop.observationGeneration() == generation && loop.withCaptureBoundary { stillAuthorized() }
            },
            publish = { bean ->
                if (!scope.singleSnapshot) admit(generation, bean) { stillAuthorized() }
                else publishBounded(generation, bean, scope, ::stillAuthorized)
            },
        )
        return attempt.takeIf { it.current() }
    }

    private fun publishBounded(
        generation: Long,
        bean: WeworkMessageBean,
        scope: CaptureScope,
        stillAuthorized: () -> Boolean,
    ): Boolean {
        val header = bean.extras["capture"] as? JsonObject ?: return false
        if ("grantId" in header || "captureMode" in header) return false
        val marked = bean.copy(extras = bean.extras + ("capture" to JsonObject(header + mapOf(
            "grantId" to JsonPrimitive(scope.id),
            "captureMode" to JsonPrimitive(CaptureScope.SINGLE_SNAPSHOT),
        ))))
        if (!MessageCollectionProfiles.wireFits(marked)) return false
        return loop.admitLeasedObservation(generation, marked) {
            stillAuthorized() && consent.allowsBean(generation, marked, scope)
        }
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
