# Remainder candidate review and limits

The incoming c132463 candidate is not accepted as a fully closed system. Codex
independent review reproduced lifecycle, callback ownership/order and breaker
persistence defects. Repairs and exact evidence are recorded in the sibling
zcode-system-remainder-codex-review-20261110 directory.

## Android claims corrected

The catalog asset is consumed by the existing MainActivity preview UI. Its 52
entries do not prove that all commands can execute on a real device.
FeatureExecutorBinding's additional 206/501/502/509 mappings currently have test
consumers only. They are helper coverage, not new production execution routes.
No group creation, file upload or sending route is enabled by this repair.

The onStart credential and package-info reads run in a background loader. Results
are fenced by Activity generation and endpoint snapshot. onStop invalidates an
old result; explicit stop, change-server, unpair or revocation also suppresses
that Activity owner's autostart. A superseded callback cannot unlock or apply a
new owner's load. This does not establish Android cold-start/ANR acceptance:
onCreate routing still reads Keystore, and SessionRuntime.start retains main
thread work. These remain explicit gaps, not a completed ANR fix.

## Packaging and validation claims corrected

The ordinary management UI is served from the configured AdminUIDir filesystem
directory. It is not embedded in the server binary. The unchanged index.html must
be provided/reused with a verified hash; admin/README changed, UI source did not.
Only selected controlled pages are embedded.

The incoming Android XML contains 486 cases: 479 executed and 7 skipped. The Android
lane source matches the final Android source, so its debug test evidence is reusable
within that scope. It is not proof of the Lab build configuration or live behavior.
Incoming artifact byte hashes/signature passed independent verification, but final
Lab build provenance was incomplete; a new candidate needs its own command/log/hash.

HTTPStatus migration tests pass on both b847d1ec and c132463. The two reproduced
baseline store failures concern cron, not HTTPStatus; do not alter working migration
logic to satisfy the stale handoff wording. Normal tests passing do not invalidate
independent concurrency counterexamples.

## Deployment boundary

No remainder candidate is deployed or merged into the integration branch by this
review. The live test service and Lab remain b847d1ec. Exactly one new503 was sent:
1772e10a-4233-4f35-9c86-231477c11b86. Its guarded window observation failed (201010).
Failure-result durable confirmation and original callback passed, but no query body
was produced and full503 acceptance failed. Old tasks are not replayed/backfilled.
203 stays closed; robot binding stays unset; 502 same-name/cross-page/true-last-page
remain NOT_RUN. New real commands need a separately authorized attempt.
