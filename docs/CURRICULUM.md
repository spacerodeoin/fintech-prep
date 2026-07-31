# Fintech Android — Staff/Senior Prep Track

Target companies: PhonePe, CRED, Razorpay, Groww.
Format: build → break → interrogate. I write a spec plus a failing test suite; you
implement; I review as a staff interviewer, then escalate.

```bash
cd ~/StudioProjects/fintech-prep && ./gradlew :payments-core:test
```

Pure Kotlin/JVM — the whole suite runs in seconds, no emulator. Each session lives on its
own branch, `session-NN`, chained so each contains everything before it.

## Status

| # | Session | Branch | Tests | State |
|---|---|---|---|---|
| 1 | Payment state machines | `pre-session2` | 32 | ✅ done |
| 2 | Idempotent retries | `post-session2` | 38 | ✅ done |
| 3 | Offline payment sync | `session-03` | 52 | ✅ done |
| 4 | SSL pinning | `session-04` | 44 | ✅ done |
| 5 | Play Integrity | `session-05` | 38 | ✅ done |
| 6 | Money & correctness | `session-06` | 23 | 🔴 scaffolded |
| 7 | Keystore & key management | `session-07` | 16 | 🔴 scaffolded |
| 8 | Biometric auth | `session-08` | 15 | 🔴 scaffolded |
| 9 | PSP handoff boundary | `session-09` | 17 | 🔴 scaffolded |
| 10 | Observability for money | `session-10` | 22 | 🔴 scaffolded |
| 11 | System design round | `session-11` | — | 📄 prompt + rubric |

Sessions 1–5 are green (204 tests). Sessions 6–10 add 93 red ones. Session 11 is a design
round with no code.

## The through-line

One idea recurs in every session, in a different costume. **"Unknown" is not "bad."**

| Session | The unknown | Cost of folding it into failure |
|---|---|---|
| 1 | `PaymentState.Pending` | Show "failed" on a timeout; refund a payment that succeeded |
| 2 | `RetryDecision.StopAndReconcile` | Exhausted retries reported as a decline |
| 3 | `RecoveryAction.Reconcile` | Guess an outcome you don't have after a crash |
| 4 | An incomplete fleet snapshot | Green-light a rotation that bricks the tail |
| 5 | `DeviceIntegrity.Unevaluated` | A Google outage becomes a payments outage |
| 10 | Declines vs stuck | Page on-call every payday for normal traffic |

A second theme runs alongside it: **can this type express every correct answer?** Each
session has one deliberately planted model deficiency — a signature that cannot represent
something the caller needs. Finding it *before* implementing is the habit worth more than
any individual session.

## Sessions

**1 — Payment state machines.** A pure reducer with a three-way transition result
(`Valid` / `Ignored` / `Illegal`), sequence-gated against stale delivery and rank-gated
against semantically regressive events.

**2 — Idempotent retries.** Retry classification keyed on whether a failure *may have
landed*, idempotency key derivation scoped to `(payment, operation)`, and a server key
retention window measured with a monotonic clock.

**3 — Offline payment sync.** A durable outbox with per-payment serialisation, lease
reclamation, quarantine that poisons the payment rather than the queue, and a cold-start
recovery planner that checks the write-ahead invariant instead of repairing it.

**4 — SSL pinning.** SPKI pin computation, a pin-set validator whose every rule prevents
bricking your own installed base, and a rotation planner gating on app adoption rather than
certificate validity.

**5 — Play Integrity.** Token binding separated from risk policy, `Unevaluated` distinguished
from `Evaluated(empty)` at the type level, and a freshness bound derived from the request
mode rather than pinned to a constant.

**6 — Money & correctness.** Allocation that conserves every minor unit, rate application
where rounding is a required argument, currency as part of the value.

**7 — Keystore & key management.** Hardware backing versus what root actually gets you, and
the invalidation-on-new-biometric-enrolment rule that no amount of hardware substitutes for.

**8 — Biometric auth.** `AuthResult` sealed into `Unbound` and `Signed`, so the difference
between a callback an attacker owns and a signature only hardware can produce is carried by
the type.

**9 — PSP handoff boundary.** Handler selection keyed on signing certificate, impersonation
reported as an attack rather than a missing app, and a return-URL verdict named
`AcceptAsHint` so the type refuses to claim an outcome.

**10 — Observability for money.** Allowlist sanitisation that fails closed, salted
pseudonymisation for PII versus outright drop for cardholder data, alerting on stuck-payment
rate.

**11 — System design round.** A 45-minute prompt with scripted interruptions and a rubric,
tying all ten together under tier-2/3 latency, 8× monthly peak, and a ₹10–₹2,00,000 range.

## Not covered, worth knowing exists

KYC document capture and liveness; PCI-DSS scope reduction via tokenisation and network
tokens; RASP and anti-debug (and their limits); multi-account session integrity; silent push
as a reconciliation trigger; APK size and install conversion in low-end segments.
