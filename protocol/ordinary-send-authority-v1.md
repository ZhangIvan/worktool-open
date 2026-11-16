# Ordinary send authority v1

Internal extension for new owner-bound command 203. Original client schemas and business semantics retain their existing scope. Current App execution remains physically closed.

New clients advertise the optional hello capability `sendAuthorityV1: true` as delivery compatibility. This capability never grants command authority. The immutable robot ownership mode and the client capability must both be present for a tracked ordinary 203 dispatch. The existing server dry-run lane remains server-only.

An ordinary single-item AES-GCM v2 command may carry a server-only `sendAuthorityV1` object with exact fields `version`, `deviceId`, `tokenVersion`, `ownerDigest`, `createdAt`, `expiresAt` and `payloadDigest`. Version is numeric 1. Time and version fields are safe JSON integers. Hex digests use 64 lowercase characters. Device and token version must match the authenticated ordinary session, and the signed frame carries the command ID. No plaintext/legacy fallback or mixed-item dispatch.

Payload digest is SHA-256 of restricted canonical JSON for the item object after removing only the reserved data `epoch`, `ts`, `originalCreatedAt`, and `sendAuthorityV1`. All business fields and unknown members are covered. The profile reuses duplicate-free Unicode/safe-integer canonicalization. The original timestamp is persisted server creation time. Both dispatch time fields must match it. The maximum expiry is the existing server queue duration of 24 hours. The client may enforce an earlier local cutoff. Timestamp metadata and owner binding are signed as part of the encrypted frame.

Owner digest is SHA-256 of restricted canonical JSON array [realm, deviceId, incarnation, robotId, tenant]. It measures authenticated server provenance. The App combines it with a digest of its configured endpoint and the authenticated device token version. It cannot demonstrate an account or target identity in the messaging app.

New server metadata follows the original command transaction and records exact pairing at submission. No inference from current ownership for an old row. Dispatch rechecks durable command state, identity and time, and refuses stale pairing. Dispatch and remote UI cannot be one transaction.

The App records an insert-only unique commandId before any executable path. The approved sender, when provisioned, checks live credentials, pause, expiry, configuration and the active claim at each action. Durable STARTED without a confirmed outcome recovers to UNKNOWN. Storage or commit uncertainty suppresses action and terminal success. Rows never retain content, recipient title, ciphertext or replay material. Until the physical send gate and account/target proof are approved, the current consumer only records and reports NOT_ATTEMPTED. It never navigates or mutates UI.


The production provision is absent in this candidate. The App closes unused authority as NOT_ATTEMPTED with a generic metadata receipt. Unknown execution continues through the existing server timeout/reconciliation state. No private payload is retained by the claim stores.