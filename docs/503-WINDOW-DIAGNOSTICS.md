# 503 window rejection diagnostics

This candidate starts from the deployed b847d1ec baseline, independently of the
unmerged system-remainder candidate. No service, admin UI, credentials, pairing,
permissions, robot binding or command submission is changed.

## Evidence and repaired defects

The single live command 1772e10a-4233-4f35-9c86-231477c11b86 failed with 201010
before its first business step. Its failure result was durably acknowledged and
forwarded to the original callback. No profile body was produced. The available
post-command system snapshots are not the in-command App observation and cannot
identify which window predicate failed. They must not be used to infer a selector
or to permit inactive panels.

The concrete defects repaired here are lost rejection reasons, conflation of
execution invalidation with foreground failure, and repeated reads of the selected
window root within one check. The selected root is now captured once. This does
not make Android window/root acquisition atomic and does not prove that repeated
root reads caused the live failure.

## Contract

The existing guard still requires exactly one active-or-focused candidate, that
candidate both active and focused, an application window, target package matches,
a nonnegative active window ID, and matching selected/root IDs. There is no
fallback, polling, new action, permission change or relaxed acceptance criterion.
The existing 503 single-Back and at-least-800ms navigation interval remain.

The adapter and guard emit only a fixed QueryWindowRejection enum, encoded as
`query_window_v1:<ENUM>` within the existing static failure reason. No package
strings, IDs, page text, coordinates, exception bodies or credentials are emitted.
The guard retains its first rejection for that execution. A closed or rejected
execution cannot resample to clear the failure; another execution has its own guard.

The producer-to-consumer route is AccessibilityUiDriver -> QueryWindowGuard ->
CommandRunner ExecutionReport.errorReason -> DeviceSessionLoop failed result ->
existing durable503 result journal/ACK -> service command result and callback.
No new API field or server deployment is needed. Unit tests exercise this route
with synthetic observations; they do not constitute Android or network acceptance.

## Acceptance limits

Only offline targeted regression, source audit and Lab build are authorized in
this change. No installation or new503 is performed; old tasks are neither resent
nor backfilled. Runtime reasons for the historical failed command remain UNKNOWN.
Future live diagnosis needs an authorized installation and a separately authorized
single command, with the same commandId tracked through App, server, admin and
callback. A diagnosed refusal is not successful profile retrieval.

203 stays disabled, robot binding stays unset; 502 same-name, cross-page and true
last-page coverage remains NOT_RUN. The independent remainder branch is not merged.
