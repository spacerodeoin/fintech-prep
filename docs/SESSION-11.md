# Session 11 — System Design Round

No code. This session ties the previous ten together under constraints that make the easy
answers wrong.

## How to run it

Answer **cold**, before re-reading anything. Write it out — 45 minutes, as if on a
whiteboard. Then bring it back and I'll review it the way a staff interviewer would, and
escalate.

Reading the rubric first ruins the exercise. It's below a divider for that reason.

---

## The prompt

> Design the payment flow for a UPI-first consumer app in India.
>
> 40 million installs. Median device: 4 GB RAM, Android 11, mid-range chipset. A large
> share of traffic is tier-2/3 cities on congested 4G that degrades to 2G-like latency at
> peak. Payments are ₹10 to ₹2,00,000. Peak is 8× baseline on the 1st of the month.
>
> Cover: the client architecture, what happens on the device versus the server, failure
> and recovery, security posture, and how you'd know it was working.

Assume the interviewer interrupts with these, in order, once you're ~15 minutes in:

1. *"A user pays ₹5,000. The app is killed by the OS mid-handoff. What does she see when
   she reopens it, and what has your backend done in the meantime?"*
2. *"Your PSP has a 40-minute partial outage — 30% of authorisations time out. Walk me
   through what your app does. Now what does your on-call see?"*
3. *"Compliance wants every rooted device blocked. Fraud wants it too. What do you say?"*
4. *"You have 200 ms of startup budget before the pay button must be tappable. What did you
   move off the critical path, and what did that cost you?"*

---
---

## Rubric — read only after you've answered

### What a mid-level answer looks like

Clean MVVM, Retrofit + OkHttp, Room for local state, a coroutine per call, retries with
backoff, pinning, biometric confirm. All correct, all necessary, and it describes a client
that works when things work.

### What moves it to senior

Explicit failure handling. Timeout ≠ failure. A reconciliation loop. Idempotency keys.
Offline queueing. Some articulation of what's on-device versus server-side.

### What moves it to staff

Five things, roughly in order of how rarely they come up unprompted:

**1. Naming the trust boundary before designing anything.** The client is a cache and a UX
surface. It never decides an outcome, never verifies its own integrity verdict, never
believes a deep-link callback. If your design has the app deciding anything financial, the
rest of the answer is decoration. (Sessions 5, 9)

**2. Making "unknown" a first-class state.** Not `success | failure` — `success | failure |
we-don't-know-yet`, with a reconciliation path out of the third. This is the single
highest-signal thing you can say in the first ten minutes, and it's the through-line of
Sessions 1, 2, 3 and 5. Most candidates get to it only when pushed.

**3. Durability ordering, stated as an invariant.** State and its side effect are written in
one transaction, before the network call. Say it as write-ahead ordering and explain what
crash-in-between costs you either way round. (Session 3)

**4. Coupling security choices to operational cost.** Pinning couples TLS rotation to your
app adoption curve. Blocking on integrity couples your availability to Google's. Hard-
blocking rooted devices costs you a measurable, nameable slice of real customers. A staff
answer prices these; a senior answer just lists the controls. (Sessions 4, 5)

**5. Choosing the health metric.** Crash-free rate is the wrong headline. Stuck-payment
rate, gated on volume, with declines excluded because a decline is an answer. (Session 10)

### Constraint-specific things the prompt is fishing for

**2G-like latency.** Standard-mode Play Integrity, not classic, because a cold token on the
critical path is seconds you don't have. Aggressive request coalescing. The outbox from
Session 3 becomes the primary path, not a fallback — you're designing offline-first and
treating connectivity as the exception.

**8× peak on the 1st.** Full jitter on every retry, honouring `Retry-After` as a floor. A
count-based alert threshold will page you all day; rate-based holds. Your own retry storm is
a plausible cause of the outage you're retrying through.

**₹10 to ₹2,00,000.** Every security response scales with amount. One policy for both ends
of that range is either unusable at the bottom or negligent at the top. (Sessions 5, 8)

**4 GB / Android 11 median.** StrongBox is not universal — say what happens on a device
without it, and note that "refuse to onboard" is the wrong answer. APK size matters for
install conversion in exactly this segment.

### Answers to the interruptions

**1 — App killed mid-handoff.** She reopens to a payment showing *"we're confirming this"*,
never "failed". On launch, `CrashRecovery` finds a non-terminal payment, and either an
outbox row exists (dispatch it) or none does (authoritative read). The backend has either
completed the authorisation or not; the client doesn't guess, it asks. The idempotency key
means the retry can't double-charge. If it's still unknown past the deadline, it escalates
to a human rather than resolving itself.

**2 — 40-minute partial PSP outage.** Timeouts become `Pending`, not `Failed`. Retries back
off with jitter and stop after the budget, handing to reconciliation — never to a failure
screen. The queue drains as the PSP recovers, gated by per-payment serialisation so nothing
reorders. On-call sees stuck-rate crossing warn then page, *not* a crash spike, and not a
decline spike (declines stay flat — the PSP isn't saying no, it's saying nothing). The
useful escalation is per-PSP rate, which is the extension the Session 10 brief asks about.

**3 — Block every rooted device.** Give them the number. X% of your 40M installs report no
device integrity, they skew to the segment you're trying to grow, and blocking them is a
permanent lockout with no in-app recovery. Counter-proposal: challenge rather than block,
scale by amount, and instrument it — measure the fraud rate *within* that cohort for a
quarter before deciding. If the data says block, block. The staff move is converting a
policy argument into a measurement.

**4 — 200 ms startup budget.** Off the critical path: Play Integrity (standard mode, warmed
in the background), pin-set validation (build-time, not runtime), Keystore key generation
(first-run, async), analytics init, and the full outbox scan (recover lazily, newest first).
What it costs: a warmed integrity token can be minutes old, which is exactly why Session 5
needs per-mode freshness bounds. Say that trade out loud — it's the detail that shows the
budget was actually reasoned about rather than asserted.

### Red flags an interviewer is listening for

- "The app checks if the device is rooted" — client-side verdicts are worthless
- "We show an error and let them retry" as the whole timeout story
- Money as `Double`, or ever
- Retrying a POST with no idempotency key
- "We pin the certificate" with no rotation plan
- Blocking on `UNEVALUATED` anything
- Trusting `status=SUCCESS` from a deep link

---

## Two more prompts, once you've done the first

**A. Design the refund flow.** Deliberately harder than it sounds: a refund is a new payment
object, not a state transition — Session 1 says so — and partial refunds against a split
settlement need Session 6's `allocate` with a designated remainder-absorber.

**B. Your PSP is being replaced with two PSPs, routed by instrument and amount.** What in
your design was implicitly single-PSP? (Retention windows, pin sets, health rates, and the
idempotency key scope, at minimum.)
