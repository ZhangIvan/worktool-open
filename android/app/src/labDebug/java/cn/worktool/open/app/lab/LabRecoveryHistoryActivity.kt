package cn.worktool.open.app.lab

import android.widget.LinearLayout
import cn.worktool.open.app.RecoveryHistoryActivity
import cn.worktool.open.app.RecoveryHistoryPage
import cn.worktool.open.app.RecoveryHistorySource
import cn.worktool.open.core.protocol.android.AndroidRecoveryHistoryReader.Entry

/** No DB, Keystore, server, runtime or device is accessed by this synthetic source. */
class LabRecoveryHistoryActivity : RecoveryHistoryActivity() {
    override fun isSynthetic() = true
    override fun heading() = "SYNTHETIC ONLY: 203 pagination/lifecycle fixture, NOT actual history or identity installation"
    override fun addControls(layout: LinearLayout) {
        button(layout, "Enable isolated synthetic fixture") { activateFixture() }
    }
    internal override fun source(): RecoveryHistorySource = object : RecoveryHistorySource {
        override val partitionCount = 2
        override fun isCurrent() = true
        override fun read(partition: Int, cursor: Any?): RecoveryHistoryPage {
            require(partition in 0..1)
            val offset = (cursor as? Int) ?: 0
            require(offset in 0..125)
            val end = minOf(offset + 25, 126)
            return RecoveryHistoryPage(partition, partitionCount, 126,
                (offset until end).map {
                    Entry("SYNTHETIC-$partition-$it", if (it == 125) "UNKNOWN" else "STARTED", null, false)
                }, if (end < 126) end else null)
        }
    }
}
