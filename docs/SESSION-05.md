# Session 5 — Play Integrity API

## Your task

Two pure functions in `dev.prep.integrity`:

- `TokenBinding.verify(verdict, context, nowMs)` — is this token about *this* request?
- `VerdictPolicy.evaluate(verdict, context)` — given an authentic token, what do we do?

28 tests red. Sessions 1–4's 166 must stay green.

```bash
cd ~/StudioProjects/fintech-prep && ./gradlew :payments-core:test
```

## Read this before anything else

**Everything in this package is server-side logic.** Play Integrity returns an opaque,
Google-signed token. Decoding and signature verification happen on your backend. The
Android app's entire job is: ask for a token, ferry the string.

A verdict the client parses and reports is a verdict the client can fabricate. If your
architecture has the app deciding "am I running on a rooted device?" and telling the server
the answer, you have written an elaborate way of asking an attacker whether they are an
attacker. This is the single most common way Play Integrity gets deployed uselessly, and
it's the first thing an interviewer will probe.

## The through-line

This is the fourth time this track has hit the same wall, and by now it should be familiar:

| Session | "Unknown" | The bug if you fold it into "bad" |
|---|---|---|
| 1 | `PaymentState.Pending` | Show "failed" on a network timeout; refund a payment that succeeded |
| 2 | `RetryDecision.StopAndReconcile` | Exhausted retries reported as a declined payment |
| 3 | `Reconcile` after a crash | Guess an outcome you don't have |
| 5 | `DeviceIntegrity.Unevaluated` | A Google outage becomes a total payments outage |

`Unevaluated` means Play could not answer — GMS outage, no network, exhausted quota, a
device with no Play services at all. **It must never produce `Block`.** And the users it
hits are disproportionately those on older devices and worse connectivity, which in an
Indian fintech context is precisely the segment you're trying to grow.

Contrast with `Evaluated(emptySet())`: Play *looked* and the device met nothing — rooted,
unlocked bootloader, uncertifiable. That's a real signal you may act on.

The raw JSON conflates these. An absent `deviceRecognitionVerdict` and an empty one both
deserialize to an empty list. `DeviceIntegrity` is a sealed type here specifically so the
confusion is unrepresentable rather than merely discouraged.

## Why binding and policy are separate functions

A nonce mismatch and a rooted device are not the same kind of fact. One is an attack in
progress; the other is a customer with an unlocked bootloader.

Run them through a single risk score and a replay attempt gets "challenged" while a rooted
enthusiast gets permanently refused — both wrong, in opposite directions. **Binding is a
yes/no gate. Policy is a judgement call, and only policy scales with what's at stake.**

The nonce carries the weight in stage one: it must be server-generated, single-use, and
bound to this specific request. A client-chosen nonce is no nonce — one captured token then
authorises every future payment.

## Scaling by stake

A weak signal on a ₹50 top-up and on a ₹1,00,000 transfer are not the same risk. A policy
returning one answer regardless of amount is either too strict to ship or too loose to
matter. The matrix the tests encode:

| Device signal | Small | Large |
|---|---|---|
| `STRONG` / `DEVICE` integrity | Allow | Allow |
| `BASIC` only | Allow | Challenge |
| `VIRTUAL` only (emulator) | Challenge | Block |
| `Evaluated(empty)` — rooted | Challenge | Block |
| `Unevaluated` | Allow | **Challenge, never Block** |
| App `UNRECOGNIZED_VERSION` | Block | Block |

`UNRECOGNIZED_VERSION` is the one hard block at any amount: something is running under your
package name that Play doesn't recognise — re-signed, patched, repackaged. There's no
benign reading of that.

## Hints

- Evaluate app recognition before device integrity; a repackaged APK outranks a perfect
  device verdict.
- `MEETS_STRONG_INTEGRITY` implies device integrity. A set containing both `DEVICE` and
  `VIRTUAL` is a real device.
- Licensing escalates, it doesn't decide. `UNEVALUATED` licensing is routine for free apps
  and treating it as risk would challenge most of your base.
- In `TokenBinding`, a negative age must not underflow into the staleness branch.

## When you're green

Escalation preview:

- Standard vs classic requests, quotas, and what a cold `requestIntegrityToken` costs you
  on the payment critical path.
- You block a device. The attacker factory-resets and gets a clean verdict. What did the
  block actually buy?
- Your fraud team wants to hard-block every rooted device. Give them the number that ends
  the argument.
- Play Integrity is unavailable in China and on Huawei devices. Your app ships there.

There is a model deficiency in this session, and it makes one of the constants in
`RequestContext` impossible to set correctly. Fifth time asking — you found one unprompted
last session, so the bar has moved: find it *before* you implement.
