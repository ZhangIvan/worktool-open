# Ordinary D2 runtime candidate

## Explicit activation and data protection

`-enable-query-retention` assembles the existing D2 mechanism into the ordinary
server. Default remains OFF. First activation persists the initial cohort boundary
and a random 32-byte HMAC digest key in `d2_runtime_v1` inside the protected SQLite
database. Restart reuses both values; missing/invalid metadata or an incompatible
candidate schema fails startup instead of replacing a key or adopting old history.
The key is never printed. Protect database files, WAL, backups and crash artifacts
with the existing service-account permissions; do not export the key table or
private query bodies. This does not introduce encryption at rest.

Activation enables the existing DB enrollment, API result admission, gateway owner
checks, scheduler terminal processing, outbox sender, Admin policy/results and a
normal expiry sweeper. It does not enable synthetic reliable ingest, create fixture
identities/tokens, restrict the normal HTTP routes to the synthetic Admin listener,
or change existing A/B policy. Default B is retained, along with the current
callback enabled flag. Closing delivery suppresses pending work permanently;
reopening does not replay it. Inflight callback state after restart is recorded as
delivery_unknown and is never automatically resent.

The new runtime must stay enabled on this database. To stop callbacks use the
existing policy switch, not removal of the runtime flag. Older binaries do not
understand this metadata: binary rollback requires restoring the consistent
pre-activation database/config backup as well. Preserve later evidence separately;
never blindly replay commands. Initialization can leave additive schema/metadata
if a later initialization stage fails, but no worker/listener starts after failure.

## Narrow 503 global receiver exception

Only `-query-503-global-device=lab-5e2abbae427894be`, together with runtime activation
and the existing explicit `-callback-url`/secret, permits new 503 commands for that
device to use the trusted global receiver. It cannot name a different device.
No new URL or receiver is automatically installed. The existing URL safety/client
and HMAC signing behavior still apply.

The command INSERT transaction freezes a per-command receiver grant. A command
created before this opt-in never gains a grant later. Permission acquisition checks
the frozen and current pairing owner, enabled policy, confirmed/unexpired body,
target, type and unchanged configured receiver within the existing transaction.
An empty robotId has no general fallback. Other devices and other query types do
not acquire this exception. A robot's explicit callback retains priority when
present; 505's previous nonempty-robot fallback is unchanged. This exception does
not create a business robot binding.

## Missing trusted device owner: deployment blocked pending separate approval

The supplied current-server preflight reports no `pairing_owner_*` tables. Legacy
registration and successful signed renewal are not equivalent to a D2 provenance
owner. This candidate does not create that authority, install synthetic ownership,
backfill a pairing, or adopt old sessions/commands. New 503 admission for a device
without a trusted owner fails atomically; that is expected until the separate
provenance migration is approved and independently verified.

Proposed, NOT IMPLEMENTED / NOT AUTHORIZED migration:

1. User explicitly authorizes adding forward-only D2 provenance metadata for the
   single Lab identity. This is distinct from earlier restoration of the App's
   public-key binding metadata and is not re-pairing.
2. Confirm a fresh authenticated hello from that exact device using the existing
   registration and credentials. Record only redacted hashes/versions and the
   matching registration/session evidence. Require no unresolved commands or
   callback sends. Stop the isolated test-service writer and take a consistent
   database plus binary/config backup; retain the original files unchanged.
3. A separately reviewed operator-only migration must compare-and-swap the exact
   device ID, Ed25519 key, X25519 key, token hash/version and paired_at values against
   the verified snapshot. Any mismatch stops without mutation. It may create the
   provenance authority and one forward owner row; it must not change devices
   credential fields, robot binding, accounts, pairing timestamp or old session
   owner links. It must not invoke the existing pairing installer to manufacture a
   historical pair or enroll any old command.
4. Restart the same identity and require a newly created authenticated session to
   attach to that owner; historical sessions remain legacy. Only subsequently
   inserted commands may enter the persistent new D2 cohort. Before issuing one
   503, verify both device and backend online and snapshot the command count.
5. If any check fails, stop before sending. Roll back with the matched stopped
   service/database backup, preserving new evidence separately. Restoring old
   snapshot state after new command acceptance needs manual reconciliation, not
   automatic resend. Do not re-pair, change credentials, or touch the other WorkTool.

## Evidence boundary

Local tests use real loopback HTTP, actual Admin command submission and SQLite
enrollment. The delivery tests use local fixture pair identities and exercise
trusted-owner, explicit device scope, no late opt-in, URL change, disable/reopen,
restart uncertainty, and default B without sending to a real device or receiver.
These are offline integration checks, not 503 business acceptance. Real 503,
ordinary-device provenance migration, deployment and visual acceptance remain
NOT_RUN; 203 stays closed and no old 502 task is replayed.

## Unsupported composition and revocation distinction

Immutable robot registry and ordinary D2 activation currently cannot be combined: the registry event path rejects D2 query provenance. Configuration now rejects this combination before opening the database. Do not enable both pending a separate integration.

Removing the scoped 503 flag or changing the configured receiver suspends that grant; restoring the original flag/URL can resume a previously pending grant. For permanent suppression use the D2 delivery policy switch; disabling then enabling that policy never replays suppressed rows. The scoped flag is not a permanent revocation action.
