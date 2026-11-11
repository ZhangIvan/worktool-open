package cn.worktool.open.app.lab

/** Lab-private ownership metadata only, never a page reader or window-selection policy. */
internal data class OwnershipWindowFacts(val id: Int, val application: Boolean, val active: Boolean, val focused: Boolean, val layer: Int = 0, val bounds: List<Int> = emptyList())
internal data class OwnershipRootFacts(val windowId: Int, val packageName: String?)
internal interface OwnershipWindow {
    fun facts(): OwnershipWindowFacts
    fun currentFacts(): OwnershipWindowFacts?
    fun rootFacts(): OwnershipRootFacts?
}
internal enum class OwnershipState { VERIFIED, NOT_APPLICATION, METADATA_UNAVAILABLE, DUPLICATE_ID, UNKNOWN_ID,
    ROOT_LIMIT, ROOT_MISSING, ROOT_READ_FAILED, ROOT_ID_MISMATCH, WINDOW_CHANGED, PACKAGE_MISSING, PACKAGE_INVALID }
internal enum class OwnershipClass { TARGET, THIS_LAB, SYSTEM_UI, OTHER, UNKNOWN }
internal data class OwnershipRow(val ordinal: Int, val application: Boolean?, val active: Boolean?, val focused: Boolean?,
    val matchesActiveRoot: Boolean?, val state: OwnershipState, val owner: OwnershipClass = OwnershipClass.UNKNOWN,
    val privatePackageName: String? = null, val layer: Int? = null, val bounds: List<Int>? = null)
internal data class OwnershipReport(val total: Int, val sampled: Int, val enumerationComplete: Boolean,
    val ownersComplete: Boolean, val rows: List<OwnershipRow>)

internal object LabWindowOwnership {
    const val WINDOW_LIMIT = 32
    const val ROOT_LIMIT = 8
    private val packagePattern = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*")
    fun inspect(windows: List<OwnershipWindow>, activeRootId: Int?, budget: () -> Unit): OwnershipReport {
        // No window ID is serialized. Duplicate/unknown IDs cannot establish ownership.
        val sampled = windows.take(WINDOW_LIMIT)
        val before = sampled.map { window ->
            budget()
            val facts = try { window.facts() } catch (_: Exception) { null }
            budget(); facts
        }
        val duplicateIds = before.filterNotNull().groupingBy { it.id }.eachCount().filterValues { it > 1 }.keys
        var rootReads = 0
        val rows = sampled.mapIndexed { index, window ->
            budget()
            val f = before[index]
            fun row(state: OwnershipState, owner: OwnershipClass = OwnershipClass.UNKNOWN, pkg: String? = null) =
                OwnershipRow(index, f?.application, f?.active, f?.focused,
                    f?.let { activeRootId != null && activeRootId >= 0 && it.id == activeRootId }, state, owner, pkg, f?.layer, f?.bounds)
            when {
                f == null -> row(OwnershipState.METADATA_UNAVAILABLE)
                !f.application -> row(OwnershipState.NOT_APPLICATION)
                f.id < 0 -> row(OwnershipState.UNKNOWN_ID)
                f.id in duplicateIds -> row(OwnershipState.DUPLICATE_ID)
                rootReads >= ROOT_LIMIT -> row(OwnershipState.ROOT_LIMIT)
                else -> {
                    rootReads++
                    val read = runCatching { window.rootFacts() }
                    budget() // budget/authorization failure must not be swallowed as missing metadata
                    val after = try { window.currentFacts() } catch (_: Exception) { null }
                    budget()
                    val root = read.getOrNull()
                    when {
                        after != f -> row(OwnershipState.WINDOW_CHANGED)
                        read.isFailure -> row(OwnershipState.ROOT_READ_FAILED)
                        root == null -> row(OwnershipState.ROOT_MISSING)
                        root.windowId != f.id -> row(OwnershipState.ROOT_ID_MISMATCH)
                        root.packageName == null -> row(OwnershipState.PACKAGE_MISSING)
                        root.packageName.length > 255 || !packagePattern.matches(root.packageName) -> row(OwnershipState.PACKAGE_INVALID)
                        else -> row(OwnershipState.VERIFIED, when(root.packageName) {
                            "com.tencent.wework" -> OwnershipClass.TARGET
                            "cn.worktool.open.lab" -> OwnershipClass.THIS_LAB
                            "com.android.systemui" -> OwnershipClass.SYSTEM_UI
                            else -> OwnershipClass.OTHER
                        }, root.packageName)
                    }
                }
            }
        }
        budget()
        val complete = sampled.size == windows.size && before.all { it != null }
        return OwnershipReport(windows.size, sampled.size, complete,
            complete && rows.all { it.state == OwnershipState.VERIFIED || it.state == OwnershipState.NOT_APPLICATION }, rows)
    }
}
