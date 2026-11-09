# 503 post-navigation verification timing

Candidate follows real command `3a5ff453-5077-462b-84a3-97b3688be18d`
on 43a4ca3. It failed at profile-drawer-name with QueryWindowRejected; the
post-failure page was the own profile card. This proves navigation took effect,
not which individual observation rejected. Private evidence stays outside Git
in zcode-503-live-43a4ca3-20261109.

The guard's accepted click/Back immediately observed the destination, before the
executor's next 800 ms pacing step. Only the normal CommandRunner 503 path now
opts into a fixed 800 ms delay inside the guard after an accepted navigation and
before that same observation. Existing step waits remain (additional latency is
intentional). There is no polling, alternate root, selector change, retry, extra
Back, or identity inference. Non-503 guards, scrolling and text input are unchanged.

Pre-action node reacquisition and ownership/visibility/enabled checks remain.
The same post-action observation and runner checks still reject null, ambiguous,
unfocused or foreign windows. An interrupted/throwing wait fails closed with the
original redacted latch. A pause during waiting is honored at the next step
boundary, before reading or publishing any profile data. The executor retains its
single Back bound and all seven field checks; phone remains unobserved/empty and
sumInfo remains the explicitly derived compatibility field.

Focused regressions must cover the actual runner opt-in, transient window
replacement, persistent loss, stale nodes, rejected actions, exceptions, closure,
interruption, pause, one Back, and unchanged 502 behavior. These are offline timing
checks, not physical-device acceptance. A new real 503 requires the final reviewed
APK, preserved pairing, verified online state and a new one-submit guard. Never
resend the previous failed command. 203 remains closed; no robot is bound.
