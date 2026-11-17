package cn.worktool.open.core.protocol.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import cn.worktool.open.core.protocol.reliable.*
import cn.worktool.open.core.protocol.canonical.Jcs
import kotlinx.serialization.json.*

/** Separate v1 namespace; never reads, imports, prunes or migrates legacy journal. Synthetic candidate only. */
class SqliteReliableJournal private constructor(context: Context, name: String, override val scope: ReliableScope,
    private val protection: ReliablePayloadProtection, private val maxRows: Int, private val maxBytes: Long,
    useWal: Boolean = true, private val initialize: Boolean = true) : ReliableJournal {
    private val ownerFile = java.io.RandomAccessFile(context.getDatabasePath("$name.owner").also { it.parentFile?.mkdirs() },"rw")
    private val ownerLock = try { ownerFile.channel.tryLock() ?: error("Reliable store already owned") } catch(t: Throwable) { ownerFile.close();throw t }
    private val helper = Helper(context.applicationContext, name, useWal, initialize)
    private var poisoned = false
    private var closed = false
    private val identity = Jcs.canonicalize(JsonObject(scope.fields()))
    init {
        try {
        tx { db ->
            val prior = db.rawQuery("SELECT scope FROM owner WHERE id=1", null).use { if(it.moveToFirst()) it.getString(0) else null }
            if(prior == null) {
                check(initialize) { "Existing reliable journal has no owner" }
                db.execSQL("INSERT INTO owner(id,scope) VALUES(1,?)", arrayOf(identity))
            } else check(prior == identity) { "Journal scope mismatch; no adoption" }
        }
        recoverStarted()
        } catch(t: Throwable) {
            try { closeRecoveryResources({ helper.close() }, { ownerLock.release() }, { ownerFile.close() }) } catch (_: Throwable) { }
            throw t
        }
    }
    private fun <T> tx(block: (SQLiteDatabase) -> T): T = synchronized(helper) {
        check(!poisoned && !closed) { "Journal held after storage failure; reopen required" }
        try {
            val db = helper.writableDatabase
            db.beginTransaction()
            try { val result = block(db); db.setTransactionSuccessful(); result } finally { db.endTransaction() }
        } catch(t: Throwable) { poisoned = true; throw t }
    }
    private fun seal(kind: String, id: String, text: String) = protection.seal("$identity|$kind|$id", text.toByteArray(Charsets.UTF_8))
    private fun open(kind: String, id: String, bytes: ByteArray) = Json.parseToJsonElement(
        protection.open("$identity|$kind|$id", bytes).toString(Charsets.UTF_8)).jsonObject
    private fun get(db: SQLiteDatabase, id: String): OutRecord? = db.rawQuery(
        "SELECT body,state,attempts,next_at FROM outgoing WHERE id=?", arrayOf(id)).use {
        if(!it.moveToFirst()) null else OutRecord(LogicalEvent(open("out",id,it.getBlob(0))), OutState.valueOf(it.getString(1)),it.getInt(2),it.getLong(3))
    }
    override fun get(id: String) = tx { get(it,id) }
    override fun resultForCommand(commandId: String): LogicalEvent? = tx { db ->
        db.rawQuery("SELECT id FROM outgoing WHERE command_id=? AND purpose='result'",arrayOf(commandId)).use {
            if(!it.moveToFirst()) null else get(db,it.getString(0))!!.event }
    }
    private fun capacity(db: SQLiteDatabase, bytes: Int): Boolean {
        require(bytes <= 262144) { "Logical record exceeds 256 KiB" }
        return db.rawQuery("SELECT (SELECT COUNT(*) FROM outgoing)+(SELECT COUNT(*)+COALESCE(SUM(reserved),0) FROM commands), (SELECT COALESCE(SUM(bytes),0) FROM outgoing)+(SELECT COALESCE(SUM(bytes+reserved*262144),0) FROM commands)",null).use {
            it.moveToFirst(); it.getLong(0) < maxRows && it.getLong(1)+bytes <= maxBytes
        }
    }
    private fun append(db: SQLiteDatabase, event: LogicalEvent): Boolean {
        require(scope.matches(event.body))
        val prior = get(db,event.id)
        if(prior != null) { check(prior.event.canonical == event.canonical) { "Immutable event conflict" }; return true }
        if(!capacity(db,event.bytes)) return false
        val values = ContentValues().apply {
            put("command_id",event.commandId);put("purpose",event.body.getValue("purpose").jsonPrimitive.content)
            put("id",event.id); put("body",seal("out",event.id,event.canonical)); put("bytes",event.bytes)
            put("state",OutState.PENDING.name); put("attempts",0); put("next_at",0)
        }
        check(db.insertOrThrow("outgoing",null,values) != -1L)
        return true
    }
    override fun append(event: LogicalEvent) = tx { append(it,event) }
    override fun due(now: Long, limit: Int): List<OutRecord> = tx { db ->
        require(limit in 1..16)
        val ids = db.rawQuery("SELECT id FROM outgoing WHERE state IN ('PENDING','WAIT_ACK') AND next_at<=? ORDER BY next_at,rowid LIMIT ?",arrayOf(now.toString(),limit.toString())).use {
            val out = mutableListOf<String>(); while(it.moveToNext()) out += it.getString(0); out }
        ids.map { get(db,it)!! }
    }
    override fun attempted(id: String, now: Long): Boolean = tx { db ->
        val prior = get(db,id) ?: return@tx false
        if(prior.state !in setOf(OutState.PENDING,OutState.WAIT_ACK) || prior.nextAt > now) return@tx false
        val delay = minOf(60000L,1000L shl prior.attempts.coerceAtMost(6))
        val v=ContentValues().apply { put("state",OutState.WAIT_ACK.name); put("attempts",prior.attempts+1); put("next_at",now+delay) }
        check(db.update("outgoing",v,"id=? AND state=? AND attempts=?",arrayOf(id,prior.state.name,prior.attempts.toString()))==1)
        true
    }
    override fun confirm(id: String, ack: JsonObject): Boolean = tx { db ->
        val prior = get(db,id) ?: return@tx false
        if(!prior.event.ackMatches(ack)) return@tx false
        val proof=Jcs.canonicalize(ack)
        if(prior.state == OutState.CONFIRMED) {
            return@tx db.rawQuery("SELECT proof FROM outgoing WHERE id=?",arrayOf(id)).use {
                it.moveToFirst(); Jcs.canonicalize(open("ack",id,it.getBlob(0)))==proof }
        }
        if(prior.state != OutState.WAIT_ACK) return@tx false
        val v=ContentValues().apply { put("state",OutState.CONFIRMED.name); put("proof",seal("ack",id,proof)) }
        check(db.update("outgoing",v,"id=? AND state='WAIT_ACK'",arrayOf(id))==1)
        true
    }
    private fun command(db: SQLiteDatabase,id: String): DurableCommand? = db.rawQuery("SELECT body,state,result_id FROM commands WHERE id=?",arrayOf(id)).use {
        if(!it.moveToFirst()) null else DurableCommand(open("in",id,it.getBlob(0)),CommandState.valueOf(it.getString(1)),it.getString(2)) }
    override fun command(id: String) = tx { command(it,id) }
    override fun admit(command: DurableCommand): DurableCommand = tx { db ->
        require(scope.matches(command.body) && command.state in setOf(CommandState.ADMITTED,CommandState.DEFERRED))
        val prior=command(db,command.id)
        if(prior!=null) { check(prior.canonical==command.canonical) { "Immutable command conflict" }; return@tx prior }
        val watermark=db.rawQuery("SELECT epoch FROM owner WHERE id=1",null).use { it.moveToFirst(); it.getLong(0) }
        check(command.epoch==0L || command.epoch>=watermark) { "New command below admission watermark" }
        ReliableJson.validate(command.body)
        val bytes=command.canonical.toByteArray(Charsets.UTF_8).size
        require(bytes<=262144)
        check(capacity(db,262144))
        check(db.rawQuery("SELECT (SELECT COUNT(*) FROM outgoing)+(SELECT COUNT(*)+COALESCE(SUM(reserved),0) FROM commands)",null).use { it.moveToFirst();it.getLong(0)+2<=maxRows })
        check(db.rawQuery("SELECT (SELECT COALESCE(SUM(bytes),0) FROM outgoing)+(SELECT COALESCE(SUM(bytes+reserved*262144),0) FROM commands)",null).use { it.moveToFirst();it.getLong(0)+bytes+262144<=maxBytes }) { "Command capacity exhausted; no execution" }
        db.insertOrThrow("commands",null,ContentValues().apply { put("id",command.id);put("body",seal("in",command.id,command.canonical));put("bytes",bytes);put("state",command.state.name) })
        check(db.update("owner",ContentValues().apply { put("epoch",maxOf(watermark,command.epoch)) },"id=1",null)==1)
        command
    }
    override fun claim(id: String): Boolean = tx { db ->
        db.update("commands",ContentValues().apply { put("state",CommandState.STARTED.name) },"id=? AND state IN ('ADMITTED','DEFERRED')",arrayOf(id))==1 }
    override fun unknown(id: String) { tx { db ->
        check(db.update("commands",ContentValues().apply { put("state",CommandState.UNKNOWN.name) },"id=? AND state='STARTED'",arrayOf(id))==1) } }
    override fun complete(id: String,result: LogicalEvent): Boolean = tx { db ->
        val command=command(db,id) ?: error("Missing command")
        if(command.state==CommandState.COMPLETED) return@tx command.resultId==result.id && get(db,result.id)?.event?.canonical==result.canonical
        check(command.state==CommandState.STARTED && result.commandId==id)
        // Capacity is checked before changing either table. False leaves STARTED visible for UNKNOWN recovery.
        check(db.update("commands",ContentValues().apply { put("reserved",0) },"id=? AND state='STARTED' AND reserved=1",arrayOf(id))==1)
        check(append(db,result)) { "Reserved result capacity invariant failed" }
        check(db.update("commands",ContentValues().apply { put("state",CommandState.COMPLETED.name);put("result_id",result.id) },"id=? AND state='STARTED'",arrayOf(id))==1)
        true
    }
    override fun holdResultRaw(id: String,payload: JsonArray,reason: String) { tx { db ->
        // Escape UTF-16 code units before UTF-8 encoding; retain even unsupported/lone-surrogate output exactly.
        val raw=payload.toString().flatMap { c -> if(c.code>=128) "\\u%04x".format(c.code).toList() else listOf(c) }.joinToString("")
        require(raw.toByteArray(Charsets.UTF_8).size<=262144) { "Raw result exceeds reserved capacity; unresolved command retained" }
        val v=ContentValues().apply { put("state",CommandState.UNKNOWN.name);put("held_result",seal("held",id,raw));put("held_reason",reason) }
        check(db.update("commands",v,"id=? AND state='STARTED' AND reserved=1",arrayOf(id))==1)
    } }
    override fun commands(limit: Int): List<DurableCommand> = tx { db ->
        require(limit in 1..4096)
        db.rawQuery("SELECT id FROM commands ORDER BY rowid LIMIT ?",arrayOf(limit.toString())).use {
            val ids=mutableListOf<String>();while(it.moveToNext()) ids+=it.getString(0);ids }.map { command(db,it)!! } }
    override fun recoverStarted() { tx { it.execSQL("UPDATE commands SET state='UNKNOWN' WHERE state='STARTED'") } }
    override fun close() = synchronized(helper) { if(closed) return@synchronized
        closed=true; closeRecoveryResources({ helper.close() }, { ownerLock.release() }, { ownerFile.close() }) }
    private class Helper(context: Context,name: String, private val useWal: Boolean, private val initialize: Boolean):
        SQLiteOpenHelper(context,name,null,1,if(useWal) null else RecoveryCorruptionHandler) {
        override fun onConfigure(db: SQLiteDatabase) {
            if (useWal) db.enableWriteAheadLogging() else {
                db.disableWriteAheadLogging()
                check(db.rawQuery("PRAGMA journal_mode=DELETE", null).use { it.moveToFirst(); it.getString(0).equals("delete", true) })
            }
            db.execSQL("PRAGMA synchronous=FULL")
            check(db.rawQuery("PRAGMA synchronous",null).use { it.moveToFirst();it.getInt(0)==2 })
            check(db.rawQuery("PRAGMA journal_mode",null).use { it.moveToFirst();it.getString(0).equals(if(useWal) "wal" else "delete",true) })
        }
        override fun onCreate(db: SQLiteDatabase) {
            check(initialize) { "Existing reliable journal schema missing" }
            db.execSQL("CREATE TABLE owner(id INTEGER PRIMARY KEY CHECK(id=1),scope TEXT NOT NULL,epoch INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("CREATE TABLE outgoing(id TEXT PRIMARY KEY,command_id TEXT NOT NULL,purpose TEXT NOT NULL,body BLOB NOT NULL,bytes INTEGER NOT NULL,state TEXT NOT NULL CHECK(state IN ('PENDING','WAIT_ACK','CONFIRMED','HELD')),attempts INTEGER NOT NULL,next_at INTEGER NOT NULL,proof BLOB)")
            db.execSQL("CREATE UNIQUE INDEX one_result_per_command ON outgoing(command_id) WHERE purpose='result' AND command_id<>''")
            db.execSQL("CREATE TABLE commands(id TEXT PRIMARY KEY,body BLOB NOT NULL,bytes INTEGER NOT NULL,state TEXT NOT NULL CHECK(state IN ('ADMITTED','DEFERRED','STARTED','UNKNOWN','COMPLETED')),result_id TEXT REFERENCES outgoing(id),held_result BLOB,held_reason TEXT,reserved INTEGER NOT NULL DEFAULT 1 CHECK(reserved IN (0,1)))")
        }
        override fun onUpgrade(db: SQLiteDatabase,oldVersion: Int,newVersion: Int) { error("Migration prohibited") }
        override fun onDowngrade(db: SQLiteDatabase,oldVersion: Int,newVersion: Int) { error("Downgrade prohibited") }
    }
    companion object {
        /** App-owned new-partition preparation only; never accepts a UI path. */
        internal fun openPrepared(context: Context, partition: PreparedRecoveryPartition,
            protection: ReliablePayloadProtection, initialize: Boolean = true): SqliteReliableJournal {
            val owner = partition.owner
            val scope = ReliableScope(owner.realm, owner.deviceId, owner.pairing, owner.tokenVersion)
            return SqliteReliableJournal(context, partition.fileName, scope, protection, 4096, 16777216, useWal = false, initialize = initialize)
        }

        fun openSynthetic(context: Context, syntheticNamespace: String, scope: ReliableScope, protection: ReliablePayloadProtection,
            maxRows: Int=256,maxBytes: Long=4194304): SqliteReliableJournal {
            require(maxRows in 1..4096 && maxBytes in 262144..16777216)
            require(syntheticNamespace.matches(Regex("[a-zA-Z0-9_-]{1,48}")))
            return SqliteReliableJournal(context,"worktool_synthetic_reliable_v1_$syntheticNamespace.db",scope,protection,maxRows,maxBytes)
        }
    }
}
