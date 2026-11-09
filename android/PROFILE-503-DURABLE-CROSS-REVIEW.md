# 503 durable confirmation: cross-component repair

The incoming `463ae60d` candidate was not accepted: it still put durable 503
frames into the ordinary retry queue, published local success before ACK, and
allowed old/new execution loops to overlap after stop. Its isolated regression
results did not cover these failure paths.

The repair preserves the server `75704004` body/result receipt protocol:

- A new 503 requires numeric `queryReceiptVersion=1`. Missing or unsupported
  versions refuse execution; there is no fallback to legacy local success.
- Body and result identities persist before one transmission attempt. They do
  not enter the ordinary outbound retry queue. Reconnection queries receipt
  identity only; it does not upload old payloads or execute the UI again.
- The original connection generation, hello readiness and stop state constrain
  both body and result publication. Uncertain send/identity persistence ends that
  connection through the existing backoff, without reopening a stopped client.
- ACK confirmation is atomic with the device/endpoint scope, identity and local
  expiry checks. The 24-hour client budget is not the server D2 retention period.
- UI outcome observers wait for a matching result ACK. Body ACK alone cannot
  report success; a confirmed failure remains a failure. After process restart,
  receipt confirmation does not invent an unavailable local execution outcome.
- A process-wide execution lock serializes ordinary command execution across
  replacement loop instances. It is acquired by workers, never by transport
  callbacks. Stop does not forcibly interrupt an in-progress platform call;
  the replacement loop waits for it to retire. Each subsequent query observation
  and runner step checks the original execution scope before continuing.
- Queue admission and shutdown use the same state lock. Old generations cannot
  consume new backlog; exceptions from diagnostic observers cannot kill workers.
- Ordinary pending frames known to be 503, or opaque frames whose command type
  cannot be safely established, are held rather than replayed. This does not
  reclassify unknown history as successfully delivered.

Window ownership, package/visibility checks, the single Back and minimum 800 ms
navigation pacing remain intact. The changes do not enable 203, bind robots,
change pairing, extend D2 expiry or authorize device operations.

Validation records and the final candidate identity belong in the accompanying
cross-review evidence manifest. Local tests/builds are not deployment or real
503 acceptance. Existing real task `a18125cf-eef6-4944-9070-5edd0bca2beb` must not
be replayed or backfilled. Final integration is separate from installation.
