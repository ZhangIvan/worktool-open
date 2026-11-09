# Synthetic Android execution result

`qualified-203-result-payload.json` was exported from the actual
`ReliableCommandSessionTest.real203ThroughDurableClaimProducesQualifiedLocalResultAndNeverReplays`
JUnit output. That test runs DeviceSessionLoop, ProtocolClient, CommandRunner and
SendTextExecutor with synthetic UI and journal collaborators. The IDs, room and
message are synthetic. It is not a real device observation or delivery receipt.
The exported pretty-print file's CRLF line endings are normalized to LF; JSON
fields and values are unchanged. This fixture is not signed wire bytes.

The Go regression decodes these bytes, drives the actual scheduler and SQLite,
then checks outbox, OpenAPI, admin detail and legacy callback projections. It
also exercises absence, invalid/ambiguous qualifiers and terminal replay. No
real server, account or device participates.
