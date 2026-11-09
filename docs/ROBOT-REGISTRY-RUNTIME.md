# Complete-server robot registry activation

The ordinary server now supports `-enable-robot-registry` or
`WT_ENABLE_ROBOT_REGISTRY=true`. The default remains OFF. Flags override a valid
environment boolean; invalid environment values fail configuration. V1 compatibility
and the isolated D2 acceptance profile cannot be combined with this option.

This is the existing Admin stable identity and immutable command/event ownership
implementation, wired into the complete server, not the separate registry-only
controlled profile. Registry/ownership initialization runs after SQLite open and
before session scrubbing, inflight recovery, credential issuance, listeners and
workers. Initialization failure closes the database and never reports readiness.

## Compatibility and rollout conditions

Use a consistent backup and inspect a copy before changing the test service. The
test service must be the only database writer. Do not enable on an unexamined live
database. This change does not install anything or authorize robot registration.

Activation rejects:

- incompatible existing candidate schemas;
- unfinished commands without captured ownership, including execution_unknown;
- unresolved callbacks without immutable command/event ownership;
- existing device bindings whose robot was not explicitly registered.

No command, callback, device identity, pairing, token, or robot is adopted or
rewritten. Legacy terminal history remains stored without invented owner snapshots;
robot-scoped historical queries/replays cannot claim that history. Existing
unregistered business token/callback IDs are not automatically converted to robots:
explicit registration rejects such occupied IDs. They need a separately reviewed
migration plan or a clearly new identity, never silent reuse.

Failed initialization can leave additive empty candidate tables, because existing
schema initializers use separate transactions; no activation marker is committed.
Ordinary SQLite open may perform its existing migrations before the preflight.
Inspect the backup copy, not a production database, for a write-free assessment.

Successful activation records `immutable_robot_runtime`. This binary refuses to
restart that database with registry OFF. Keep the flag on for subsequent token
issuance and normal starts. Older binaries do not understand this marker: do not
run them against the activated database. Rollback requires stopping the writer and
restoring both the pre-activation database backup and its matching binary/config;
preserve post-activation evidence separately and never replay tasks blindly.

## Acceptance

Offline tests exercise actual loopback server startup, authenticated Admin robot
registration, binding, device projection and token issuance; default-OFF API
rejection, refusal before inflight recovery, and downgrade refusal. Store tests
cover incompatible schemas, callbacks, legacy bindings and terminal-history
non-adoption. These synthetic local checks are not phone/business acceptance.

Real acceptance still requires a deliberately selected zcode robot ID, a reviewed
database compatibility result, a backed-up test-service update, and the existing
Lab device. Verify Admin registration → binding → device state → a permitted
OpenAPI operation → same commandId and immutable callback owner. Preserve the
current 502/503 order, keep 203 closed, and do not pair again to repair binding.
