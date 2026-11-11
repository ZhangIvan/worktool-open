package cn.worktool.open.app

/** Read-only route evidence, never credentials or an authority to create/replace an identity. */
internal object GuidePairingRoute {
    data class Snapshot(val paired: Boolean, val endpoint: String?, val revision: Long) {
        fun current(endpoint: String?, revision: Long) = this.endpoint == endpoint && this.revision == revision
    }
    fun read(endpoint: () -> String?, identity: () -> Pair<Boolean, Long>, revision: () -> Long): Snapshot {
        val address = endpoint()
        val (present, version) = identity() // Existing unreadable record must throw, never become false.
        check(address == endpoint() && version == revision()) { "Pairing changed during route check" }
        if (present) check(OnboardingForms.validateServerAddress(address.orEmpty()) is OnboardingForms.ServerAddress.Valid) {
            "Existing pairing endpoint unavailable; original identity retained"
        }
        return Snapshot(present, address, version)
    }
}
