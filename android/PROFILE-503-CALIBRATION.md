# 503 profile calibration candidate — 2026-11-09

Exact target: `com.tencent.wework`, versionName `5.0.13`, versionCode `84802`.
Production admission requires the exact package/build and the SHA-256 of packaged
`app/src/main/assets/wework-profile/wecom-5_0_13-84802.json`:
`289a14a7e026e036a1628c24a70f4a1fb8912ab3257701a092c4abc8b8824bd5`
(2026-11-17: asset gained `_`-prefixed structural assertions per docs/calib/README.md
sec4; selectors unchanged; prior pinned digest was
`af6c240455d2eb8bea43176dfcc9630d08b7634c4e0f0f61bd04ed07bd26c8ac`).
No rule download, default-selector fallback, wider compatibility range, or extra permission.
The legacy synthetic profile fixture remains test-only; it is not a production catalog entry.

## Evidence and route

Private important-only trees and screenshots remain outside Git in the existing
`zcode-503-calibration-20261109` evidence directory. Source is the App-visible
accessibility projection, not a more permissive hierarchy. Test resources contain
sanitized text and no original names, companies, account values, or descriptions.
A synthetic fixture result is NOT physical-device acceptance.

Observed route: home bottom `ibi`/消息 label → its clickable RelativeLayout parent;
`o7p` menu → drawer `n8x` name (drawer marker `mfv`) → card `n8x` name within `n85`
→ `o64`/个人信息 title and `j_9` field list. No “我” tab is assumed.
At most one Back is allowed to establish the home markers. If it does not reach
that state, fail; the operator may prepare the known home separately. Each accepted
navigation is followed by at least 800 ms, with no automatic navigation retry.
The existing active-window guard and runner pause/dry-run boundaries remain in force.

## Field contract

The existing nine result keys remain. Observed values map by exact row label and
same-row `cxt`: name/姓名, alias/别名, gender/性别, showName/对外信息显示,
workSign/工作签名, corporation/所在企业, job/职务.
The observed showName label has a decorative ` x` suffix; a fixed prefix plus
calibrated row `j_a` identifies the label, never the field value.
Job's important-only row is flattened: label and value share the unlabelled
LinearLayout parent, must occupy overlapping vertical row bounds with value to
the right, and must match uniquely. Other rows require their observed parent IDs.
All seven fields must be unique, visible and nonblank; duplicate labels/values,
missing/unreadable children, loading, wrong window/package/title fail with no result.
A single value node cannot satisfy multiple fields. Values such as “无” and work
signature instructional text remain unchanged; no guessed normalization.

`phone` is empty: no mobile-phone row was observed. Landline/座机 and email cannot
be used as substitutes. `sumInfo` retains the existing `name + space + corporation`
derivation for compatibility, not a separately read original field.
The user-provided self-compiled APK's existing local analysis `sources/j2/o.java`
1190–1260 supports labelled row mapping; it is distinct from historical open-source
and this current zcode candidate. No private APK/decompilation is copied here.

## Acceptance boundary

No 503 command is submitted by this work package. After independent review, final
source build/install and explicit preparation of known home, the main executor may
submit the separately authorized single 503. Match commandId across device receipt,
backend display, structured result and callback, compare the seven observed fields
locally, and record phone NOT_RUN. A timeout requires record lookup, never resend.
203 stays disabled. This change does not alter 502 or any other command executor.

## Private source artifact hashes (provenance only)

- `before-navigation-private.xml`: `9639d68958b12f7ae8c264c5f29dad2483a56bf3673a6d50f9b58eb9aa9c8eb4`
- `drawer-private.xml`: `901fa5d7f764345e022de22ccf6391e02cd959a9c5ea8aa3b8c238627bea6a45`
- `message-home-private.xml`: `2e792f60c633bfda02e9d47f58d1066d2ca21fb115ae8353ad37ac5381ab311d`
- `profile-detail-private.xml`: `f5ddf7a502908ae6eff05e19a930a3af497d04eb6d535e1179ab3179162c90a6`
- `profile-fields-private.xml`: `ba2b6c7edc927b838ed4cf3b87aa7ecea4be7a2910f731705602a7ad1a391e0b`
