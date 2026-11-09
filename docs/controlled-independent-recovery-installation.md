# Controlled independent recovery installation candidate

Default OFF. No device, real credential, Android Keystore, service request, session runtime,
legacy store, history migration, push or deployment was used to build or validate this candidate.
Android adapters and Activity are compile-only, not installed-device acceptance.

## Delivered source path

Main recovery entry -> RecoveryHistoryActivity -> ControlledRecoveryActivity now has real
explicit pair/renew/retire buttons. Its factory defaults to false and the Activity supplies no
true flag; no intent, preference, hidden UI toggle or lab fixture enables production access.
The buttons invoke ControlledRecoveryInstallation on a worker. A per-action one-shot Submission
survives queueing; leaving/cancelling permanently cancels that ticket. A cancelled old task cannot
be revived by a later submit. Completion callbacks are also fenced by Activity request serial.

Enabled source (not executed here) accepts a user-entered exact HTTPS origin and one-time pairing
code. It generates its own random device ID, AES wrapping-key reference and seed-backed Ed25519
identity, plus an ephemeral X25519 public key. No legacy ID, external private key, legacy token,
SharedPreferences seed, v1 manifest or SessionRuntime is consulted. Renewal has no caller-provided
origin/token/signing-key parameter: it resolves only the independent READY record and verifies
seed-derived public key against that record's pairedSigningPublicKeyHex.

The internal injectable transport/storage ports run the same submit/reserve/install/readback
coordinator with synthetic inputs in host tests. This does NOT establish real HTTPS, Android
SQLite/Keystore, fsync, process-death, lifecycle rendering or corruption-handler behavior.

## Storage/authentication contract

There is ONE v2 domain, worktool_recovery_installation_v2.db, with its own presence reservation.
The exclusive presence file is fsynced before a key alias can be allocated. Its random domain ID
selects a new worktool.recovery.v2.<id> AES alias, never wt_protocol_credential_key. Alias collision
throws; no existing alias is adopted. Manifest/path properties are lazy, so the disabled constructor
does not even resolve database paths. Normal reads never create or replace keys.

A protected record binds domain ID, revision, canonical origin, seed, derived public identity,
phase, operation ID and installation record. AES AAD binds domain and revision. The installation
record binds key reference, generation, authenticated owner and exact immutable partitions.
Every read validates seed/public/paired-key/reference consistency. The same existing AES reference
protects that domain's new partitions. A missing key, partial manifest, unsupported sidecar, corrupt
body or missing presence is refusal, not empty installation or repair.

NEW -> PENDING is a durable SQLite CAS, with exact readback, before any network submission.
SQLite transaction exclusion, not a Kotlin monitor, arbitrates competing processes. The PENDING
operation is single-use. Network ambiguity, malformed response, ordinary session 201, cancellation
or failed local installation keeps the domain held. No automatic retry, grant replay, re-pair,
new-alias loop, import, repair or reset exists. Any first-creation failure leaves the single domain
held; orphan keys/partitions are retained and never automatically scanned/reused/deleted.

PENDING -> READY stores the new installation generation atomically with its seed/reference and
clears the operation. Publication requires successful commit and exact readback. The existing
installation coordinator validates same origin/realm/device/pair and contiguous authenticated token
versions for renewal. A new pair is allowed only when the v2 domain is entirely absent. Renewals
are bounded by the existing 4096-partition limit; a failed attempt cannot generate unlimited orphans.

A complete READY record after restart may supply strictly read current credentials, but does not
automatically activate a historical capability. Only a NEW explicitly submitted authenticated
renewal may establish a capability. A current instance that observes unknown commit/read failure
holds even if later reads succeed. If a commit actually reached READY before its acknowledgement
was lost, a restarted process may validate that complete record and explicitly request a new renewal;
this is not replay of the ambiguous operation. Persisted PENDING/partial state remains held.

Retirement is explicit durable RETIRED state, not physical key destruction or server token/pairing revocation. It retains encrypted
credentials, key and history files; no retention period is chosen. Pending unknown operations cannot
be retired to erase the uncertainty. No deletion, reset or fresh replacement domain is exposed.

## History and cancellation boundaries

Installed capabilities use their issuing coordinator for currentness and their authenticated
key reference for existing-file reads. The reader no longer assumes v1's fixed manifest/key.
The controlled page provides bounded first/next/next-partition reads from that capability, on a
worker, with an explicit partition count and continuation. It does not write historical commands.
Its normal first installation therefore has a newly created empty partition; it cannot recover
legacy messages or supply an unimplemented reliable writer.

Disk currentness is checked by the worker before delivery. UI delivery also checks Activity ticket
and non-blocking local capability revocation; known local renewal, retirement, cancellation and
observed external generation changes reject queued rows. No disk/key access is added to the UI
thread. There is no cross-process real-time invalidation notification: a different process's update
not yet observed by a worker is not guaranteed to erase already displayed rows instantaneously.
This platform/UI boundary is not accepted by host tests and production remains OFF.

Cancellation never claims to recall a transmitted request or undo a local commit already underway.
A cancellation after transmission suppresses publication and keeps uncertainty explicit. The page
clears pairing input and displayed content on stop; exception bodies, token and seed are not rendered.

## Known service limitation: renewal is NOT delivered end-to-end

The existing server may answer explicit renegotiation with an ordinary session 201 while its Hub
already has credentials. That response lacks authenticated rotation/continuity; the existing strict
client rejects it and this entry holds. It does not clear server state, downgrade proof checks or
fall back to pairing. Existing proof/replay/service behavior needs separately authorized resolution;
this change does not alter server handlers or renewal wire semantics. Synthetic renewal success
establishes only local ownership/continuity orchestration, not real service compatibility.

## Validation evidence

Results are outside the worktree in controlled-recovery-install-results-20261108. Round1 executed
44 tests (21 new, 20 existing installer, 3 signing-binding), both app Kotlin variants and both lint
variants successfully. Its entire tracked/non-ignored source, HEAD and raw index were unchanged.
Independent review then found and fixed queued-cancel resurrection, held accessor publication and
eager database-path resolution. Round2 reruns on the committed repair candidate with six additional
negative tests (27 new), all green; its unchanged source hash is f315e6a7820290a516f85954788a43941947bcda7ec85a92b747485388d8ba65.
The existing 14 controller + 4 entry tests also passed in supplemental-ui at the same freeze.
Those six negative tests were not run against the original first-round implementation, so are NOT
claimed as previously executed red controls.

Independent review then identified cancellation during partition preparation still reaching the
credential CAS. A separate worktree at commit 5b4a8eb, with production source unchanged and only a
new prepare-hook test, actually failed: expected PENDING but was READY (1 test, 1 failure, 0 errors).
Evidence: prepare-cancel-red/ and prepare-cancel-red-test.patch; its source freeze stayed identical.
The final repair checks the action ticket/cancellation again at the credential commit boundary,
without claiming rollback once CAS has started. The same test now belongs to the final 28-test
controlled suite. See round3/summary.json and gradle.log for final execution status, not a promise.

No actual Android key creation or persistent-access grant has been executed. Enabling this source
requires explicit access authorization plus isolated Android/TLS/crash and UI acceptance. No claim
of production 203 completion, legacy recovery, reliable writer admission or recipient delivery.
