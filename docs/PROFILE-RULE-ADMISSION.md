# Production profile rule admission (FR-30)

## Current capability

The ordinary Debug product path now routes both SessionRuntime registries through
ProductionExecutorRegistry. This is a configuration admission fix, **not a restored
or device-verified 503 feature**. The packaged reviewed 503 catalog is intentionally
empty. No current device version was read, no new selector was guessed, and no real
profile data was used. Production 503 therefore fails closed without profile
navigation or a structured result. Other command registrations are unchanged.

The legacy defaultFullBatch factory still supports its prior synthetic/lab use.
LabPairingActivity is outside this change and does not acquire this new admission
policy. Only ordinary Debug is a build target for this candidate.

## Source contract

- SessionRuntime creates one ProductionExecutorRegistry factory and uses it for its
  base registry and every query-output rebinding. Only those assembly lines change.
- Each 503 plan reads the installed package identity, exact versionName and Long
  versionCode again. Reusing the base registry cannot retain a previously accepted
  version. API 26/27 use versionCode.toLong(); API 28+ use longVersionCode.
- Version observation is not an atomic lock against an upgrade during subsequent
  UI actions. PackageManager behavior on a real device remains untested here.
- A future reviewed record must match the exact package, name and code, identify a
  packaged wework-profile/*.json asset, and pin that asset's raw-byte SHA-256. A
  hash is configuration integrity, not evidence that selectors were calibrated.
  Conflicting records, unknown builds and unavailable metadata refuse.
- No default/sample asset fallback or remote rule delivery is added. The existing
  debug page's default/sample behavior is unchanged.
- This asset entry reads at most 64 KiB plus one overflow byte, always closes the
  input, and rejects oversize assets and malformed UTF-8 without replacement decoding.
- Every profile asset must explicitly contain exactly the four selector IDs used
  by the current 503 plan: CONTACTS_TAB (goHome), ME_TAB, ME_NAME and ME_CORP.
  This prevents missing definitions from falling through to WeworkScreenRules
  defaults. Known me_name/me_corp placeholders, empty or blank matching constraints,
  duplicate JSON object keys and duplicate selector IDs refuse.
- The existing RuleConfigLoader/parser remains the parser. This change is not a
  replacement JSON schema validator and does not alter its general format rules.
- The unavailable 503 plan has one COMMAND_UNSUPPORTED failure with a fixed reason.
  The existing pause, foreground and query-window checks retain their precedence.
  Those safety checks may observe the foreground before the refusal; the refusal
  plan itself does not read, click, navigate or publish anything.
- Successful configured plans use the real GetMyInfoExecutor and the structured
  sink from that registry's current bindings. Existing empty-name refusal and
  optional corporation/empty rich-field payload semantics are preserved.

## Evidence boundaries

1. A source-assembly assertion fails on the original SessionRuntime and passes on
   this candidate. This is static composition evidence, not a running session.
2. The actual legacy defaultFullBatch executor can succeed on an explicitly
   synthetic placeholder tree. That comparison does not show real device support.
3. JVM tests use the actual loader, profile factory, executor, runner and
   QueryWindowGuard with synthetic package observations and UI nodes. Synthetic
   reviewed entries exist only in test code and are not added to product assets.
4. No SessionRuntime.start, DeviceSessionLoop, gateway, signature/JCS, renewal,
   credential, proof, replay or full-chain execution is part of this validation.
   No device, installation, deployment or real network service is accessed.
5. Existing 501/502 historical results, broad version compatibility displays and
   the sample rule pack do not establish any verified 503 version.

Candidate test/build hashes and exact results are recorded separately with the
validation evidence. JVM and build success must not change the device support
matrix or be presented as production-session acceptance.
