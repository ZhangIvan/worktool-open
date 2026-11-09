# Recovery entry audit repairs (PARTIAL / default OFF)

Parent commit: 8519d5d2255f4a034ee1e7379e2bb636b6607d0a, preserved without amend. Independent review: readonly-recovery-entry-audit-20261108/report.md, SHA256 4a59ad24141baeb7590dbe6c222734ef5a8c7b843f05aefd5e9181f776771712 (verified).

## Two bounded fixes

1. The real RecoveryReadOnlyRuntime now calls prepareRecoveryEntry around BOTH factory construction and beginPairing/beginRenewal. Either failure invokes runtime invalidation and returns null, which the runtime maps to UNAVAILABLE before constructing a network client or invoking its request. Pending state, installed capability and old callback serial are invalidated. No raw exception is exposed. This is the actual runtime helper, not a disconnected test model.
2. Read failures that still have a current source carry retryAllowed=true. Activity uses the tested canRefreshRecovery mapping to enable only Refresh on such an unavailable state; navigation stays disabled. Explicit refresh rechecks currentness before any read and retains the selected partition, even though the failed page/cursor is discarded. Disabled, identity-lost and loading states cannot enable Refresh. No automatic retry, capability resurrection or page reopening is introduced.

## Preserved red and new green evidence

Before fixing, extracted the old factory-outside-catch behavior and old Activity mapping into the actual shared helpers without repairing those behaviors. round2-red executed 18 focused tests: 3 expected failures (construction exception escaped; retryable unavailable mapped to disabled Refresh; controller in-screen retry assertion failed), 15 pass. Exact pre-fix modified source files are archived under round2-red/source. The third red test fails at its Refresh assertion before its later same-partition assertion; do not claim the red run separately proved partition loss.

After the minimal repair, round3-green executes the same 18 tests: Boundary 4 + Controller 14, zero failures/errors/skips. Debug/Lab Kotlin compilation and both app lint tasks pass, full Gradle exit 0. Builds use offline/no-daemon/two workers/fixed JDK17 and Android SDK, with -P JDK auto-detection/download disabled. Both rounds have complete before/after source hashes plus HEAD/index hashes and exact command plan; each before/after is identical. Original round1 and its 12 tests remain untouched. Raw logs, JUnit XML, old sources, lint reports and repair-test-counts.json remain alongside this report.

Fault testing uses only a throwing in-memory factory/begin function and synthetic read source. It does not construct a real Android Context, open a DB, invoke Keystore or make a network call. Null-to-UNAVAILABLE and the placement before network are source/compile-verified runtime wiring; this is not end-to-end Android installation acceptance. The UI mapping is exercised as a pure helper used by Activity, not rendered-device UI testing.

## Remaining enablement gates and unchanged scope

Default production gate remains false. No fresh-key provisioning or controlled enabled pair/renew submission entry exists. No real grant, credentials or history was fabricated. No reliable sending/calibration is enabled, and 203 is not delivered by these repairs.

Main-thread currentness I/O from runtime.source(), controller request/delivery and periodic polling remains a mandatory gate BEFORE enabling a real capability. Move or tightly bound storage work away from rendering while preserving the delivery/currentness fence; no ANR or platform performance acceptance was tested here. Do not treat the current synthetic fast path as proof.

Cancellation suppresses a late local installation callback; it cannot roll back an already-issued server operation. Viewing is read-only; an eventually enabled pairing installation intentionally writes a NEW partition and installation metadata. No legacy journal adoption, send, ACK, DONE, deletion or migration was added.

Real Android SQLite/WAL/corruption/Keystore/TLS/device lifecycle/process death/rendered UI and live installation remain NOT_RUN. No production, main checkout, device, history, deployment, push, JCS/canonicalizer/interop/race, registry or links were touched. Signing-identity candidate changes are in another worktree; combination must preserve both candidates' SessionRuntime/Pairing/Lab safeguards. This repair does not change those three files.
