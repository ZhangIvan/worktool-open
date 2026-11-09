# 203 best-effort experiment: disabled, synthetic only

## What is implemented

This is an isolated prototype, not permission to use a device or send messages.
`SessionRuntime` does not inject `BestEffortTextConfiguration`. Existing clients,
the default fail-closed 203 executor, strict `TrustedTextSend`, and other commands
retain their existing paths. No protocol, durable schema, server lifecycle or UI
business-state change is included. Nothing here fixes 204/224/229/230/238.

The experiment uses the actual `DeviceSessionLoop` admission and durable journal
CAS. Only that fresh successful CAS creates the private lifetime capability.
Reading a historical STARTED record cannot reconstruct it. An in-memory one-shot
consumption check binds the normalized intent and canonical persisted body.
Stop, pause, reliable-session readiness and connection/loop generations gate
mutations. STARTED and UNKNOWN deliveries and scheduled resume never replay them.

For one already-open chat the sender observes the active root only, checks exact
title plus one title/input/send node, OS package/window observations, editable
input, clickable send and an empty draft. Root/title/input/send must each report
isVisibleToUser == true, and input/send must report isEnabled == true. Unknown/null
or false refuses. Root/title are not action targets, so their enabled flag is not
required. This conservative root visibility requirement may reject usable screens.
These flags are Android observations, not guaranteed visibility or action-time
state: they can become stale before mutation. Missing or ambiguous evidence refuses.
It repeats these checks before input and before send, with a 5-second check budget
and bounded tree traversal. It directly invokes the existing UiNode SET_TEXT and
CLICK actions, each at most once per durable claim. It never uses UiDriver's
gesture/paste fallbacks, navigation, polling, cleanup, undo or resend.
This is a check budget, NOT a hard action-start deadline or timeout. Scheduling
or lock waiting after the last check can delay an action beyond five seconds;
Android IPC/actions cannot be preempted by this budget. A process kill leaves
STARTED/UNKNOWN. These timing gaps are another check-then-act residual risk.

## Real-interface audit and limits

- UiDriver.currentRoot may fall back to a background interactive window. The new
  optional currentActiveRoot defaults to null and Android maps it only to
  rootInActiveWindow. Other commands retain their old currentRoot behavior.
- UiNode previously hid packageName and windowId. Optional null-default fields
  now map to Android AccessibilityNodeInfo packageName/windowId. These are OS
  observations, not account identity, conversation ID, generation or atomicity.
  Optional null-default isVisibleToUser/isEnabled now map to their real Android
  fields. Only this experiment requires them; other command selectors are unchanged.
- UiNode.performAction maps directly to Android actions. The existing generic
  AtomicOperations click/input methods can fallback to gesture/paste after false;
  this experiment deliberately does not use those methods.
- WeworkScreenRules has historical title `o6j` and input `iu5` calibration notes.
  Default send `chat_send_btn` is a placeholder. Synthetic fixtures matching it
  do NOT prove a real current app supports it. No real UI dumps were read.
- Rules may be explicitly injected, but this narrow implementation accepts only
  direct selectors, not chains. Version-specific send calibration on an expressly
  authorized test account remains an enabling prerequisite, not completed work.
- A group title including a member count will fail exact-name equality unless
  that is exactly the requested label. There is no fuzzy match/normalization.
- One visible title is not global uniqueness. An unseen same-name chat or account
  cannot be distinguished. There is no navigation or account-proof implementation.

## Outcome semantics

NOT_ATTEMPTED / INPUT_ATTEMPTED / SEND_ATTEMPTED are separate process-local
observations, not the strict SendObservation enum. Draft-empty and visible
same-text counts (only nodes explicitly reporting isVisibleToUser == true) are
explicitly weak UI observations, not identified outgoing message rows. They prove neither
causation nor local send nor recipient delivery. Historical same text, an empty
input or a right-side bubble cannot produce LOCAL_SENT or ordinary success.

Every admitted experimental execution remains durable UNKNOWN, including
pre-effect refusal. No success/failure result envelope is emitted. The experimental branch executes
directly, rather than through CommandRunner steps; it does not create that runner's
ordinary step ledger or a RAW_CONFIRM business terminal outcome. Only the
ordinary command body/state/resultId journal fields persist; observation phase,
reason, draft state and text count do not. On restart the truthful state is
"execution unknown; phase unavailable", not a recovered fine-grained progress
state. The experiment callback and onEvent are ephemeral. Existing lastOutcome
may describe a prior command and must not be treated as this command's result.
Reliable 904 is audit information, not an implemented server business-state
transition. Product UI and backend handling remain a separate enabling gate.

## Explicit residual risks and executable controls

The final check and Android action are separate. Local session locks cannot lock
the target app or human input. These checks reduce exposure; they cannot eliminate
misdelivery, lost sends, draft overwrite or uncertain outcomes. One action call
does not promise exactly one message inside the target app. False/Throwable may
follow an actual effect. No automatic retry is allowed.

`BestEffortSessionTest` runs real loop/session admission with synthetic transport,
journal collaborator and UI nodes, covering historical same text, cleared draft,
missing/ambiguous context, second-check changes, foreground/window changes,
action false/Exception/Error, stop/disconnect, timeout budget, duplicate delivery,
restart and historical STARTED. This is not a new SQLite durability experiment;
the production CAS remains the existing journal implementation.

`BestEffortRiskDiagnosticTest` is a separate diagnostic suite. A passing diagnostic
means an UNSAFE counterexample was reproduced, NOT that the path is safe:

1. Target switches after final check but before CLICK: wrong recipient gets action.
2. A same-label target/account switches invisibly: wrong recipient gets action.
3. A human draft appears after the empty-draft check: SET_TEXT overwrites it.

All remain UNKNOWN. No cleanup is attempted. Preserve diagnostic logs alongside
regular regression evidence, and report reproduced unsafe cases explicitly.

## Decision and next owner

Implementation/review owner: independently review this isolated candidate
and frozen regression/risk evidence. Product owner: decide whether a narrowly
restricted already-open-chat workflow is useful despite unknown account/global
target identity, check-then-act misdelivery, lost sends and draft overwrite risks.
This prototype is NOT user acceptance of those risks. Before any real test, obtain
explicit scope and authorization, calibrate the target app/version/test-account
selectors and define honest per-command UI/backend UNKNOWN reconciliation.
Do not enable production merely because synthetic regressions pass.

## Reproduce focused suites without an external init script

From `android/`, with the installed Gradle 8.7, JDK 17 and Android SDK configured:

```text
gradle :app:testDebugUnitTest --tests '*BestEffortSessionTest' --offline --no-daemon --max-workers=2
gradle :app:testDebugUnitTest --tests '*BestEffortRiskDiagnosticTest' --offline --no-daemon --max-workers=2
```

Use the installed `gradle.bat` absolute path if Gradle is not on PATH. No init script
is required for these standard targeted commands. Default unfiltered Gradle app
tests include all three UNSAFE diagnostics. Their assertions intentionally pass
when residual misdelivery/draft overwrite is reproduced; they are not risk gates
or evidence that sending is safe. Our evidence runs separate ordinary regressions
from those diagnostics for reporting, but do not remove them from the default suite.

The v2 visibility/enabled tests cover initial refusal and changes between input and
send, including false/null flags. Initial refusals have zero UI actions; changes
after input preserve the draft, prohibit send and remain UNKNOWN. Original v1
and pre-fix v2 red evidence are retained separately, not overwritten by green runs.
