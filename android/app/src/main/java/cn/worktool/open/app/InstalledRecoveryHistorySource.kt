package cn.worktool.open.app

import android.content.Context
import cn.worktool.open.core.protocol.android.AndroidRecoveryHistoryReader
import cn.worktool.open.core.protocol.android.RecoveryInstallationCoordinator

/** Only an already committed capability, never preferences or a caller-supplied locator. */
internal class InstalledRecoveryHistorySource(
    private val context: Context,
    private val coordinator: RecoveryInstallationCoordinator,
    private val installed: RecoveryInstallationCoordinator.Installed,
) : RecoveryHistorySource {
    override val partitionCount get() = installed.partitionCount
    override fun isCurrent() = coordinator.isCurrent(installed)
    override fun read(partition: Int, cursor: Any?): RecoveryHistoryPage {
        check(isCurrent())
        require(cursor == null || cursor is AndroidRecoveryHistoryReader.Cursor)
        return AndroidRecoveryHistoryReader.openCandidate(context, installed, partition).use { reader ->
            val page = reader.page(cursor as AndroidRecoveryHistoryReader.Cursor?)
            check(reader.isCurrent() && isCurrent())
            RecoveryHistoryPage(page.partitionIndex, page.partitionCount, page.matchingCount, page.entries, page.next)
        }
    }
}
