# Session 7 — Secure Local Storage & Key Management

## Your task

`KeySpecPolicy.validate(spec)` and `KeySpecPolicy.minimumBackingFor(purpose)` in
`dev.prep.keystore`.

19 tests red. Sessions 1–6's tests must stay green.

```bash
cd ~/StudioProjects/fintech-prep && ./gradlew :payments-core:test
```

## The frame

`KeyGenParameterSpec.Builder` has a dozen optional methods whose defaults are tuned for a
note-taking app. Every violation in this suite is a key that reads as correctly configured
in review and delivers materially less than its name implies.

## The one that hardware cannot fix

A transaction-signing key must invalidate on **new biometric enrolment**.

The attack: someone holding your unlocked phone enrols their own fingerprint. Every
subsequent payment is then signed by your StrongBox-backed, non-extractable,
user-authentication-required key — every property intact, wrong human behind it.

Hardware backing is completely orthogonal to this, which is exactly why it gets missed: the
key looks maximally protected on every axis you were thinking about. `strongbox backing does
not excuse it` is that test.

But note the counterpoint — `a token-at-rest key may survive enrolment`. A key protecting a
cached session token isn't authorising anything, and invalidating it on every enrolment
change logs users out for adding a fingerprint. Friction with no threat behind it. The
policy has to distinguish by *purpose*, not apply the strictest rule everywhere.

## What hardware backing actually buys

Root reads a software key — the material is gone, permanently, and can be used anywhere.
Root can only *ask* a TEE or StrongBox key to sign. That's temporary misuse of a key that
never leaves the device, versus theft of a key that now exists on the attacker's laptop.
Different blast radius, different incident response.

StrongBox is a discrete secure element with its own CPU; TEE shares the main SoC. Not every
device has StrongBox, which is a real deployment question the tests don't cover — see below.

## The other two

**Auth validity windows.** `setUserAuthenticationValidityDurationSeconds(300)` means
"authenticated five minutes ago" counts as "present now". Whoever is holding the unlocked
phone inside that window can spend. Zero is strictest; the tests allow a small window
because a legitimate flow may sign twice in succession.

**Backup.** A key restorable onto another device binds nothing, whatever its alias claims.

## When you're green

- StrongBox isn't on every device. Your policy demands it for transaction signing. What
  happens on a device without it — and what's the wrong answer?
- `setUnlockedDeviceRequired`, `setUserAuthenticationParameters` with
  `AUTH_BIOMETRIC_STRONG` vs `AUTH_DEVICE_CREDENTIAL` — which does your policy implicitly
  assume, and what breaks if the user only has a PIN?
- Key attestation lets your server verify the key really is hardware-backed. Where does that
  fit against Session 5's integrity verdict, and which do you trust more?
- The user reinstalls the app. Every key is gone. Design the recovery flow without
  reintroducing the backup violation.

Model deficiency, seventh time — this one becomes obvious the moment you think about a
device that doesn't have the hardware your policy requires.
