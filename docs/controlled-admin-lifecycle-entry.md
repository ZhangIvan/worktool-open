# Controlled Admin lifecycle entry (strict6003)

This is an isolated, default-OFF profile. It does not migrate, adopt, upgrade, or
reset any6002/6001 database. The existing6002 bootstrap and registry entry remain
unchanged when no new profile option is selected.

## Explicit entry points (documentation only, not execution evidence)

- Offline bootstrap selects6003 only with `-profile=6003`, in addition to the
  existing `-create-new-admin` and absolute new `-db` path. Without the selector,
  the existing6002 creator is used. It retains the private-console guard and
  one-time output semantics; partial output is never retried or reset.
- The server entry is `-controlled-admin-lifecycle -listen=127.0.0.1:PORT
  -db=ABSOLUTE_EXISTING_6003_DB`. Numeric loopback is required. Other server
  options, nonempty WT_ environment settings, duplicate flags and mixed6002
  mode are rejected before any database opener or listener.
- The registry page remains at `/admin/`, with its existing robot registry and
  binding APIs. The lifecycle page is directly reachable at
  `/admin/credentials/`; it links back to the registry page. This route does not
  exist in the6002 handler. The page does not silently share or replace token
  memory with another page.

## Operator-held successor and interrupted response

The operator must already hold and securely retain a high-entropy successor
before submitting rotation. Its format is `wt_admin_` followed by64 lowercase
hexadecimal characters; format validation alone cannot prove entropy. The
application neither generates nor returns a successor. Do not use test fixtures
as real credentials. An assistant performing actual credential creation,
configuration, transmission or activation still needs the applicable user
confirmation; implementing and testing this code does not provide that consent.

The page first explicitly verifies the current token through GET capabilities.
POST rotate receives the successor in a JSON body and the original token only
in its Authorization header. An exact204 acknowledges that the successor was
installed and the original revoked in one transaction. Only then does the page
adopt the successor. Other responses, malformed responses or transport failure
lock out mutation and retain both values only in page memory. There are no
automatic write retries. Explicit buttons perform GET authentication with the
retained successor or original token. A successful read establishes only which
token is currently active and does not resend the previous write. Successful
authentication with the original token cannot exclude a delayed POST commit:
it keeps the unresolved pair and mutation lock. Only authentication of the exact
retained successor can clear the page lock. An arbitrary different token does
not establish the pending operation's outcome.
External
concurrent rotations can invalidate that state; the store reauthenticates every
mutation. Previously used/revoked values cannot be reused.

Password inputs are immediately cleared on submission. Refresh, navigation,
clear and page lifecycle transitions discard page memory and invalidate late
responses. Clearing or aborting a request does not imply transaction rollback.
The unresolved-write latch is set before dispatch and survives clear/pagehide/
pageshow. Those actions still discard both raw secrets. With the exact successor
association lost, the current document remains read-only and cannot unlock its
mutation controls, even if a later entered token authenticates. This is a page
lock, not a claim that any credential has been permanently disabled.
There is no cross-page durable operation proof: reload or clear cannot prove
an unknown POST will never commit later. Retain credentials outside the page
before proceeding. Browser password-manager
behavior, extensions, terminal recording and heap forensics are not controlled
by this UI; autocomplete hints and page-memory cleanup are not secure erasure.

## Validation limits

Offline synthetic fixtures, injected entry callbacks, direct HTTP recorders and
Node fake-DOM tests are not real-browser or live-entry acceptance. No server
main/executable, listener, production database, real credential generation,
network, browser, device or business completion is included in this validation.
Independent review remains required before any proposed operational use.
