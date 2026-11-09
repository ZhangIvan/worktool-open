# Recovery identity issuance candidate, phase 1

This is a server-side prerequisite, not a delivered history viewer. No Android
caller currently requests or installs this binding. Existing clients keep their
old response shape. No old device or journal is enrolled automatically.

## Negotiation and authority

A client explicitly requests `X-WorkTool-Recovery-Binding: 1`. On successful
pairing the server responds with the existing body and optional `recoveryBinding`:
`version`, `realm`, `deviceId`, `pairingIncarnation`, `tokenVersion`, and
`previousTokenVersion`. Version 1 uses 64 lowercase hex characters for each
opaque realm/incarnation identifier. These identifiers are public labels, never
access credentials or authentication by themselves.

The service generates its stable realm in its database, and generates a fresh
incarnation on every negotiated pairing, including same-key and same-device
re-pairing. The authority, device credentials, incarnation and session are
committed together. A failed or uncertain commit returns no identity assertion.
There is no automatic retry. Legacy pairing remains unchanged and cannot assert
recovery continuity.

Authenticated session renegotiation preserves an existing incarnation only in
the same transaction as the credential compare-and-swap. The predecessor is
exactly the previous token version. Missing or stale bindings are not adopted.
The unproved create-session branch never returns a recovery binding. WS rotation
does not yet maintain this contract and must therefore invalidate client history
eligibility rather than infer continuity. A client must require every predecessor
link; a jump cannot recover a missing chain.

The database is the authority's persistence boundary. Copying the database copies
its realm; this is why a client MUST independently require the same authenticated
exact HTTPS origin. A changed origin with the same realm, or a changed realm at
the same origin, is a different binding. Redirects, aliases, user-entered realm
strings and editable address preferences are not proof. This candidate does not
implement deployment-clone detection at the same authenticated origin.

## Client and reader still blocked

Client integration requires authenticating the transport, correlating response
device/version with the requested operation, strict assertion validation, and one
atomic durable install of credentials, origin, realm, device, incarnation,
generation/provenance, exact journal partition location and existing key reference.
CAS must prevent an old renewal from replacing a newer credential. A storage
failure or uncertain commit must not first update active credentials. Existing
Android SharedPreferences `apply()` and the in-memory WS token rotation do not
provide this contract. The current PairingClient renegotiation parser also expects
a full pair response, while the gateway returns a smaller session response.

No caller may construct a history binding from this server response alone. No
Android binding store, read-only adapter, pagination, UI or historical display is
implemented by this phase. A later adapter must open only an exact existing bound
file, verify owner before decrypting, avoid key creation and writes/checkpoints,
preserve STARTED as stored, and use scoped count/keyset pagination with generation
fencing. Real Android SQLite/WAL tests remain necessary; host store tests are not
Android acceptance. Missing records never prove non-execution, and CONFIRMED
means durable receipt acceptance rather than recipient delivery.

## Isolated validation

The eight `TestRecoveryIdentity*` tests exercise production SQLite store methods
with synthetic hashes and temporary databases: pairing/re-pairing, legacy denial,
renewal CAS and rollback, failed pairing/unsupported rotation, restart/new-database
identity, obsolete pairing snapshots, partial-schema refusal and a real commit
followed by a simulated lost commit response. The last case is not a power-loss
or process-kill durability test. API/gateway compilation runs no handlers and is
not HTTP/TLS acceptance. No actual credentials, records, device, send, deployment,
JCS targeted validation, registry test or race test is used.
