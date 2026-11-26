package cn.worktool.open.app.lab

/** Pure metadata port: deliberately exposes no text, description, hash, parent or action method. */
internal interface StructureProbeNode {
    val packageName:String?;val windowId:Int;val className:String?;val resourceId:String?
    val bounds:List<Int>;val childCount:Int;val clickable:Boolean;val checked:Boolean;val editable:Boolean
    val textLength:Int
    fun child(index:Int):StructureProbeNode?
}
internal fun structureProbeDeadlineExpired(started:Long,now:Long)=now-started !in 0..2000

internal class StructureProbeRejected(val code:String, val inventory:cn.worktool.open.feature.executor.runtime.QueryWindowInventory? = null, val ownership:OwnershipReport? = null):RuntimeException(code)
internal object LabStructureProbeCore {
    const val PACKAGE="com.tencent.wework"
    const val MAX_DEPTH=32
    const val MAX_NODES=1000
    fun snapshot(root:StructureProbeNode,window:Int,clock:()->Long,current:()->Boolean,started:Long=clock()):String {
        var count=0;var bytes=0
        val lines=StringBuilder()
        fun budget() { if(!current())throw StructureProbeRejected("SUPERSEDED")
            if(structureProbeDeadlineExpired(started,clock()))throw StructureProbeRejected("TIME_BUDGET") }
        fun visit(n:StructureProbeNode,depth:Int) {
            // 2026-11-26 真机实证：企微 5.0.13 群聊页最大深度 21（根=0），旧上限 20 一进会话页就 TREE_BUDGET。
            // 上限与采集读取器的校准预算（RoomPageStructure.maxDepth=32）对齐；节点数上限不变。
            budget();if(depth>MAX_DEPTH || ++count>MAX_NODES)throw StructureProbeRejected("TREE_BUDGET")
            if(n.packageName!=PACKAGE || n.windowId!=window)throw StructureProbeRejected("WINDOW_CHANGED")
            val cls=n.className ?: throw StructureProbeRejected("UNREADABLE_METADATA")
            val id=n.resourceId
            if(!Regex("[A-Za-z0-9_.$]{1,160}").matches(cls) ||
                (id!=null && !Regex("(?:com[.]tencent[.]wework|android):id/[A-Za-z0-9_]{1,128}").matches(id)))throw StructureProbeRejected("UNSAFE_METADATA")
            val bounds=n.bounds;val children=n.childCount
            if(bounds.size!=4 || children !in 0..200)throw StructureProbeRejected("TREE_BUDGET")
            val length=n.textLength
            if(length !in 0..1048576)throw StructureProbeRejected("TEXT_LENGTH_BUDGET")
            val line="$depth|$cls|${id ?: "-"}|${bounds.joinToString(",")}|$children|${n.clickable}|${n.checked}|${n.editable}|$length\n"
            budget();bytes+=line.toByteArray(Charsets.UTF_8).size
            if(bytes>128*1024)throw StructureProbeRejected("BYTE_BUDGET")
            lines.append(line)
            for(i in 0 until children) { budget();visit(n.child(i) ?: throw StructureProbeRejected("UNREADABLE_NODE"),depth+1) }
        }
        visit(root,0);budget();return lines.toString()
    }
}
internal class StructureProbeGate(private val clock:()->Long,initialLastAccepted:Long?=null) {
    data class Ticket(val generation:Long,val accepted:Boolean,val code:String)
    private var generation=0L;private var busy=false;private var lastAccepted:Long?=initialLastAccepted
    @Synchronized fun begin(valid:Boolean):Ticket {
        val g=++generation;val now=clock()
        val reason=when { !valid->"INVALID_REQUEST";busy->"BUSY";lastAccepted?.let { now-it !in 30000..Long.MAX_VALUE }==true->"COOLDOWN";else->null }
        if(reason!=null)return Ticket(g,false,reason)
        busy=true;lastAccepted=now;return Ticket(g,true,"PENDING")
    }
    @Synchronized fun current(ticket:Ticket)=ticket.generation==generation
    @Synchronized fun expire(ticket:Ticket) { if(current(ticket))generation++ }
    @Synchronized fun finish(ticket:Ticket) { if(ticket.accepted)busy=false }
}
