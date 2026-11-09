# Controlled D2 startup acceptance (not a production rollout)

Default: OFF. The real cmd/server constructor accepts one explicit flag:

```
cd server
go run ./cmd/server -controlled-query-retention-synthetic -db=:memory: -listen=127.0.0.1:18768 -admin-ui=../admin
```

Use the existing offline Go toolchain (GOTOOLCHAIN=local, GOPROXY=off, GOSUMDB=off). A prebuilt executable accepts the same flags. Open http://127.0.0.1:18768/admin/ in a new blank supported browser tab. Use the printed SYNTHETIC_ADMIN_TOKEN. Ctrl+C stops the foreground process; a background owner may stop only its verified executable/PID. Memory DB, generated identities and random HMAC key disappear on exit. There are no temporary data directories to delete. Restart is a new empty cohort and new tokens, not durable recovery.

Isolation is selected before WT_* environment configuration is applied. Enabled mode requires an explicit :memory: DB, numeric loopback and a readable Admin index.html. Explicit TLS files, callback URLs/secrets, nonloopback permission, v1 and token-issuance CLI operations are rejected. No existing DB or env file is loaded. Port conflicts fail, with no fallback listener. The acceptance listener has Admin routes only. All writes except the existing retention-mode and event-callback policy PUTs are rejected; device actions, pairing, command submission, token issuance and callback tests cannot run. Outbox transport also rejects network sends.

The three result fixtures and device are wholly synthetic:
- synthetic-retention-device
- synthetic-query-profile (503, confirmed)
- synthetic-query-corps (506, confirmed)
- synthetic-query-customers (507, unconfirmed)

No robot is bound, so no fixture can become a real callback recipient. These rows are newly inserted through the real enrollment/store APIs after controller initialization, not imported history. Browser checks: Settings B default, change A/B, callback off/on, result body and confirmed/unconfirmed status, navigation/reload, logout/invalid token, and approver token rejection. New settings do not retroactively change the B mode frozen on fixture results. Late arrival, expiry and in-flight send semantics are backend synthetic regressions, not claimed as interactive browser coverage.

The Admin index is self-contained, with no external script/link/import dependencies. Existing Admin CSP is default-src 'none'; inline script/style; connect-src 'self'. Ordinary UI functions needing blocked write routes intentionally return 403 in this harness; this is not general Admin functional acceptance.

Assembly uses existing QueryRetention, scheduler, API, outbox, gateway and reliable inbox on the same DB. Both synthetic Admin roles are issued through the real token issuer; policy routes retain existing RBAC/schema/CAS/audit. requireAdmin intentionally responds 401 for active non-admin tokens. A separate handler test proves the same approver token passes requireApprover before invalid decision input stops it, then verifies denied policy changes leave mode/version/audit unchanged. No real decision is made.

An initial D2 sweep precedes serving. Independent one-second lifecycle ticks sweep and process at most 32 reliable rows, using existing retention/capacity policies. This interval is scheduling, not a new business expiry period. Lifecycle failure stops the listener and returns an error. General closed-session cleanup scope is unchanged.

Not solved: production digest-key lifecycle, persistent cohort restarts, coordination/exclusion of mixed old binaries, backup/WAL/device copies, deployment authorization and real-device acceptance. No new flag can fence old binaries sharing a production database. This path cannot open a file-backed DB and is not a production-ready enable switch. Local Go 1.25.1 validation does not replace target Go 1.23 CI. No push, main merge or deployment is performed.


The current UI candidate does not infer authentication from a nonempty saved token. It shows pending verification until a current Admin request succeeds, and reports an unauthorized request on 401/403 without claiming that the credential itself is invalid. Credential-revision and request-order checks fence stale responses; separate approver requests do not authenticate the Admin session. Retention mode is an unknown placeholder while loading or after failure, with writes disabled until a valid current configuration arrives. These fixes have synthetic Node negatives; they still require a fresh real-browser acceptance round.
