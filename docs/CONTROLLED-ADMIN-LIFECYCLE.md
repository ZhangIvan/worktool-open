# Controlled Admin credential lifecycle (strict profile 6003)

This is an opt-in candidate implementation, not deployment or live credential setup.

## Contract and compatibility

- Existing strict6002 schema generation, fingerprint, opener, bootstrap default and mutation fences are unchanged. No database migration, profile adoption or recovery is supported.
- Strict6003 is a fresh-file-only profile. Its initializer preserves the exclusive-create, existing sidecar rejection, immutable bootstrap audit and uncertain-completion rules of the existing initializer.
- Exactly one active Admin exists in a committed6003 profile. There is no standalone last-Admin revocation, pending credential, expiry, multi-admin account management or key recovery.
- Rotation takes the existing Bearer and a successor already held by the operator. The successor must be `wt_admin_` followed by64 lowercase hexadecimal characters. Format validation does not prove randomness, entropy, secure custody or continued access.
- The server never generates or returns a successor. Raw credentials are not saved to DB, logs or audit. Revoked hashes remain as immutable tombstones and can never be activated again.

## Atomic transition

Under the existing pinned connection `BEGIN IMMEDIATE` transaction:

1. Verify the exact6003 schema/profile/header and reauthenticate the old Bearer.
2. Reject any already-used successor hash.
3. Admit exactly one old-hash/new-hash/audit-ID/time-bound transition using a deferred foreign-key-backed grant.
4. Append the exact immutable rotation audit while the old Admin is active.
5. Insert the successor with an explicit noncolliding row identity, matching audit and grant.
6. Change only the predecessor's status to revoked. Identity, scope, tenant, creation time and last-used time cannot change.
7. Remove the grant only if predecessor is revoked, successor is active, total active Admin count is one and the exact audit exists.
8. Verify the profile again and commit.

The grant cannot be left in a committed database. Rollback restores old authority and removes partial audit/token changes. A temporarily dual-active state exists only inside the uncommitted writer transaction; no controlled request can authenticate against it. Every registry operation authenticates under its own transaction, so a request that preauthenticated before rotation must fail if its mutation transaction starts after revocation.

## HTTP contract

The6003 handler retains the controlled registry API and adds:

- GET `/api/v1/admin/credentials/capabilities`: current Bearer required; returns rotation support/profile6003 without credential data.
- POST `/api/v1/admin/credentials/rotate`: current Bearer plus one JSON member `successor`. Duplicate keys, unknown members, non-string values, non-object bodies and trailing content are rejected.
- Success is204 with no response body. Bad successor shape is400; historical reuse is409; inactive Bearer is401. Infrastructure, cancellation or commit uncertainty is503 with a fixed redacted message.

No rotation routes are installed by the6002 handler. No legacy gateway, session, signing, callback, scheduler or command execution stack is activated by this code.

## Uncertainty and operator obligations

Before submitting, retain the successor securely outside this page. If a reply is lost, aborted or uncertain, do not automatically retry, issue another rotation, reset the database or discard either credential. Authenticate the successor first using the read-only check, then the predecessor when appropriate. A successful successor check establishes that successor authority is usable at that moment; an old check alone while an earlier POST may still be in flight does not settle its final outcome. If neither can be verified, stop and investigate rather than inventing recovery.

A compromised active Admin can rotate to an attacker-held successor. This single-admin design cannot distinguish the legitimate holder from someone holding the same credential, and intentionally does not claim two-party approval or recovery. A hostile OS/database-file owner can replace files or schema; local access controls, filesystem ownership, isolation from legacy processes and transport protections remain operational obligations.

## Verification limits

All performed tests are isolated, public synthetic credential tests. No real credential was generated/configured, no production database was opened, no listener was started, and no deployment was performed. A returned successful focused test run is not full repository, real-browser, transport or production acceptance.
