package cn.worktool.open.feature.executor.runtime

/** Metadata only. Ownership describes the active root, never every window with the same type. */
enum class ActiveWindowOwner { TARGET, OTHER, MISSING, UNKNOWN }
data class WindowInventoryEntry(val application: Boolean, val active: Boolean, val focused: Boolean, val matchesActiveRoot: Boolean)
class QueryWindowInventory private constructor(private val value: String) {
    fun diagnostic(): String = value
    companion object {
        const val LIMIT = 32
        fun summarize(total: Int, entries: List<WindowInventoryEntry>, owner: ActiveWindowOwner, triggerApplications: Int? = null): QueryWindowInventory {
            require(triggerApplications == null || triggerApplications >= 0)
            require(total >= 0 && entries.size <= LIMIT && entries.size <= total)
            val sampled = entries.size
            val complete = sampled == total
            return QueryWindowInventory("window_inventory_v1:phase=POST_REJECTION;triggerApplications=${triggerApplications?.coerceAtMost(1000) ?: "UNKNOWN"};triggerCapped=${triggerApplications != null && triggerApplications>1000};total=${total.coerceAtMost(1000)};totalCapped=${total>1000};sampled=$sampled;complete=$complete;application=${entries.count{it.application}};active=${entries.count{it.active}};focused=${entries.count{it.focused}};foreground=${entries.count{it.active||it.focused}};activeRootMatches=${entries.count{it.matchesActiveRoot}};activeOwner=${owner.name};otherOwners=UNKNOWN")
        }
    }
}
