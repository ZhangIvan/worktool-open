package io.worktool.open.prototype.transport

import android.os.Bundle
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.worktool.open.prototype.core.Binding
import io.worktool.open.prototype.core.DeviceLink
import io.worktool.open.prototype.core.EngineEvents
import io.worktool.open.prototype.core.Identity
import io.worktool.open.prototype.core.LinkListener
import io.worktool.open.prototype.core.NativeCommandEngine
import io.worktool.open.prototype.core.StoredCommand
import io.worktool.open.prototype.core.WireValidation
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Test-only draft; each method must run in an independent instrumentation invocation. */
@RunWith(AndroidJUnit4::class)
class JournalProcessBoundaryTest {
    private val now = Instant.parse("2030-01-01T00:00:00Z")
    private val device = "dev_test"
    private val command = "cmd_test"
    private val attempt = "attempt_test"

    private fun obj(vararg fields: Pair<String, Any>) =
        JSONObject().apply { fields.forEach { (name, value) -> put(name, value) } }

    private class TestLink(private val sessionId: String) : DeviceLink {
        var online = true
        val sent = mutableListOf<Sent>()
        data class Sent(val kind: String, val body: JSONObject, val id: String)
        override fun enroll(endpoint: String, enrollmentId: String, enrollmentToken: String, callback: (Result<Identity>) -> Unit) =
            error("This test never enrolls or connects")
        override fun connect(identity: Identity, listener: LinkListener) =
            error("This test never enrolls or connects")
        override fun send(kind: String, body: JSONObject): String? {
            if (!online) return null
            val eventId = "evt_sent_" + sessionId + "_" + (sent.size + 1)
            sent.add(Sent(kind, JSONObject(body.toString()), eventId))
            return eventId
        }
        override fun connected() = online
        override fun disconnect() { online = false }
    }

    private class Events : EngineEvents {
        val errors = mutableListOf<String>()
        override fun changed() = Unit
        override fun confirmationRequired(commandId: String, exportId: String, scopeDigest: String) =
            error("Synthetic text does not require confirmation")
        override fun protocolError(code: String) { errors.add(code) }
    }

    private fun frame(binding: Binding, kind: String, eventId: String, body: JSONObject) = obj(
        "version" to "1.0", "kind" to kind, "eventId" to eventId,
        "tenantId" to binding.tenantId, "deviceId" to binding.deviceId,
        "sessionId" to binding.sessionId, "seq" to 1L, "sentAt" to now.toString(),
        "mode" to "synthetic", "body" to body
    )

    private fun commandBody(): JSONObject {
        val body = obj(
            "commandId" to command, "attemptId" to attempt, "capability" to "message.send_text",
            "payload" to obj("targetId" to "target_demo", "text" to "Synthetic text only"),
            "policyVersion" to 1L, "requiresLocalConfirmation" to false,
            "expiresAt" to now.plusSeconds(120).toString()
        )
        return body.put("payloadDigest", WireValidation.payloadDigest(body, device))
    }

    private fun checkStored(j: SqliteJournal, acked: Boolean): StoredCommand {
        val row = requireNotNull(j.command(command))
        assertEquals("succeeded", row.stage)
        assertEquals(attempt, row.attemptId)
        assertFalse(row.stopped)
        assertEquals(acked, row.acked)
        assertEquals(1, j.recent().size)
        assertEquals(1, j.effectRows().size)
        val effect = JSONObject(j.effectRows().single())
        assertEquals("synthetic_inbox", effect.getString("kind"))
        assertEquals("target_demo", effect.getString("referenceId"))
        assertEquals("Synthetic text only", effect.getString("value"))
        val result = JSONObject(requireNotNull(row.result))
        assertEquals(command, result.getString("commandId"))
        assertEquals(attempt, result.getString("attemptId"))
        assertEquals("applied", result.getString("effectState"))
        assertEquals("APP_LOCAL_SYNTHETIC_APPLIED", result.getString("code"))
        if (acked) {
            assertTrue(j.pendingResults().isEmpty())
            assertNull(j.nextPendingResult())
        } else {
            val expected = WireValidation.canonicalDigest(result)
            assertEquals(expected, WireValidation.canonicalDigest(j.pendingResults().single()))
            assertEquals(expected, WireValidation.canonicalDigest(requireNotNull(j.nextPendingResult())))
        }
        assertTrue(j.pendingCommands().isEmpty())
        return row
    }

    private fun runPhase(phase: Int) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("io.worktool.open.prototype", context.packageName)
        val args = InstrumentationRegistry.getArguments()
        val nonce = requireNotNull(args.getString("runNonce"))
        require(Regex("[0-9a-f]{32}").matches(nonce))
        val expectedDigest = args.getString("expectedDigest")
        if (phase == 1) require(expectedDigest == null)
        else require(expectedDigest != null && Regex("[0-9a-f]{64}").matches(expectedDigest))
        val firstEventId = args.getString("firstEventId")
        if (phase == 2) require(firstEventId != null && Regex("evt_sent_sess_p1_[1-9][0-9]*").matches(firstEventId))
        else require(firstEventId == null)
        val tenant = "tenant_" + nonce
        val binding = Binding(tenant, device, "sess_p" + phase, 1L, now.toEpochMilli())
        val link = TestLink(binding.sessionId)
        val events = Events()
        val journal = SqliteJournal(context, tenant, device)
        val resultDigest: String
        try {
            val engine = NativeCommandEngine(journal, link, events, clock = { now.toEpochMilli() })
            when (phase) {
                1 -> {
                    assertTrue("Fresh nonce required", journal.recent().isEmpty())
                    assertTrue(journal.effectRows().isEmpty())
                    engine.ready(binding)
                    engine.resume()
                    engine.frame(frame(binding, "command", "evt_cmd_p1", commandBody()))
                    listOf("accepted", "started", "execution_result").forEach { kind ->
                        assertEquals(1, link.sent.count { it.kind == kind })
                    }
                    checkStored(journal, false)
                }
                2 -> {
                    val before = checkStored(journal, false)
                    assertEquals(expectedDigest, WireValidation.canonicalDigest(JSONObject(requireNotNull(before.result))))
                    engine.ready(binding)
                    val replay = link.sent.single()
                    assertEquals("execution_result", replay.kind)
                    assertNotEquals("Replay must use a new session event ID", firstEventId, replay.id)
                    assertEquals(expectedDigest, WireValidation.canonicalDigest(replay.body))
                    engine.frame(frame(binding, "result_ack", "evt_ack_p2",
                        obj("commandId" to command, "ackEventId" to replay.id)))
                    assertEquals(1, link.sent.count { it.kind == "execution_result" })
                    checkStored(journal, true)
                }
                3 -> {
                    val before = checkStored(journal, true)
                    assertEquals(expectedDigest, WireValidation.canonicalDigest(JSONObject(requireNotNull(before.result))))
                    engine.ready(binding)
                    assertTrue("An acknowledged result must not be replayed", link.sent.isEmpty())
                    checkStored(journal, true)
                }
                else -> error("Unknown phase")
            }
            assertTrue(events.errors.toString(), events.errors.isEmpty())
            assertTrue(link.online)
            resultDigest = WireValidation.canonicalDigest(JSONObject(requireNotNull(journal.command(command)?.result)))
            if (phase != 1) assertEquals(expectedDigest, resultDigest)
        } finally {
            journal.close()
        }
        instrumentation.sendStatus(2, Bundle().apply {
            putString("worktool_session", binding.sessionId)
            link.sent.singleOrNull { it.kind == "execution_result" }?.let {
                putString("worktool_result_event", it.id)
            }
            putString("worktool_phase", listOf(phase, nonce, Process.myPid(),
                Process.getStartElapsedRealtime(), resultDigest).joinToString("/"))
        })
    }

    @Test fun writePending() = runPhase(1)
    @Test fun replayAndAck() = runPhase(2)
    @Test fun verifyAfterAck() = runPhase(3)
}
