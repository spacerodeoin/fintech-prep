# Fintech Android — Staff/Senior Prep Track

Target companies: PhonePe, CRED, Razorpay, Groww.
Format: build → break → interrogate. You implement, I review as a staff interviewer, then escalate.

## Your five topics, sequenced

The order is deliberate. 1–3 compose into one working system; 4–5 are the security envelope
around it. Doing pinning first would be learning the lock before you have a door.

| # | Session | What you build | Core interview trap |
|---|---|---|---|
| 1 | **Payment state machines** | Pure reducer: 8 states, 10 events, 3-way transition result | "Timeout means failed" — it doesn't, and that conflation is a real refund incident |
| 2 | **Idempotent retries** | Idempotency key store, retry policy, safe-to-retry classification | Retrying a non-idempotent POST; keys scoped wrong so a legit re-payment is swallowed |
| 3 | **Offline payment sync** | Durable outbox, write-ahead ordering, reconciliation loop | Persisting *after* the network call; losing money on process death |
| 4 | **SSL pinning** | OkHttp `CertificatePinner` + NSC, rotation strategy, backup pins | Pinning a leaf cert with no backup → you brick every installed app on rotation |
| 5 | **Play Integrity API** | Verdict wrapper, server-side verification, degradation policy | Trusting the client-side verdict; hard-blocking on `UNEVALUATED` and killing legit users |

## What I'm adding (you didn't list these, they come up constantly)

**Session 6 — Money & correctness**
Minor units vs `BigDecimal`, banker's rounding, currency mismatch, split/settlement arithmetic.
Already partly baked into `Money` in Session 1. *Why:* CRED and Razorpay both probe this in
round 1 and `Double` is an instant no-hire signal.

**Session 7 — Secure local storage & key management**
Android Keystore, hardware-backed vs StrongBox, `EncryptedSharedPreferences`, key invalidation
on biometric enrollment change, what happens on backup/restore.

**Session 8 — Biometric auth done right**
`BiometricPrompt` with `CryptoObject` binding. *The trap:* an auth callback you don't
cryptographically bind is spoofable via Frida — "auth succeeded" is a boolean an attacker owns.

**Session 9 — The PSP handoff boundary**
UPI intent resolution, deep-link hijacking, Custom Tabs vs `WebView` for 3DS, `FLAG_SECURE`,
tapjacking/overlay defence. This is where most real Android payment exploits actually live.

**Session 10 — Observability for money**
What you may and may not log (PCI/PII), correlation IDs across client→PSP→ledger, alerting on
stuck-payment rate rather than crash rate.

**Session 11 — System design rounds**
"Design PhonePe's payment flow for a 2G network in tier-3 India." Ties every session together
under latency, battery, and app-size constraints.

## Running the sandbox

```bash
cd ~/StudioProjects/fintech-prep && ./gradlew :payments-core:test
```

Pure Kotlin/JVM — no emulator, tests run in seconds. Android-specific modules
(Keystore, Integrity, pinning) get added in their sessions.
