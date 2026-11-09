package cn.worktool.open.app

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

/** Default-closed real entry. The lab subclass supplies only an explicit in-memory fixture. */
open class RecoveryHistoryActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var controller: RecoveryHistoryController
    private lateinit var output: TextView
    private lateinit var actions: List<Button>
    internal open fun source(): RecoveryHistorySource? = RecoveryReadOnlyRuntimeHolder.get(this).source()
    protected open fun heading() = "203 read-only recovery: production installation is not connected"
    protected open fun isSynthetic() = false
    protected open fun addControls(layout: LinearLayout) {}
    internal fun activateFixture() { controller.enter(true, source()) }
    private val poll = object : Runnable {
        override fun run() { controller.checkCurrent(); handler.postDelayed(this, 1000) }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }
        layout.addView(TextView(this).apply { text = heading() })
        layout.addView(TextView(this).apply {
            text = "Read-only. STARTED/UNKNOWN are uncertain. Receipt accepted is not recipient delivery. Missing records do not prove non-execution. No resend, DONE, delete or migration."
        })
        output = TextView(this).apply { setTextIsSelectable(true) }
        controller = RecoveryHistoryController(
            work = { task -> executor.execute { task() } },
            deliver = { task -> handler.post { task() } },
            render = ::render,
        )
        actions = listOf(
            button(layout, "Refresh") { controller.refresh() },
            button(layout, "Next page") { controller.next() },
            button(layout, "Previous partition") { controller.partition(-1) },
            button(layout, "Next partition") { controller.partition(1) },
        )
        if (!isSynthetic()) button(layout, "Independent installation (experimental, disabled)") {
            startActivity(android.content.Intent(this, ControlledRecoveryActivity::class.java))
        }
        addControls(layout)
        button(layout, "Close") { controller.leave(); finish() }
        layout.addView(output)
        setContentView(ScrollView(this).apply { addView(layout) })
    }
    protected fun button(layout: LinearLayout, label: String, click: () -> Unit): Button =
        Button(this).apply { text = label; setOnClickListener { click() }; layout.addView(this) }
    override fun onStart() {
        super.onStart()
        val installed = source()
        controller.enter(installed != null && !isSynthetic(), if (isSynthetic()) null else installed)
        handler.post(poll)
    }
    override fun onStop() {
        controller.leave()
        RecoveryReadOnlyRuntimeHolder.get(this).cancelPending()
        handler.removeCallbacksAndMessages(null)
        output.text = "Closed. Reopen explicitly."
        super.onStop()
    }
    override fun onDestroy() { executor.shutdownNow(); super.onDestroy() }
    private fun render(state: RecoveryHistoryController.State) {
        actions.forEach { it.isEnabled = state is RecoveryHistoryController.State.Ready }
        actions[0].isEnabled = canRefreshRecovery(state)
        output.text = when (state) {
            is RecoveryHistoryController.State.Unavailable -> state.reason
            RecoveryHistoryController.State.Loading -> "Reading trusted partition..."
            is RecoveryHistoryController.State.Ready -> {
                val p = state.page
                actions[1].isEnabled = p.next != null
                actions[2].isEnabled = p.partition > 0
                actions[3].isEnabled = p.partition + 1 < p.partitionCount
                buildString {
                    append("Partition ${p.partition + 1}/${p.partitionCount}; 203 count in this partition: ${p.matchingCount}\n")
                    append(if (p.next != null) "More rows available.\n" else "End of this partition.\n")
                    p.entries.forEach {
                        append("${it.commandId}: ${it.storedState}; ")
                        append(if (it.resultReceiptAccepted) "receipt accepted, delivery unverified" else "receipt unconfirmed")
                        append("; original time: ${it.originalTimestamp ?: "unavailable"}\n")
                    }
                }
            }
        }
    }
}
