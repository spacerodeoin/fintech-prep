# Session 2 — Idempotent Retries

## Your task

Implement two things, both pure:

- `RetryPolicy.decide(outcome, ctx)` in `retry/RetryPolicy.kt`
- `IdempotencyKeyPolicy.keyFor(...)` and `isReplaySafe(...)` in `retry/IdempotencyKeyPolicy.kt`

27 tests are red. Session 1's 32 must stay green.

```bash
cd ~/StudioProjects/fintech-prep && ./gradlew :payments-core:test
```

## The one bit that matters

`RetryCause.mayHaveLanded`.

The client cannot distinguish "the request never arrived" from "the request executed and
the response was lost." A read timeout after the bytes are written is indistinguishable
from a connection that died before them. That ambiguity is permanent and no amount of
client-side care removes it.

But you *can* classify which failures are capable of that ambiguity. `CONNECT_TIMEOUT`
cannot — nothing was sent. `READ_TIMEOUT` can. `SERVER_ERROR_5XX` can, because a 500 is
routinely raised after the ledger write commits.

That single bit decides whether a retry is free or whether it charges someone twice.

## The three traps encoded in the tests

**1. Retrying what may have landed, without a key.**
`mayHaveLanded && !requestIsIdempotent` is the double-charge. Not a theoretical one — this
is the single most common way real payment clients lose money.

**2. Trusting idempotency past the server's retention window.**
Keys expire (24h is typical). A retry after expiry is a brand-new request as far as the
PSP is concerned, so "we're using an idempotency key" stops being true silently. Your
retry-and-reconcile window must live strictly inside the server's TTL, with margin for
clock skew, and it must fail closed when the clock runs backwards.

**3. Treating exhaustion as failure.**
Running out of retries tells you *nothing* about the money. `StopAndReconcile` and
`Terminal` are different outcomes and only `CallOutcome.Declined` may produce the latter.
Same bug as Session 1's "timeout means failed", one layer down — the test
`no network failure ever produces a Terminal decision` sweeps every cause to prove it.

## Evaluation order

The tests depend on this order:

1. `Success` → `Done`
2. `Declined` → `Terminal`
3. `Failed`:
   a. may-have-landed && non-idempotent → `StopAndReconcile`
   b. may-have-landed && outside retention → `StopAndReconcile`
   c. attempts exhausted → `StopAndReconcile`
   d. elapsed exhausted → `StopAndReconcile`
   e. else → `Retry`

Backoff after attempt index `n` is `min(baseDelayMs * 2^n, maxDelayMs)`, then `jitter(...)`.
A server `retryAfterMs` **replaces** that value — it is an instruction, not a floor.

Note `ctx.attempt` is the 0-based index of the attempt that just *finished*, so a retry is
permitted while `attempt + 1 < maxAttempts`.

## Where this joins Session 1

`RetryDecision` is the input to `PaymentEvent`:

| Decision | Event |
|---|---|
| `Done` | `PspAccepted` / `PspCaptured` |
| `Terminal` | `PspDeclined` |
| `StopAndReconcile` | `SubmitTimedOut` → stays `Pending`, poll takes over |
| `Retry` | no event — the executor sleeps and calls again |

`StopAndReconcile` mapping to `Pending` rather than `Failed` is the whole point of both
sessions. Session 3 makes that durable across process death.

## When you're green

Same drill: I review, then escalate. Where that goes:

- Full jitter spreads retries — but every handset still wakes on the same push. What else
  is synchronised, and what does that do to your PSP at 09:00 IST on salary day?
- `requestIsIdempotent` is a boolean you pass in. Who sets it, and what happens when the
  backend quietly stops honouring the header on one endpoint?
- The user force-quits during a `Retry` sleep. Where does the retry state live?
- Your PSP starts returning 200 with `{"status": "failed"}` in the body. Which of these
  types is now wrong?
