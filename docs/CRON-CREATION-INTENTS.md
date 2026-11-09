# Admin cron creation intents (FR-38)

This is creation identity, not scheduled-occurrence identity. The latter remains
`job_id + scheduled_ms`, with no scheduling, quota, risk, or execution changes.

## Wire contract

- `POST /api/v1/admin/cron-jobs` accepts optional JSON `idempotencyKey`.
  **Absent** preserves the legacy request/response and its lack of creation
  deduplication. Present null, empty, wrong-type or malformed keys are rejected;
  they never fall back to the legacy path. The inspected frozen 831-file
  predecessor rejects this unknown JSON field instead of ignoring a new header.
  This is a source finding for that predecessor, not a compatibility guarantee
  for every historical release or an unverified deployed server.
- Format: `cc1.<13-digit Unix milliseconds>.<32 lowercase random hex digits>`.
  Obtain the timestamp from authenticated
  `GET /api/v1/admin/cron-jobs/creation?capabilities=1`, whose body is
  `{protocolVersion:1,serverTimeMs,windowMs:86400000}`. It is a protocol/time
  capability, not proof of stable human identity or server-instance continuity.
- Create one key for one confirmed intent. Keep that key for the same intent;
  an explicitly new plan needs a new key. Identical form contents do not imply
  the same intent. Two independent keys may intentionally create identical plans.
- Keyed POST success is 201, including a repeated committed creation:
  `{creation:{idempotencyKey,jobId,createdAtMs,expiresAtMs,replayed,expired},
  current:{state:"enabled"|"disabled"|"deleted",job:row|null},serverTimeMs}`.
  `creation` records the historical committed event. `current` is the separate
  observed job state, not an activation side effect. A replay never enables or
  recreates a disabled/deleted job and does not duplicate the two creation audits.
- `GET /api/v1/admin/cron-jobs/creation?idempotencyKey=...` returns the same
  envelope with 200 only for the currently authenticated credential's receipt.
  It needs no request body and does not create a job. An expired owned receipt
  remains readable (`expired:true`). Absent/foreign receipt returns 404
  `CRON_CREATION_UNRESOLVED`; this is **not proof that a prior POST did not commit**.
- All creation/capability/lookup responses use `Cache-Control: no-store`.

## Ownership and input binding

The endpoint-global key has one owner: the full hash of the currently
authenticated active Admin credential and that credential's server-read tenant.
Neither value is exposed in the response. It is credential identity, not human
identity; credential rotation or changed tenant does not authorize adoption.
An existing key with another owner cannot fall through to a new creation.

`actor` is request metadata, included in the request digest but never used for
authorization. The actual cron job still uses the existing `Tenant:"default"`;
this extension does not change scheduling or quota tenant semantics.

The digest binds effective name, default tenant, actor, target, command type,
payload bytes, cron expression, risk override and approval ID. Existing field
trimming/defaulting and params-to-payload synthesis remain unchanged. Explicit
payload bytes are exact, including internal JSON formatting. This is not the
transport JCS canonicalizer. After valid effective input is constructed, the same
key with a changed digest returns 409 `IDEMPOTENCY_CONFLICT`. Malformed inputs
can instead receive the existing validation error before reaching that check.
Receipt storage contains only that digest, not the body.

## Time, persistence and transaction boundary

Only `issued_ms <= server_now < issued_ms + 86400000` admits keyed POST.
The boundary is exclusive at 24 hours, including when the key has no receipt.
Expired requests fail with 409 `CRON_CREATION_EXPIRED`; a new key is not a retry.

Schema v6 adds two tables separately from the legacy shared base schema:

- `cron_creation_receipts`: globally unique key, private credential/tenant owner,
  input digest, unique job ID, issued/created/expiry times. No payload, name,
  target, approval content or raw credentials. Update/delete triggers protect
  receipt/tombstone retention, including after job/credential deletion.
- `cron_creation_clock`: one mandatory monotonic server-time watermark, seeded
  at migration. No deletion, reset, TTL cleanup or backwards update is supported.

The first transaction write acquires SQLite's cross-process writer lock and
rechecks current credential scope/status. Only then are server time, receipt,
owner and input compared. Backwards time or future-issued keys fail closed with
409 `CRON_CREATION_TIME_UNTRUSTED`. Authorized business rejections commit their
server-time observation at this store boundary, preventing expiry followed by clock rollback from
reopening an absent key. Anonymous/auth-failed requests cannot update it.
Handler-only syntax/name/cron rejections occur before this store boundary and do
not claim to make a durable server-time observation.

New creation runs the actual scheduler's existing validation and insert helper
inside a savepoint. Job, both creation audits and the receipt commit atomically.
On callback/receipt-write failure all savepoint writes roll back; only the clock
observation may commit. Savepoint rollback/release/outer commit failure returns
an unknown store error, never a success receipt. Replays do not invoke allocation,
approval validation, creation inserts or scheduler submission.

Successful receipts and the clock have **no cleanup routine**. Losing/resetting
them, restoring a pre-creation database snapshot, or mixing older active writers
is outside the guarantee and requires operator reconciliation, not blind retry.
No automatic repair of partial/unversioned v6 tables or a missing/corrupt v6
watermark is performed. The inspected frozen 831-file predecessor's opener
rejects schema versions greater than 5 before migration writes. This finding
does not establish that every historical binary rejects v6, nor fence processes
which already have the database open. All older writers must be stopped and
isolated before any real migration. Controlled 6001/6002/6003 profiles and their
strict manifests/fences are not modified or adopted.

## Browser recovery and limits

Cross-tab protection requires shared explicit intent identity, not content
matching. Persist only opaque intent/status/timestamp metadata, never request
payload or credentials. If storage is unavailable or ownership/provenance is
uncertain, do not POST. Unknown outcomes retain the intent and resolve through
authenticated lookup; receipt absence, an empty list, reload or authentication
change never authorizes a new key. This bounded UI provides lookup-only recovery;
it does not introduce a stable server-instance/user identity protocol for manual
POST retries. A request which never reached the server can remain unresolved.
After an actual POST, this UI also retains the intent for review when the
response is a known rejection but no successful creation receipt exists. It does
not treat that response as permission to discard the intent, re-POST, or mint a
new key. This batch therefore does not claim complete recovery for every failed
or rejected creation attempt.

Additional errors: 400 `CRON_CREATION_KEY_INVALID`, 403
`CRON_CREATION_OWNER_MISMATCH`, and existing 401/validation/approval/STORE errors.
None authorize silent key replacement or keyless fallback.

## Validation boundary

`TestCronCreationStore*` exercises only actual SQLite store objects with synthetic
rows, callback transaction behavior, concurrent handles, retained receipts,
expiry/clock decisions, ownership/revocation and schema integrity. Fixture IDs are
row data, not a substitute for the production UUID allocator. These tests do not
invoke the real scheduler/HTTP success path or prove endpoint/end-to-end success.
Real server/browser/creation execution, production migration, devices, broad Go
suites, transport/security chains and deployment remain outside this validation.
