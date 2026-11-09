package cn.worktool.open.app

import org.junit.Test

/** Passing means the UNSAFE counterexample was reproduced, never that sending is safe. */
class BestEffortRiskDiagnosticTest {
    @Test fun postCheckTargetSwitchStillMisdelivers() = BestEffortSessionTest().demonstrateMisdelivery(false)
    @Test fun unseenSameNameTargetOrAccountStillMisdelivers() = BestEffortSessionTest().demonstrateMisdelivery(true)
    @Test fun postCheckHumanDraftCanBeOverwritten() = BestEffortSessionTest().demonstrateDraftOverwrite()
}
