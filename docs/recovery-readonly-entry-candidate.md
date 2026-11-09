# Read-only recovery entry candidate: PARTIAL, default OFF

Baseline: 47ac716b541636101831e37d75969002741e40c0. No production device, server, credential, journal, deployment or push was used.

## Implemented and callable source

- RecoveryHistoryController uses a read-only presentation port with the existing Android reader Entry type. It fences queued work and queued success/failure by view request serial and source currentness. Leave, replacement source, refresh, invalidation and Activity recreation cannot publish old rows. No send, ACK, completion, deletion or migration operation exists on the port.
- InstalledRecoveryHistorySource accepts only RecoveryInstallationCoordinator.Installed and the issuing coordinator. It invokes AndroidRecoveryHistoryReader.openCandidate and bounded keyset page, retaining opaque cursors and explicit partition index/count. No paths, owner strings or legacy journal are accepted.
- RecoveryReadOnlyRuntime is a separate non-executing runtime. Its pair/renew methods actually compose AndroidRecoveryInstallation.openCandidate, beginPairing/beginRenewal, RecoveryPairingClient, install and the installed-source adapter. The installer checks existing key/storage before the network request. No credentials are saved to the legacy store, no WS/session is started, and failures do not fall back. Cancellation/supersession fences installation after a delayed network result. Production holder has no enable switch and constructs it with enabled=false.
- RecoveryHistoryActivity reads that holder's capability, rather than reconstructing identity. Main settings has a clearly labeled not-enabled entry; absent capability displays an explicit refusal, not an empty list. This default-off notice is NOT a delivered history-recovery feature.
- LabPairingActivity has a separate internal LabRecoveryHistoryActivity button. Opening does not enable it; an explicit synthetic-only button supplies an in-memory read-only source, with 2 partitions of 126 rows each and an UNKNOWN row beyond the old 100-row boundary. This tests the actual controller/presentation code, NOT authentication, installation or Android SQLite. It does not generate a key or read/write application history.
- SessionRuntime start/stop/901/902 and product pairing initiation revoke any recovery holder capability. Server changes/unpair already invoke runtime.stop. Activity stop invalidates pending view results and cancels a pending installation. Reopening never automatically opts into the Lab fixture.

## Hard gaps: do not enable or call this 203 completion

1. No approved controlled request-submission UI/harness currently calls pair/renew on an enabled RecoveryReadOnlyRuntime. Those methods compile but have not been executed. Production holder is intentionally disabled. The Lab fixture does not impersonate an authenticated grant or installed capability.
2. credential-key-v1 maps to AndroidKeyStore alias wt_protocol_credential_key. Recovery installation only reads an existing key. Its current creation path is legacy AndroidKeystoreCredentialStore.key(), invoked by legacy save/load; invoking that to bootstrap recovery would bypass the required single installation lifecycle. A clean device therefore fails before network. There is no approved new-key provisioning/reconciliation/retirement flow in this candidate.
3. The signing identity supplied by the controlled caller must already be authorized and stable. SigningSeedStore.loadSeedHex may create a wrapping key and is not a safe read-only bootstrap. The existing Ed25519 JCA resolve path generates a new key even with a saved fallback seed, including in SessionRuntime. A separate identity-continuity repair/diagnostic is required; do not silently reuse that caller for recovery renewal.
4. No reliable 203 writer/admission, calibration or robot evidence is provisioned here. New real pairing would create an empty new bound partition; legacy history remains excluded. This does not turn legacy execution or send=true into durable ACK/DONE/delivery.
5. Android SQLite/Keystore/WAL, real TLS, corruption-handler dispatch, process death/crash, Activity rendering and installed-device acceptance all remain NOT_RUN. Host fixture tests and compilation do not substitute.

## Validation on frozen source

Round1 command: :app:testDebugUnitTest --tests *RecoveryHistoryControllerTest :app:compileDebugKotlin :app:compileLabDebugKotlin :app:lintDebug :app:lintLabDebug, offline, no daemon, 2 workers, fixed JDK17/SDK, -P automatic JDK detection/download disabled.

PASS: 12 tests, 0 failures/errors/skips; both Kotlin variants; both app lint tasks. Full Gradle exit 0. No APK assemble or device install was run. Before/after tracked and untracked source hashes, HEAD and index hashes are identical. Evidence directory: task/readonly-recovery-entry-results-20261108/round1 (before.json, after.json, plan.json, gradle.log, exit.txt, JUnit XML). Existing repository warnings were not treated as runtime acceptance.

Tests cover disabled/no-identity gates, 126th UNKNOWN reachability, partition navigation, duplicate-next suppression, stale success/error after refresh/source change, cancellation before read and after read, currentness loss, view reconstruction and redacted errors. Real installation orchestration is compile-only; its authenticated/CAS behavior still relies on previously reviewed components, not a new end-to-end pass.

## Next owners and minimum safe route

- Parent/independent reviewer: review this partial candidate and combine only after review; keep default OFF. Verify lifecycle callers and no synthetic source becomes an installation authority.
- Identity worker: reproduce JCA continuity with a pure synthetic known seed/sign/verify test, repair stable signing-key selection/persistence without reading real secrets, then review separately.
- Recovery installation worker: design approved clean-device key provisioning and controlled pair/renew request entry. It must not call legacy credential save/start, must explicitly reject missing/rotated keys and uncertain commits, and must require existing approved signing capability or a separately approved provision flow. Then wire that entry to the actual runtime pair/renew methods.
- Platform acceptance owner: separately authorized isolated Android tests for SQLite no-write/corruption/WAL/key lifecycle/crash and HTTPS, then review whether a narrow experimental gate may be enabled. Never enable production merely because these host tests pass.
