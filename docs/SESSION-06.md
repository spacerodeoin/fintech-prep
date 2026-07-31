# Session 6 — Money & Correctness

## Your task

Three functions in `dev.prep.money.MoneyMath`: `allocate`, `applyRate`, `add`.

23 tests red. Sessions 1–5's 204 must stay green.

```bash
cd ~/StudioProjects/fintech-prep && ./gradlew :payments-core:test
```

## Why this is round-one material

`Double` for money is an instant no-hire signal, and everyone knows to avoid it. What
separates a senior answer from a staff one is the two things *underneath* that rule:

**Conservation.** Split ₹100 three ways. ₹33.33 each leaves a paise on the floor; ₹33.34
each conjures one from nowhere. Both break the ledger, and the second is worse — your books
now credit money that was never debited. The invariant is absolute: parts sum to the total,
exactly, always. `conservation holds across many awkward totals` sweeps a range to prove it,
because getting one example right is easy and getting the boundary right is not.

**Rounding is a policy, not a default.** Which mode you pick decides who absorbs the
fraction of a paise. Round fees HALF_UP and it quietly favours you; round refunds HALF_UP
and it favours you again. Auditors find the pattern before you do. That's why `applyRate`
has no default rounding argument — the caller must state whose money it is.

HALF_EVEN is the banking default precisely because it's unbiased over a population.
`half even breaks ties toward the even neighbour` shows the divergence: 50% of 1 minor unit
is 0.5 exactly, and HALF_UP says 1 while HALF_EVEN says 0.

## Three details worth internalising

**Minor-unit digits vary.** JPY has none, KWD has three. Any `/ 100` hard-coded anywhere is
a bug you ship to one market and find in another.

**Rates are basis points, not doubles.** Writing 2.35% as a `Double` reintroduces exactly
the representation error minor units exist to eliminate.

**Currency is part of the value, not metadata.** `add` across currencies isn't arithmetic —
it's a missing FX conversion, and the number it would produce looks entirely plausible.

## Hints

- Floor each part first, then distribute the remainder one minor unit at a time to the
  earliest ratios. Deterministic, and conservation falls out by construction.
- Watch for overflow in `minorUnits * ratio` before dividing.
- HALF_EVEN needs the remainder *and* the parity of the truncated quotient.
- `Rounding.DOWN`/`UP` are toward and away from zero, which for non-negative amounts means
  floor and ceiling.

## When you're green

- Your PSP settles in USD, you ledger in INR, and the FX rate moves between authorisation
  and capture. Where does the difference live, and who owns it?
- A merchant's fee is 2.35% with a ₹2 minimum and ₹50 cap. Compose that from `applyRate`
  without introducing a rounding bias.
- You need to split a refund across three original payment methods. What's different from
  `allocate`, and why can't you reuse it directly?

There's a model deficiency here, and it shows up the moment a fee calculation has more than
one step. Sixth time asking.
