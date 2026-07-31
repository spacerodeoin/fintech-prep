# Session 8 — Biometric Auth Done Right

## Your task

`AuthPolicy.evaluate(result, challenge, verifier)` in `dev.prep.biometric`.

16 tests red. Everything before must stay green.

```bash
cd ~/StudioProjects/fintech-prep && ./gradlew :payments-core:test
```

## The entire session in one distinction

```kotlin
sealed interface AuthResult {
    data class Unbound(val authenticator: Authenticator) : AuthResult
    data class Signed(..., val challenge: ByteArray, val signature: ByteArray, ...) : AuthResult
}
```

`Unbound` is what `onAuthenticationSucceeded` gives you when the prompt was started
**without** a `CryptoObject`. It is a callback firing — a control-flow event inside a
process the attacker controls. Hooking it to invoke unconditionally is a one-line Frida
script, and there is nothing to check afterwards because nothing was produced.

`Signed` is what you get when the prompt wraps a Keystore private key. The hardware releases
the key only on successful strong authentication, and the output is a signature over a
server-issued challenge. Frida can still make the callback fire; it cannot make the hardware
sign, and **the server verifies the signature, not the callback**.

The difference isn't "more secure". One is verifiable off-device and the other is not
verifiable at all.

## The corollary that catches people

`BIOMETRIC_WEAK` **cannot** be used with a `CryptoObject`. The framework refuses to release
a key for it — 2D face unlock and older optical readers have spoof-acceptance rates Android
won't vouch for.

So "we accept weak biometrics for small payments" is not a risk trade-off. It's a decision
to have no cryptographic proof at all, dressed up as one. A `Signed` result claiming
`BIOMETRIC_WEAK` cannot occur honestly, which makes it evidence of fabrication.

`DEVICE_CREDENTIAL` — PIN, pattern, password — *can* sign, and it's the fallback for users
with no enrolled biometric. Rejecting it locks out a real population for no security gain.

## Where this runs

Server-side. The signature is verified where the public key lives. A client that verifies
its own signature and reports a boolean has rebuilt `Unbound` with extra steps.

`SignatureVerifier` is injected rather than implemented — the real one is `Signature.verify`
against the attested public key. Note the shape: the policy *depends* on verification rather
than assuming it, which is what stops an unverified result reaching a decision.

## Two traps in the tests

`the challenge is compared by content not identity` — `ByteArray` equality in Kotlin is
reference equality. `==` on the challenge compiles, passes your happy-path test, and rejects
every real authentication.

`the key alias mismatch is checked before the verifier is trusted` — defence in depth. A
verifier that returns `true` for everything must not turn a wrong-key result into an
acceptance.

## When you're green

- Your server issues the challenge. What binds it to *this* payment rather than any payment,
  and what stops it being replayed?
- The user's key was invalidated by a new biometric enrolment (Session 7). The signing call
  throws `KeyPermanentlyInvalidatedException`. What does the user see, and what does your
  fraud team see?
- `setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)` — what happens on a
  device with a strong sensor whose owner has no PIN set?
- Attestation proves the key is hardware-backed. Session 5's verdict proves the app is
  genuine. A device passes one and fails the other. Which do you act on?
