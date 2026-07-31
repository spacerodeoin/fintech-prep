# Session 9 — The PSP Handoff Boundary

## Your task

`HandoffPolicy.choose(resolved, trusted)` and `HandoffPolicy.verifyReturnUrl(...)` in
`dev.prep.handoff`.

17 tests red. Everything before must stay green.

```bash
cd ~/StudioProjects/fintech-prep && ./gradlew :payments-core:test
```

## Why this session matters more than the crypto ones

Most real-world Android payment exploits don't break TLS or Keystore. They live in the four
lines that pick an Activity.

Anyone can publish an app declaring an intent filter for `upi://pay`. On a sideloaded
device, anyone can publish one *named* `com.phonepe.app`. A resolver that matches on package
name sends the payment to whoever registered the filter — and the user sees a plausible
payment screen, enters a real PIN, and authorises a real transfer to the wrong VPA.

## The three rules

**Identity is the signing certificate.** SHA-256 of the cert the APK was signed with, which
Play holds immutable for the lifetime of a package. Package name is a label anyone can
claim.

Note `signingCertSha256` is a `Set`. Play App Signing key rotation exists, and a
single-value check breaks on the day your PSP rotates — for every user simultaneously.

**A trusted package name with the wrong signature is an attack, not a missing app.**
Returning "no handler found" hides an active impersonation attempt and sends the user off to
install the attacker's app from wherever they found the first one. `an impostor alongside
genuine apps is still reported` — silently filtering it means nobody ever learns.

**Launch explicitly.** Resolve, verify, *then* set the component. An implicit intent
re-resolves at launch time and can land somewhere you never checked.

## The callback lies

Read the type name: `AcceptAsHint`. A deep link carrying `status=SUCCESS` means the user's
browser said so. It is attacker-controllable input, and treating it as an outcome is how you
mark a payment successful that never happened.

Structural verification is necessary and nowhere near sufficient — scheme, host, and nonce
prove the callback came back to *you*, not that money moved. The outcome comes from your
server, via the reconciliation loop you built in Session 3.

`a failure status still verifies structurally` encodes that separation: provenance and
outcome are different questions.

## Two traps

`scheme comparison is case insensitive` — Android lowercases scheme and host during intent
matching. A case-sensitive `==` rejects valid callbacks from some PSPs.

`a system app claiming a trusted package still needs the right signature` — preinstalled is
not genuine. OEM images ship all sorts of things.

## When you're green

- `FLAG_SECURE` on the payment screen: what does it stop, and what does it not?
- Tapjacking — an overlay drawn over your confirm button while the touch lands on yours.
  What's the defence, and which Android version changed it?
- 3DS in a `WebView` versus a Custom Tab. Name the specific capability a `WebView` gives an
  attacker who has compromised your app.
- The user backgrounds your app mid-handoff and the PSP never returns. You built the answer
  in Sessions 1 and 3 — say which states and which mechanism.
