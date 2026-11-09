package cn.worktool.open.app

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.widget.*
import cn.worktool.open.core.protocol.android.AndroidControlledRecoveryInstallation
import cn.worktool.open.core.protocol.android.ControlledRecoveryInstallation
import java.util.concurrent.Executors

/** Real submit wiring, deliberately default OFF. No intent, preference or UI switch enables it.
 * Platform access, credentials, TLS and all currentness checks run only on the worker.
 */
class ControlledRecoveryActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var installation: ControlledRecoveryInstallation
    private lateinit var output: TextView
    private lateinit var code: EditText
    private var visible = false
    private var request = 0L
    private var busy = false
    private data class ViewResult(val text: String, val capability: ControlledRecoveryInstallation.Capability? = null,
        val page: RecoveryHistoryPage? = null)
    private var shownPage: RecoveryHistoryPage? = null
    private var pendingSubmission: ControlledRecoveryInstallation.Submission? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installation = AndroidControlledRecoveryInstallation.create(applicationContext) // enabled=false
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }
        layout.addView(TextView(this).apply { text = "Independent recovery installation: disabled experimental entry. New empty history only, no legacy import. Pair creates a new private identity. Renewal needs authenticated server continuity. No command execution or session startup." })
        val origin = EditText(this).apply { hint = "Exact HTTPS origin"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI; isSaveEnabled = false }
        code = EditText(this).apply { hint = "One-time pairing code"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; isSaveEnabled = false }
        layout.addView(origin); layout.addView(code)
        fun button(label: String, action: () -> Unit) { layout.addView(Button(this).apply { text = label; setOnClickListener { action() } }) }
        button("Submit new installation") {
            val destination = origin.text.toString(); val pairingCode = code.text.toString(); code.text.clear()
            perform { submission -> ViewResult(describe(installation.submitPair(destination, pairingCode, submission = submission))) }
        }
        button("Submit authenticated renewal") { perform { submission -> ViewResult(describe(installation.submitRenew(submission))) } }
        button("Read first page") { readPage(0, null) }
        button("Read next page") { shownPage?.let { page -> page.next?.let { readPage(page.partition, it) } } }
        button("Read next partition") { shownPage?.let { if (it.partition + 1 < it.partitionCount) readPage(it.partition + 1, null) } }
        button("Retire independent installation") { perform { submission -> ViewResult(describe(installation.retire(submission))) } }
        button("Cancel / close") { pendingSubmission?.cancel(); installation.cancel(); finish() }
        layout.addView(TextView(this).apply { text = "Cancellation cannot recall a sent server request or undo an already-started commit. Unknown results remain held; never retry automatically. Retire only disables this local domain, retaining key/files; server token and pairing are NOT revoked. An ordinary 201 without authenticated rotation is not renewal success." })
        output = TextView(this).apply { text = "DISABLED. Android acceptance and explicit access authorization are still required." }
        layout.addView(output)
        setContentView(ScrollView(this).apply { addView(layout) })
    }
    private fun describe(result: ControlledRecoveryInstallation.Result): String = when (result) {
        ControlledRecoveryInstallation.Result.READY -> "Local installation commit confirmed. No executing session was started."
        ControlledRecoveryInstallation.Result.CANCELLED -> "Stopped waiting. A server request or already-started local commit may have occurred. No automatic retry."
        ControlledRecoveryInstallation.Result.RETIRED -> "Locally disabled. Keys and history retained; server token/pairing NOT revoked."
        else -> result.name
    }
    private fun readPage(partition: Int, cursor: Any?) = perform { _ ->
        val cap = installation.currentCapability() ?: return@perform ViewResult("Unavailable: no current installed capability.")
        val source = InstalledRecoveryHistorySource(applicationContext, cap.coordinator, cap.installation)
        val page = source.read(partition, cursor)
        check(source.isCurrent()) // Worker-only disk check immediately before queuing delivery.
        ViewResult("Partition ${page.partition + 1}/${page.partitionCount}; count ${page.matchingCount}; " +
            (if (page.next == null) "end of partition" else "more pages available") + "\n" +
            page.entries.joinToString("\n") { "${it.commandId}: ${it.storedState}; delivery unverified" }, cap, page)
    }
    private fun perform(action: (ControlledRecoveryInstallation.Submission) -> ViewResult) {
        if (!visible || busy) return
        busy = true
        val ticket = ++request
        val submission = ControlledRecoveryInstallation.Submission().also { pendingSubmission = it }
        output.text = "Working..."
        worker.execute {
            val result = try { action(submission) } catch (_: Exception) { ViewResult("Unavailable; no automatic retry or repair.") }
            runOnUiThread {
                if (visible && request == ticket) {
                    busy = false
                    if (result.capability != null && !installation.isLocallyCurrent(result.capability)) {
                        shownPage = null; output.text = "Installation changed; reopen explicitly."
                    } else { shownPage = result.page; output.text = result.text }
                }
            }
        }
    }
    override fun onStart() { super.onStart(); visible = true; busy = false }
    override fun onStop() {
        visible = false; request++; pendingSubmission?.cancel(); installation.cancel(); code.text.clear(); shownPage = null
        output.text = "Closed. Reopen explicitly."
        super.onStop()
    }
    override fun onDestroy() { worker.shutdownNow(); super.onDestroy() }
}
