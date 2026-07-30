# Session 1 — Payment State Machines

## Your task

Implement `PaymentReducer.reduce(payment, event): TransitionResult` in
`payments-core/src/main/kotlin/dev/prep/payments/PaymentReducer.kt`.

23 tests are red. Make them green without editing the tests.

```bash
cd ~/StudioProjects/fintech-prep && ./gradlew :payments-core:test
```

## Read the model first

`Model.kt` encodes four design decisions I made deliberately. Understand *why* before you
start, because I will ask you to defend or attack each one:

1. **`Money` is a value class over `Long` minor units.** No `Double`, no `Float`.
2. **`PaymentState.rank`** — a total order over states. A lower rank may never overwrite a
   higher one, regardless of what the sequence number says.
3. **`Seq`** — PSP-stamped monotonic ordering, nullable on locally-originated events because
   the client is never the ordering authority.
4. **`TransitionResult` is three-way** — `Valid` / `Ignored` / `Illegal`. Most implementations
   have two. That conflation is the bug.

## The seven invariants

1. Terminal states (`Succeeded`, `Failed`) absorb every subsequent event.
2. Out-of-order PSP events are dropped by **sequence**, not arrival time.
3. Duplicates are `Ignored`, never `Illegal`. Webhooks are at-least-once by contract.
4. A network timeout produces `Pending`, **never** `Failed`.
5. Entering `Pending` schedules reconciliation; leaving it cancels reconciliation.
6. Reaching terminal emits exactly one `NotifyTerminal`.
7. Genuinely impossible transitions return `Illegal` so they can be alarmed on.

## Why rank AND sequence

This trips up most candidates, so here it is explicitly.

`Seq` protects against **stale delivery** — an old event arriving late.
`rank` protects against **semantically regressive** events that are legitimately new.

Concretely: your reconciliation poll fires at T=0 and is slow. A webhook at T=1 delivers
`PspAuthorized(seq=4)`. Your poll response finally lands at T=2 carrying `PspStillPending(seq=9)` —
a *higher* sequence, because the PSP stamped it when it replied, but a *semantically older*
truth. Sequence alone says "apply it" and you walk an authorized payment backwards into pending.

Two orthogonal guards. Both required. That's `OutOfOrderDelivery.a still-pending poll never
downgrades an already advanced state`.

## Hints if you get stuck

- Structure as: terminal check → sequence check → rank check → `when (state to event)`.
- Kotlin `when` over a `Pair` of sealed types is readable here; so is nested `when`.
- The seq guard must not run on events where `seq == null`.
- `Ignored` carries no effects by construction. Lean on that.

## When you're green

Tell me and I'll review it the way a staff interviewer would, then hit you with the escalation
round. A preview of where that goes:

- The PSP drops sequence numbers from their webhook payload next quarter. Now what?
- Your reducer is pure, but `Effect.CallPspAuthorize` is executed by something. What happens if
  the process dies between returning `Valid` and executing the effect?
- Two devices, same account, same payment. Both reduce independently. Reconcile them.
- Product wants partial capture (authorize ₹500, capture ₹380). What breaks?
