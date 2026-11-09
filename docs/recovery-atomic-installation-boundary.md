# Atomic installation and read-only adapter candidate

Implemented candidate source: server identity issuance and real HTTP handlers;
RecoveryPairingClient with fixed platform HTTPS trust and exact-origin fencing;
RecoveryInstallationCoordinator; AndroidRecoveryInstallation using an existing
key, a newly prepared private partition and a separate manifest CAS transaction;
and AndroidRecoveryHistoryReader using existing-file OPEN_READONLY. These are not
wired into PairingActivity or SessionRuntime. A transport grant alone cannot
authorize historical reads. Current production sessions still use the legacy
journal. Android platform SQLite/Keystore/no-write acceptance remains NOT_RUN.

## Required single installation path

1. Obtain a grant from authenticated exact-origin HTTPS pairing/renewal. Do not
   reconstruct it from address preferences, an owner row, or editable strings.
2. Prepare a *new* immutable token partition through a narrowly scoped trusted
   writer factory. The current `openSynthetic` API is not this capability. The implemented
   factory chooses an exact private locator itself, fails if unexpectedly
   occupied, uses only an existing key reference, and binds the owner to the grant's
   realm/device/incarnation/token version. Failure can leave an unreferenced new
   file; it cannot adopt, scan, migrate or repair old files.
3. In one durable credential-store transaction, CAS the previous installed
   generation and credential version, then store encrypted credentials, exact
   authenticated origin, identity, generation/provenance, prepared locator and
   existing-key reference. New pairing starts an empty history set. A contiguous
   authenticated renewal may retain precisely the old immutable partition list.
   No old/partial/unbound records can be added to that list after the fact.
4. Publish the immutable active-session snapshot only after known successful
   commit. Failure or uncertain commit disables use and requires explicit
   reconciliation; do not update the active token first or automatically retry.
   A concurrently completed later install must prevent an older async result
   from publishing, even if its network request started earlier.
5. All session consumers, including log upload, query output and recovery views,
   use that session's exact immutable auth snapshot/generation, never a global
   store's newer token. A received 901 without confirmed durable installation
   invalidates eligibility. Rebuild alone must not invent continuity.

Android SharedPreferences `apply()` cannot implement this transaction. The candidate
uses a separate encrypted manifest SQLite transaction, not a writable history
journal read. A new partition is closed and fsynced before the manifest points
to it. These are two resources, NOT a cross-database atomic commit: failures may
leave unreferenced prepared partitions. Unknown manifest commit outcomes publish
no active snapshot and poison the coordinator. Restart requires a new attempt
and authenticated reconciliation; it does not automatically publish a loaded
credential. Android AtomicFile guarantees are not assumed. Runtime durability
and real Android behavior have not been accepted.

## Read-only adapter requirement

The implemented reader accepts only the installed, versioned capability, not a path,
namespace, realm or key alias supplied by a UI caller. It opens the exact
existing file using a dedicated read-only adapter, without SQLiteOpenHelper,
key-generating factories, recovery writes, migrations or checkpoints. Owner
validation precedes any body decryption. Absent bindings/files and unsupported
schema/WAL modes are explicit unavailability, never an empty-history assertion.

Owner plaintext and journal state are consistency metadata, not remote proof.
Authenticated decrypted command fields determine the 203 type and valid
originalTs when present; missing time stays unavailable. STARTED is displayed as
uncertain without mutation. CONFIRMED does not assert recipient delivery.

Count and bounded keyset pages must come from a consistent supported snapshot.
The cursor includes installed generation, exact partition and filtering scope;
late successes and failures after rotation, refresh, session change or leaving
the view are rejected. No recent-100 or UI-25 truncation can hide older unknown
rows. The reader never executes, replays, ACKs, completes or deletes commands.

The adapter checks the existing SQLite header and rejects WAL, shm and journal
sidecars before SQLite opens the file. New candidate partitions use DELETE
journaling; old synthetic WAL stores retain their old mode and are not adopted.
It takes a shared lease on the exact existing owner file, validates owner before
decrypting, scans at most 4096 bounded command bodies for the selected partition
count, and uses bounded SQL rowid keyset pages. A filtered page can be empty while
still carrying a next cursor. Partition count/index is explicit; no UI exists to
accidentally present one partition as all history. Cursor generation and partition
identity are checked, and the encrypted manifest is reopened read-only for
currentness before and after pages. Consumers must check currentness again before
delivering queued successes or errors. Actual Android SQLite/no-write behavior has
not been established and cannot be inferred from modernc SQLite or JVM doubles.
WAL is deliberately unsupported. Until platform validation, the recovery UI
remains unimplemented rather than showing a decorative page.

Currentness distinguishes two scopes: a poisoned installation coordinator
permanently revokes its already-issued Installed lease, including after storage
becomes readable again. A reader's own transient read failure merely makes that
individual check fail. Its installation-generation check is not a substitute for
a UI's per-refresh request sequence/cancellation. The UI and same-generation
refresh callback fencing are not implemented or claimed accepted here.

## Independent-review corrections, still awaiting execution

Existing-file SQLite opens now all supply a non-destructive corruption handler;
the handler throws without calling database methods or Android's default handler.
This includes the reader and currentness checks. The new-partition writer uses
that handler on the candidate path as well. OPEN_READONLY alone was not enough:
Android's default corruption handling can delete database files.

The manifest no longer uses SQLiteOpenHelper. Existing loads/currentness are
read-only, and require both the exact manifest and an app-owned presence marker.
A partially missing or empty/corrupt existing installation is held, never treated
as an empty initial generation. Only an authorized first commit may exclusively
create the marker and reserve a new empty manifest. It explicitly selects and
verifies DELETE before its first schema/record transaction. Existing manifests
are checked before opening and never run a journal-mode conversion. A failed
first install may leave a hold marker/empty file; there is no automatic repair.

Reader acquisition failures and new-partition writer failures use the same
nested-finally cleanup helper so database close failure cannot skip lease/file
release. Synthetic callback, actual file pre-open guard and cleanup-fault tests
exercise these production helpers. They do not exercise Android corrupt-page
dispatch, SQLite opening, WAL recovery or Keystore. Those platform gates remain
NOT_RUN until separately authorized and available.

## Parallel 510 integration point

The separately developed log-upload authorization supplies a fixed-session base
URL, current-session device/token and a currentness check fenced by its query
connection generation and credential-object identity. Its 901 handling revokes
that authorization until actual rebuild; it does not add persistent identity.
These are complementary defenses, not a substitute for the future single durable
installation path. No code from that other worktree is included here.
