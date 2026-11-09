# Offline initial Admin bootstrap (6002 only)

This separate command is for a **never-existing, dedicated absolute `.db` path**.
Before a real invocation the operator must approve creation of a persistent Admin
credential at action time and protect the database directory and private console.
The implementation work and fixed-public-synthetic tests are not that approval.
No real issuance was run during this change.

The command requires both `-create-new-admin` and `-db`. Its production entry point
uses `crypto/rand` to obtain 32 random bytes and prints the bearer exactly once,
only after acknowledged commit. The store receives only SHA256, not the bearer.
On Windows the command verifies the actual stdout handle with GetConsoleMode and GetConsoleScreenBufferInfo before entropy or creation; NUL, ordinary files, pipes, and input-only handles fail closed. Non-Windows production issuance is explicitly unsupported and fails closed. Do not capture the
terminal, enable transcript logging, paste the bearer into an issue, or place it
in arguments/environment. Go strings and OS console history are not guaranteed
securely erasable. This is not a secret manager or hardware protection boundary.

Schema, the single active Admin hash, 6002 profile markers, a fixed redacted
`offline_admin_bootstrap` audit event, and all existing write fences are created
in one transaction. Audit subject `local_initializer` identifies offline setup,
not an authenticated human. No expiry is claimed: the token table has no expiry.
There is no HTTP bootstrap, listener, device creation/pairing, repair, reset,
replacement, adoption, overwrite, or migration mode. `registry-init` remains an
unchanged schema-only create/check tool; it does not create an Admin. Its legacy
"bootstrap remains unsupported" line refers to that tool, not this command.

## Failure semantics

- Invalid path/hash, existing files/directories, SQLite sidecars and URI options
  are rejected. No existing database (including an empty initialized 6002) can be
  seeded. Absolute plain `.db` paths only; no UNC/device paths, alternate streams, reserved DOS names (including extensions/superscript-digit aliases), or trailing dot/space components. Every existing parent must be a directory and must pass symlink/reparse metadata inspection.
- Random failure creates no database and emits no credential.
- `O_EXCL` chooses one winner for cooperating concurrent initializers. Failed
  attempts leave their reserved path for inspection. Never automatically unlink,
  retry initialization, replace a token, or interpret a reserved empty file as
  an invitation to adopt it.
- Any transaction/commit/close error is conservatively **unconfirmed**. It may have
  committed. No bearer is output; no automatic retry, repair, or reset follows.
- Successful commit followed by partial/failed output leaves a valid database
  whose credential may be lost. Output is not retried and the database is not
  deleted or modified. The user must decide a separately authorized disposition.
- Output success means a writer accepted the bytes, not that a person safely
  saved them. Program termination/host failure in the post-commit output gap has
  the same potential credential-loss outcome. There is no recovery endpoint.

Atomicity is SQLite transaction atomicity, not atomic publication of a pathname:
other processes may observe the reserved empty file before commit and must reject
it until the strict profile check succeeds. The containing directory must already
be private/trusted. The 0600 create mode is not a complete Windows ACL policy;
sidecar/path checks do not defend against a malicious same-privilege file owner.
Old-reader SELECT access is not isolated. Existing 6001 behavior is not changed.

## Offline tests

All tests call injected fixed public entropy or supply an explicit synthetic hash
inside private new temporary directories. They never invoke the production main,
use real randomness for credentials, open a listener, or contact any service.
Tests cover schema/fence/hash/audit atomicity, ordinary audit sequence after initial
setup, existing files/profiles and sidecars, rollback, simulated lost commit
acknowledgement, concurrent exclusive creation, entropy failure, no pre-commit
output, redacted errors, duplicate creation, and post-commit output failures.
Production `main` is only compiled/reviewed in this task.

Path checks are preflight only: they cannot prevent a malicious owner swapping a
parent after inspection. The entire directory chain must be trusted. Windows
reparse negative tests use fake FileInfo and Win32FileAttributeData only; no actual
symlink/junction/reparse creation or real redirection issuance was tested. The
production console API checks are compiled/static-reviewed only; fake console
failure tests prove no entropy read, database creation, or output follows failure.
