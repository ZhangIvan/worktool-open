package cn.worktool.open.app.lab

import android.graphics.Rect
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import android.util.AtomicFile
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import cn.worktool.open.core.accessibility.WorkToolAccessibilityService
import cn.worktool.open.core.accessibility.android.AndroidUiNode
import cn.worktool.open.feature.executor.runtime.QueryWindowFacts
import cn.worktool.open.feature.executor.runtime.QueryWindowPolicy
import org.json.JSONObject
import org.json.JSONArray
import cn.worktool.open.app.windowRejectionInventory
import cn.worktool.open.feature.executor.runtime.ActiveWindowOwner
import cn.worktool.open.feature.executor.runtime.QueryWindowInventory
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Lab-only DUMP-protected read-once diagnostic. No actions, arbitrary package/path, network or subscription.
 * Output is sensitive structural evidence (length is not anonymous), not approved calibration by itself.
 * 2s is a cooperative budget; a single platform Binder call cannot be forcibly interrupted safely. */
class LabStructureSnapshotReceiver:BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent) {
        val result=goAsync()
        val nonce=runCatching {
            val value=intent.getStringExtra("nonce")
            value?.takeIf { intent.action==ACTION && Regex("[0-9a-f]{32}").matches(it) && intent.extras?.keySet()==setOf("nonce") }
        }.getOrNull()
        val request=Request(context.applicationContext,nonce ?: "invalid",nonce!=null,result)
        // One coalescing request slot, one capture result slot, at most one capture. No unbounded queue.
        request.armTimeout()
        requests.getAndSet(request)?.finish("SUPERSEDED")
        kick()
    }
    private data class Request(val context:Context,val nonce:String,val valid:Boolean,val pending:PendingResult) {
        val created=now()
        val order=requestSequence.incrementAndGet()
        @Volatile var expired=false
        @Volatile var ticket:StructureProbeGate.Ticket?=null
        @Volatile private var timer:java.util.concurrent.ScheduledFuture<*>?=null
        private val finished=AtomicBoolean()
        fun armTimeout() {
            timer=watchdog.schedule({
                if(finished.compareAndSet(false,true)) {
                    expired=true
                    pending.resultCode=0;pending.resultData="TIMEOUT:$nonce";pending.finish()
                    timeouts.updateAndGet { old->if(old==null || old.order<order)this else old };kick()
                }
            },2000,TimeUnit.MILLISECONDS)
        }
        fun finish(code:String) {
            if(structureProbeDeadlineExpired(created,now()))expired=true
            if(finished.compareAndSet(false,true)) {
            timer?.cancel(false)
            val effective=if(expired)"TIMEOUT" else code
            pending.resultCode=if(effective=="OK")-1 else 0
            pending.resultData="$effective:$nonce";pending.finish()
        } }
    }
    private data class Completion(val request:Request,val ticket:StructureProbeGate.Ticket,val code:String,val structure:String?, val inventory:QueryWindowInventory?, val ownership:OwnershipReport?)
    companion object {
        const val ACTION="cn.worktool.open.app.lab.action.STRUCTURE_SNAPSHOT"
        private val requestSequence=java.util.concurrent.atomic.AtomicLong()
        private val watchdog=java.util.concurrent.ScheduledThreadPoolExecutor(1) { r->Thread(r,"lab-probe-deadline").apply { isDaemon=true } }.apply { removeOnCancelPolicy=true }
        private val timeouts=AtomicReference<Request?>()
        private val requests=AtomicReference<Request?>()
        private val completed=AtomicReference<Completion?>()
        private val draining=AtomicBoolean()
        private val control=ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,ArrayBlockingQueue<Runnable>(1),
            { r->Thread(r,"lab-probe-control").apply { isDaemon=true } },ThreadPoolExecutor.AbortPolicy())
        private val capture=ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,SynchronousQueue<Runnable>(),
            { r->Thread(r,"lab-probe-read-once").apply { isDaemon=true } },ThreadPoolExecutor.AbortPolicy())
        private var gate:StructureProbeGate?=null // control thread owns initialization, decisions and file commits
        private fun now()=SystemClock.elapsedRealtime()
        private fun kick() {
            if(!draining.compareAndSet(false,true))return
            try { control.execute {
                try { while(true) {
                    val request=requests.getAndSet(null)
                    if(request!=null){process(request);continue}
                    val timeout=timeouts.getAndSet(null)
                    if(timeout!=null){expire(timeout);continue}
                    val done=completed.getAndSet(null)
                    if(done!=null){complete(done);continue}
                    break
                } } finally {
                    draining.set(false)
                    if(requests.get()!=null || completed.get()!=null || timeouts.get()!=null)kick()
                }
            } } catch(_:Exception) {
                draining.set(false);requests.getAndSet(null)?.finish("WORKER_UNAVAILABLE")
            }
        }
        private fun process(request:Request) {
            val context=request.context
            try {
                val boot=Settings.Global.getInt(context.contentResolver,Settings.Global.BOOT_COUNT,-1)
                check(boot>=0)
                val prefs=context.getSharedPreferences("lab_structure_probe_cooldown",Context.MODE_PRIVATE)
                if(gate==null)gate=StructureProbeGate(::now,if(prefs.getInt("boot",-2)==boot)prefs.getLong("last",-1).takeIf { it>=0 } else null)
                val g=gate!!;val ticket=g.begin(request.valid && !request.expired);request.ticket=ticket
                if(!ticket.accepted){val code=if(request.expired)"TIMEOUT" else ticket.code;write(request,code,null);request.finish(code);return}
                // Persist boot-bound cooldown before touching windows; restart cannot reset the 30s gate.
                if(!prefs.edit().putInt("boot",boot).putLong("last",now()).commit())throw IllegalStateException()
                write(request,"PENDING",null) // old success removed before any new capture
                try { capture.execute {
                    var body:String?=null
                    var inventory:QueryWindowInventory?=null
                    var ownership:OwnershipReport?=null
                    val code=try {
                        val start=request.created;fun budget(){if(request.expired || now()-start !in 0..2000)throw StructureProbeRejected("TIMEOUT")
                            if(!g.current(ticket))throw StructureProbeRejected("SUPERSEDED")}
                        val service=WorkToolAccessibilityService.instance ?: throw StructureProbeRejected("SERVICE_UNAVAILABLE")
                        val selected=selectedRoot(service,::budget)
                        body=LabStructureProbeCore.snapshot(Node(selected.first),selected.second,::now,{g.current(ticket) && !request.expired},start)
                        budget();if(WorkToolAccessibilityService.instance !== service)throw StructureProbeRejected("SERVICE_CHANGED")
                        if(selectedRoot(service,::budget).second!=selected.second)throw StructureProbeRejected("WINDOW_CHANGED")
                        budget();"OK"
                    } catch(e:StructureProbeRejected){body=null;inventory=e.inventory;ownership=e.ownership;e.code} catch(_:Exception){body=null;"READ_FAILED"}
                    completed.set(Completion(request,ticket,code,body,inventory,ownership));kick()
                } } catch(_:Exception) { g.finish(ticket);write(request,"WORKER_UNAVAILABLE",null);request.finish("WORKER_UNAVAILABLE") }
            } catch(_:Exception) {
                // Best effort failure record; never mark success when storage/boot metadata fails.
                request.ticket?.let { gate?.finish(it) }
                runCatching { write(request,"STORAGE_OR_GATE_UNAVAILABLE",null) }.onFailure { clear(request.context) }
                request.finish("STORAGE_OR_GATE_UNAVAILABLE")
            }
        }
        private fun expire(request:Request) {
            val ticket=request.ticket ?: return
            val g=gate ?: return
            if(g.current(ticket)) {
                g.expire(ticket) // do not release busy: a blocked Binder still owns the capture worker
                runCatching { write(request,"TIMEOUT",null) }.onFailure { clear(request.context) }
            }
        }
        private fun clear(context:Context) { runCatching { AtomicFile(File(context.filesDir,"lab-structure-probe/result.json")).delete() } }
        private fun complete(done:Completion) {
            val g=gate ?: run { done.request.finish("SUPERSEDED");return }
            try {
                // Same serial control executor owns begin() and AtomicFile.finishWrite: no check/write race.
                if(!g.current(done.ticket)){done.request.finish("SUPERSEDED");return}
                val code=if(done.request.expired)"TIMEOUT" else done.code
                write(done.request,code,if(code=="OK")done.structure else null,if(code==done.code)done.inventory else null,if(code==done.code)done.ownership else null)
                done.request.finish(code)
                if(done.request.expired)write(done.request,"TIMEOUT",null)
            } catch(_:Exception) {
                runCatching { write(done.request,"WRITE_FAILED",null) }.onFailure { clear(done.request.context) };done.request.finish("WRITE_FAILED")
            } finally { g.finish(done.ticket) }
        }
        private fun write(request:Request,code:String,structure:String?,inventory:QueryWindowInventory?=null,ownership:OwnershipReport?=null) {
            val obj=JSONObject().put("schema",1).put("nonce",request.nonce).put("status",code)
                .put("elapsedMs",now()).put("package",LabStructureProbeCore.PACKAGE)
            if(code=="OK" && structure!=null)obj.put("structure",structure)
            if(inventory!=null && code!="OK")obj.put("windowDiagnostic",inventory.diagnostic())
            // Package ownership is private Lab evidence only; never business reply/log/network payload.
            if(code=="APPLICATION_WINDOW_AMBIGUOUS" && ownership!=null)obj.put("windowOwnership",ownershipJson(ownership))
            val bytes=obj.toString().toByteArray(Charsets.UTF_8)
            if(bytes.size>128*1024)throw StructureProbeRejected("BYTE_BUDGET")
            val dir=File(request.context.filesDir,"lab-structure-probe")
            check(dir.isDirectory || dir.mkdirs())
            val file=AtomicFile(File(dir,"result.json"));val output=file.startWrite()
            try { output.write(bytes);file.finishWrite(output) } catch(e:Exception){file.failWrite(output);throw e}
        }
        private fun selectedRoot(service:WorkToolAccessibilityService,budget:()->Unit):Pair<AccessibilityNodeInfo,Int> {
            budget();val windows=service.windows.orEmpty();budget()
            if(windows.size>LabWindowOwnership.WINDOW_LIMIT)throw StructureProbeRejected("WINDOW_LIMIT")
            val metadata=windows.map { w->budget();listOf(w.isActive,w.isFocused,w.type==AccessibilityWindowInfo.TYPE_APPLICATION) to w }
            val applicationCount=metadata.count { it.first[2] }
            if(applicationCount!=1) {
                // Diagnostic-only root metadata. Never select a usable page or traverse children after rejection.
                budget()
                val activeRead=runCatching { service.rootInActiveWindow }
                budget()
                val active=activeRead.getOrNull()
                val owner=runCatching {
                    val packageName=active?.packageName?.toString()
                    when {
                        activeRead.isFailure -> ActiveWindowOwner.UNKNOWN
                        active==null -> ActiveWindowOwner.MISSING
                        packageName==null -> ActiveWindowOwner.UNKNOWN
                        packageName==LabStructureProbeCore.PACKAGE -> ActiveWindowOwner.TARGET
                        else -> ActiveWindowOwner.OTHER
                    }
                }.getOrDefault(ActiveWindowOwner.UNKNOWN)
                val activeId=runCatching { active?.windowId }.getOrNull()
                val inventory=windowRejectionInventory(windows,owner,activeId,budget,triggerApplications=applicationCount)
                val ownership=LabWindowOwnership.inspect(windows.map { window -> object:OwnershipWindow {
                    override fun facts()=ownerFacts(window)
                    override fun currentFacts():OwnershipWindowFacts? {
                        check(WorkToolAccessibilityService.instance === service)
                        // Reacquire a new accessibility-window list, never reread the captured snapshot.
                        val current=service.windows.orEmpty()
                        if(current.size>LabWindowOwnership.WINDOW_LIMIT)return null
                        val matches=current.filter { it.id==window.id }
                        val found=matches.singleOrNull() ?: return null
                        val facts=ownerFacts(found)
                        check(WorkToolAccessibilityService.instance === service)
                        return facts
                    }
                    override fun rootFacts():OwnershipRootFacts? {
                        check(WorkToolAccessibilityService.instance === service)
                        val root=window.root ?: return null
                        try {
                            val facts=OwnershipRootFacts(root.windowId,root.packageName?.toString())
                            check(WorkToolAccessibilityService.instance === service)
                            return facts
                        } finally { root.recycle() }
                    }
                } },activeId,budget)
                throw StructureProbeRejected("APPLICATION_WINDOW_AMBIGUOUS",inventory,ownership)
            }
            val foreground=metadata.filter { it.first[0] || it.first[1] }
            val selected=foreground.singleOrNull() ?: throw StructureProbeRejected("FOREGROUND_AMBIGUOUS")
            val window=selected.second
            if(!selected.first[0] || !selected.first[1] || !selected.first[2])throw StructureProbeRejected("FOREGROUND_INVALID")
            val active=service.rootInActiveWindow ?: throw StructureProbeRejected("ACTIVE_ROOT_MISSING");budget()
            if(active.packageName?.toString()!=LabStructureProbeCore.PACKAGE)throw StructureProbeRejected("FOREIGN_FOREGROUND")
            val root=window.root ?: throw StructureProbeRejected("WINDOW_ROOT_MISSING");budget()
            val facts=QueryWindowFacts(true,active.windowId,foreground.size,selected.first[0],selected.first[1],selected.first[2],window.id,
                true,root.packageName?.toString()==LabStructureProbeCore.PACKAGE,root.windowId)
            if(QueryWindowPolicy.rejection(facts)!=null)throw StructureProbeRejected("WINDOW_POLICY_REJECTED")
            budget();return root to root.windowId
        }
        private fun ownerFacts(window:AccessibilityWindowInfo):OwnershipWindowFacts {
            val bounds=Rect();window.getBoundsInScreen(bounds)
            return OwnershipWindowFacts(window.id,window.type==AccessibilityWindowInfo.TYPE_APPLICATION,
                window.isActive,window.isFocused,window.layer,listOf(bounds.left,bounds.top,bounds.right,bounds.bottom))
        }
        private fun ownershipJson(report:OwnershipReport):JSONObject {
            val rows=JSONArray()
            report.rows.forEach { row ->
                val obj=JSONObject().put("ordinal",row.ordinal).put("state",row.state.name).put("owner",row.owner.name)
                    .put("application",row.application ?: JSONObject.NULL).put("active",row.active ?: JSONObject.NULL)
                    .put("focused",row.focused ?: JSONObject.NULL).put("matchesActiveRoot",row.matchesActiveRoot ?: JSONObject.NULL)
                row.privatePackageName?.let { obj.put("privatePackageName",it) }
                row.layer?.let { obj.put("layer",it) }
                row.bounds?.let { obj.put("bounds",JSONArray(it)) }
                rows.put(obj)
            }
            return JSONObject().put("schema",1).put("phase","POST_REJECTION").put("localOnly",true)
                .put("acceptanceProof",false).put("total",report.total.coerceAtMost(1000)).put("totalCapped",report.total>1000)
                .put("sampled",report.sampled).put("enumerationComplete",report.enumerationComplete)
                .put("ownersComplete",report.ownersComplete).put("rows",rows)
        }
        private class Node(private val raw:AccessibilityNodeInfo):StructureProbeNode {
            private val node=AndroidUiNode(raw)
            override val packageName get()=node.packageName
            override val windowId get()=raw.windowId
            override val className get()=node.className
            override val resourceId get()=node.viewIdResourceName
            override val bounds get()=node.bounds.let { listOf(it.left,it.top,it.right,it.bottom) }
            override val childCount get()=node.childCount
            override val clickable get()=node.isClickable
            override val checked get()=raw.isChecked
            override val editable get()=node.isEditable
            override val textLength get()=raw.text?.length ?: 0 // length only, never stringify/store/hash text
            override fun child(index:Int)=raw.getChild(index)?.let(::Node)
        }
    }
}
