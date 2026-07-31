# Session 10 — Observability for Money

## Your task

`TelemetryPolicy.redact`, `sanitiseEvent`, and `evaluate` in `dev.prep.observability`.

22 tests red. Everything before must stay green.

```bash
cd ~/StudioProjects/fintech-prep && ./gradlew :payments-core:test
```

## Allowlist, not denylist

This is the one idea to take into an interview.

A denylist — "redact these known-bad keys" — is **fail-open**. The field nobody classified
sails through verbatim, and the field nobody classified is always the one added last week.
It leaks quietly, for months, into a third party's storage, and you find out during an audit.

An allowlist is fail-closed: an unclassified key is dropped by default and someone has to
consciously mark it safe. The cost is friction on every new field. The benefit is that the
failure mode is a missing log line rather than a disclosure notice.

Your Motive repo has exactly this shape in `NetworkLogObfuscator` — `piiResponseFields` is a
denylist, and the instruction file that guards it says so outright: *"fail-open: a PII field
that is not in the set is forwarded verbatim."* The tripwire there is a doc telling humans to
remember. Worth having a view on when that's the right trade and when it isn't.

`a misclassified new field is still dropped by the allowlist` is the defence-in-depth case:
someone marked a customer name `PUBLIC`, and the key gate catches it before the
classification gets a say.

## Four classes, three fates

| Class | Fate | Why |
|---|---|---|
| `PUBLIC` | verbatim | enum values, state names |
| `INTERNAL_ID` | verbatim | pseudonymous already; removing them destroys debuggability |
| `PII` | salted digest | correlation without identification |
| `CARDHOLDER` | dropped | a digest of a PAN is still derived from a PAN, and the log store stays in PCI scope |

The salt is not decoration. An **unsalted** hash of a phone number is not a redaction — the
space is ten digits and enumerable in seconds. `the salt changes the digest` is that test.

And `CARDHOLDER` gets no digest at all, because the compliance question isn't "can it be
reversed", it's "is this data present in your log store." The only safe amount is none.

## Alert on rate, not crashes

Crash-free rate is the wrong headline for a payments system. A payment stuck in `Pending`
forever crashes nothing — you can strand 2% of transactions and hold a 99.9% crash-free
session rate indefinitely.

Two subtleties the tests encode:

**Declines are not stuck.** A decline is an *answer*; the PSP said no. Alerting on it pages
you every payday when insufficient-funds declines spike, which is normal traffic.

**`StopAndReconcile` from Session 2 *is* stuck.** Retries gave up without an answer, which
is money in an unknown state — the same category as a `Pending` past its deadline. They sum
into one rate.

Volume gates the rate rather than replacing it: three stuck out of four is 75% and means
nothing at 3am.

## When you're green

- A support agent needs to find one customer's failed payment. Every identifier in your logs
  is digested. How do they do it, and what did you have to build?
- Your APM vendor's SDK captures screenshots on crash. What did you just have to do to the
  payment screen, and which session covered it?
- You want per-PSP stuck rates to spot one provider degrading. What breaks about the
  volume gate, and how do you fix it?
- Name the metric that would have caught Session 4's rotation tail before it became a VP
  conversation.
