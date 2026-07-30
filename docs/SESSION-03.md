# Session 3 — Offline Payment Sync

## Your task

Two pure functions:

- `OutboxScheduler.selectDispatchable(entries, nowMs, maxConcurrent)` in `outbox/OutboxScheduler.kt`
- `CrashRecovery.plan(payments, entries, nowMs)` in `outbox/CrashRecovery.kt`

34 tests red. Sessions 1 and 2's 70 must stay green.

```bash
cd ~/StudioProjects/fintech-prep && ./gradlew :payments-core:test
```

## The idea in one paragraph

A payment's state change and the side effect it authorises must be written in **one
transaction**. Persist the state first and enqueue second, and a crash in between loses
the effect forever — the payment sits in `Pending` with nothing on Earth about to send it.
Enqueue first and persist second, and a crash replays an effect the state machine never
authorised. The outbox is what makes "at-least-once delivery plus server-side dedup"
actually reachable from a device that can die at any instruction.

This is the session that pays off a debt from Session 1. The reducer treats a PSP event on
a `Created` payment as `Illegal` — and that is only defensible because write-ahead ordering
makes the combination impossible. `CrashRecovery` is where that invariant gets checked
against reality.

## The four ideas the tests drill

**1. One in-flight entry per payment.**
Two concurrent effects on one payment reorder against each other and the PSP sees a capture
before its authorize. Ordering is *per payment* — different payments run in parallel freely,
and forcing a global order would serialise your entire throughput onto one queue.

**2. Leases expire because dead workers cannot release them.**
The reclaiming worker has no way to learn whether the original attempt reached the PSP.
That is not a flaw to engineer around — it is the same unknowable from Session 2, and the
answer is the same: idempotent execution. A `LEASED` row with a null expiry is ambiguous,
and ambiguity fails closed.

**3. Quarantine poisons the payment, not the queue.**
A poison entry must not freeze unrelated payments — that is head-of-line blocking, and on a
shared queue it means one bad row stops everyone's money. But later effects for *its own*
payment must not proceed either, because they would act on a state the failed effect never
established. Both directions are tested.

**4. Corruption is reported, never repaired.**
`Created` plus a queued effect cannot happen if the write was atomic. When you see it, you
have found a broken invariant — and a reconciliation built on corrupt local state is worse
than no reconciliation at all. Do not quietly patch it into something plausible.

## The one that catches people

`a payment whose only entry is done must be reconciled`.

The effect executed and was acknowledged, yet the payment is still `Pending`. So the crash
landed *between* executing the effect and applying its result. The outbox row looks
perfectly healthy and the payment is stranded. Recovery has to key off the payment's state,
not the outbox's.

## When you're green

The escalation round, as usual. Where it goes:

- `selectDispatchable` returns entries, and the caller then writes leases. What happens
  between those two steps, and where have you seen this exact shape before?
- Your outbox has 4,000 rows after a week offline. The user opens the app on 2G. What does
  your scheduler do, and what *should* it do?
- `RaiseStuckPaymentAlert` is an outbox effect. The device was offline for six hours. How
  many alerts fire, and is that right?
- Reconciliation and the outbox both want to talk to the PSP about the same payment.
  Who wins?

One of the two signatures in this session cannot express something Session 2 requires.
Third time asking: find it before you implement around it.
