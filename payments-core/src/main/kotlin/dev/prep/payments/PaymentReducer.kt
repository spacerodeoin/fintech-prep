package dev.prep.payments

/**
 * Pure function: (current payment, incoming event) -> outcome.
 *
 * Rules you must satisfy (the tests encode all of them):
 *
 *  1. Terminal states absorb everything. Never transition out of Succeeded/Failed.
 *  2. Out-of-order PSP events are dropped by sequence, not by arrival time.
 *  3. A duplicate event (same seq, or a lower-ranked state after a higher one) is
 *     Ignored — never Illegal.
 *  4. A network timeout produces Pending, never Failed.
 *  5. Entering Pending must schedule reconciliation; leaving it must cancel it.
 *  6. Reaching a terminal state must emit exactly one NotifyTerminal.
 *  7. Genuinely impossible transitions return Illegal so we can alarm on them.
 *
 * Keep this function free of I/O, clocks, and randomness. Everything time-dependent
 * arrives inside the event.
 */
object PaymentReducer {

    /** How long we keep polling a Pending payment before escalating. */
    const val STUCK_THRESHOLD_MS: Long = 3 * 60 * 1000

    /** Backoff for the first reconciliation poll. */
    const val FIRST_POLL_DELAY_MS: Long = 2_000

    fun reduce(payment: Payment, event: PaymentEvent): TransitionResult {
        val id = payment.id
        val state = payment.state
        val seq = event.seq

        // 1. Sequence gate. Ordering is decided by the PSP's monotonic seq, never by
        //    arrival time. Anything at or below the high-water mark is a stale replay.
        val last = payment.lastSeq
        if (seq != null && last != null && seq <= last) {
            return TransitionResult.Ignored(payment, "stale/duplicate seq ${seq.value} <= ${last.value}")
        }

        // 2. The event is fresher than anything we have seen, so the high-water mark
        //    advances *regardless of whether we act on it*. A rank-blocked event still
        //    tells us where the PSP's clock is; forgetting that would let a later,
        //    genuinely older event slip through the gate above.
        val base = if (seq != null) payment.copy(lastSeq = seq) else payment

        // 3. Terminal states absorb everything. A late or racing event after Succeeded
        //    or Failed is expected delivery, not a defect.
        if (state.isTerminal) {
            return TransitionResult.Ignored(base, "terminal ${state::class.simpleName} absorbs $event")
        }

        // 4. Created means nothing left the device. Write-ahead ordering guarantees
        //    Pending is persisted *before* the network call, so the PSP cannot hold a
        //    reference to a payment still sitting in Created. Any PSP event here is a
        //    genuine defect — a misrouted webhook or a paymentId collision.
        if (state is PaymentState.Created && seq != null) {
            return TransitionResult.Illegal(state, event)
        }

        return when (event) {
            is PaymentEvent.Submit -> when (state) {
                is PaymentState.Created -> TransitionResult.Valid(
                    base.copy(
                        state = PaymentState.Pending(pspRef = null, sinceEpochMs = event.atEpochMs),
                    ),
                    listOf(
                        Effect.CallPspAuthorize(id, payment.amount),
                        Effect.SchedulePoll(id, FIRST_POLL_DELAY_MS),
                    ),
                )
                else -> TransitionResult.Illegal(state, event)
            }

            is PaymentEvent.SubmitTimedOut -> when (state) {
                // A dead socket tells us nothing about the money. Stay Pending, keep
                // polling, and keep the original sinceEpochMs — the stuck clock starts
                // at submit, not at the timeout.
                is PaymentState.Pending -> TransitionResult.Valid(
                    base,
                    listOf(Effect.SchedulePoll(id, FIRST_POLL_DELAY_MS)),
                )
                else -> TransitionResult.Illegal(state, event)
            }

            is PaymentEvent.PspAccepted -> advance(
                base,
                PaymentState.Initiated(event.pspRef),
                cancelPollIfLeavingPending(id, state),
            )

            is PaymentEvent.PspRequiresAction -> advance(
                base,
                PaymentState.AwaitingUserAction(event.pspRef, event.action),
                listOf(Effect.PresentUserAction(event.action)) + cancelPollIfLeavingPending(id, state),
            )

            is PaymentEvent.PspAuthorized -> advance(
                base,
                PaymentState.Authorized(event.pspRef),
                cancelPollIfLeavingPending(id, state),
            )

            is PaymentEvent.PspCaptured -> terminal(
                id, base, PaymentState.Succeeded(event.pspRef, event.amount),
            )

            is PaymentEvent.PspDeclined -> terminal(
                id, base, PaymentState.Failed(event.pspRef, event.reason),
            )

            is PaymentEvent.PspStillPending -> when (state) {
                // Only meaningful while Pending. On any advanced state, rank forbids
                // walking backwards even though the seq is newer.
                is PaymentState.Pending -> TransitionResult.Valid(
                    base,
                    listOf(Effect.SchedulePoll(id, FIRST_POLL_DELAY_MS)),
                )
                else -> TransitionResult.Ignored(
                    base,
                    "still-pending cannot downgrade ${state::class.simpleName} (rank ${state.rank})",
                )
            }

            is PaymentEvent.UserCancelled -> when (state) {
                // Nothing left the device: this is a real, terminal, local failure.
                is PaymentState.Created -> terminal(
                    id, base, PaymentState.Failed(null, FailureReason.USER_CANCELLED),
                )

                // The PSP holds a live challenge. Walking away does not retract it —
                // the collect can still be approved on the payer's bank app. Degrade to
                // Pending and let reconciliation decide, or we debit a user while
                // showing them "cancelled".
                is PaymentState.Initiated,
                is PaymentState.AwaitingUserAction,
                -> TransitionResult.Valid(
                    base.copy(
                        state = PaymentState.Pending(
                            pspRef = state.pspRefOrNull(),
                            sinceEpochMs = event.atEpochMs,
                        ),
                    ),
                    listOf(Effect.SchedulePoll(id, FIRST_POLL_DELAY_MS)),
                )

                // Already reconciling — nothing to cancel.
                is PaymentState.Pending -> TransitionResult.Ignored(base, "already reconciling")

                // Funds are held. Releasing them is a void/refund call, not a state
                // transition on this payment. The UI should never have offered Cancel.
                is PaymentState.Authorized -> TransitionResult.Illegal(state, event)

                else -> TransitionResult.Illegal(state, event)
            }

            is PaymentEvent.ReconciliationDeadlineElapsed -> when (state) {
                is PaymentState.Pending -> {
                    val stuckForMs = event.atEpochMs - state.sinceEpochMs
                    if (stuckForMs > STUCK_THRESHOLD_MS) {
                        // We still do not know the outcome, so the state must not change.
                        TransitionResult.Valid(base, listOf(Effect.RaiseStuckPaymentAlert(id, stuckForMs)))
                    } else {
                        TransitionResult.Valid(base, listOf(Effect.SchedulePoll(id, FIRST_POLL_DELAY_MS)))
                    }
                }
                // CancelPoll is best-effort and timers race with webhooks: a deadline
                // firing after the payment already advanced is expected delivery.
                else -> TransitionResult.Ignored(base, "deadline raced a resolved payment")
            }
        }
    }

    private fun PaymentState.pspRefOrNull(): PspRef? = when (this) {
        is PaymentState.Initiated -> pspRef
        is PaymentState.AwaitingUserAction -> pspRef
        is PaymentState.Authorized -> pspRef
        is PaymentState.Pending -> pspRef
        is PaymentState.Succeeded -> pspRef
        is PaymentState.Failed -> pspRef
        PaymentState.Created -> null
    }

    /** Cancel the reconciliation poll only when we are actually leaving Pending. */
    private fun cancelPollIfLeavingPending(id: PaymentId, state: PaymentState): List<Effect> =
        if (state is PaymentState.Pending) listOf(Effect.CancelPoll(id)) else emptyList()

    /**
     * Apply a non-terminal transition, honouring the rank invariant: a lower-ranked
     * state may never overwrite a higher-ranked one.
     *
     * Equal rank is only a no-op when the payload is identical too. The PSP escalating
     * a challenge (OTP -> 3DS) keeps the same rank but is a real update; dropping it
     * strands the user on a screen that will never resolve.
     */
    private fun advance(
        base: Payment,
        target: PaymentState,
        effects: List<Effect>,
    ): TransitionResult {
        val current = base.state
        return when {
            target.rank < current.rank ->
                TransitionResult.Ignored(base, "rank downgrade: ${target.rank} < ${current.rank}")
            target == current ->
                TransitionResult.Ignored(base, "no-op duplicate at rank ${current.rank}")
            else -> TransitionResult.Valid(base.copy(state = target), effects)
        }
    }

    /** Reach a terminal state, cancelling any live poll and notifying exactly once. */
    private fun terminal(
        id: PaymentId,
        base: Payment,
        target: PaymentState,
    ): TransitionResult = TransitionResult.Valid(
        base.copy(state = target),
        buildList {
            addAll(cancelPollIfLeavingPending(id, base.state))
            add(Effect.NotifyTerminal(id, target))
        },
    )
}
