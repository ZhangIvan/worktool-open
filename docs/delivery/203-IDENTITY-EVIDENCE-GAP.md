# 203 identity evidence: admission and implementation boundary

Baseline: 8f1c5345956d2d4674daf3abfd93f173fab1e433. Offline assessment, 2026-11-18.

## What is implemented and what is not
Production assembly requires ACCOUNT_AND_CONVERSATION and refuses without it.
The added assembly regression tests demonstrate that configured account IDs,
stable-looking conversation IDs, prior window tokens, and matching display titles
cannot satisfy that requirement. No production identity provider was added:
there is no verified observable identity contract to implement yet. No switch,
profile, production session wiring, APK, main branch, or device was changed.

## Evidence checked
SendTargetEvidence collects package/window/title/structural anchors only.
SendScope account and targetId are administrative inputs, not observations.
The existing EVIDENCE-GAP-INDEX (2026-11-16-trust-calibration-review) references
nine W6/W7 XML files whose hashes were independently rechecked. Standard
accessibility node properties do not establish stable account/conversation
semantics. This does not prove the platform can never expose such evidence.
The original APK parity review's CorpId/UserName parameters are configuration,
not proof of the active logged-in account or active conversation. Its static
text parser is still uncalibrated-production-disabled.

Source for the next finding: `docs/calib/chat-evidence-5_0_13-84802.json`,
`profile.failureIndicator`, `confidence.outgoingMarker` and `_provenance.residualGaps`;
see also `AccessibilityTrustedTextUi.kt` RENDERED admission contract.
The current chat calibration additionally lacks a verified failureIndicator;
its direction geometry lacks a valid incoming-bubble counterexample. Therefore
resolving identity alone cannot make LOCAL_SENT reachable honestly. Historical
success/failure status-slot similarity must not be relabeled as send success.

## Required evidence chain before a production implementation
1. Independently establish the semantics of an actually observable account key
   (including enterprise scope) and conversation key on the exact app version.
   Show distinct keys for same-display-name accounts and conversations. Do not
   derive these keys from title, node address, window ID, or administrative config.
2. Bind both observations to the current candidate app's accessibility channel,
   active application window, observation generation and authorized target.
   A historical dump or another tool's observation is not the live producer.
3. Define invalidation on account/enterprise/chat changes, window ID reuse,
   service replacement, permission revocation and missed observation continuity.
   A timestamp alone cannot establish freshness; copied or replayed evidence
   must not survive a generation change.
4. Check observed identity against administrative expectation before acquiring
   durable send authority, again before input and send, and during post-checks.
   Missing evidence means no action before claim; uncertainty after claim means
   UNKNOWN, never automatic resend. Never downgrade to title-only observation.
5. Preserve the documented cross-process check/action race and E-1 limitations;
   a new interface cannot make platform actions atomic or prove recipient delivery.

No proposed generic provider callback is treated as a trust boundary. A provider
returning configured values would merely rename the existing gap. A production
API/schema should be selected only after the verified producer contract exists.

## Next on-site evidence prerequisites (not authorization)
A separately approved read-only diagnostic scope must identify exact candidate
hash, exact device/app version, allowed current pages/fields, maximum operations,
PII handling and stop conditions. Existing one-shot structural diagnostic quota
was consumed with APPLICATION_WINDOW_AMBIGUOUS and does not authorize another
attempt. Do not install, navigate to profile/member/history pages, change account,
pair/bind, enable capture/203, or retry via another tool under this offline task.
If permitted observable fields cannot distinguish identities, report unsupported
rather than widening access or weakening the contract.

Future negative matrix: same-title other account/group, enterprise switch,
window-token reuse, forged administrative ID, stale/replayed evidence, switch
between observation and action, permission revocation and service reconnection.
These future cases are requirements, not a claim they were physically tested.
The current tests cover the assembly refusal and zero-action boundary only.
