package dev.prep.payments

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * This suite IS the spec. Read it top to bottom before writing a line of the reducer.
 * The groups are ordered by how often each one shows up as a real production incident.
 */
class PaymentReducerTest {

    private val id = PaymentId("pay_local_001")
    private val amount = Money(125_00)
    private val ref = PspRef("psp_txn_abc")

    /** A realistic wall clock. Small fake epochs hide absolute-vs-duration bugs. */
    private val now = 1_785_000_000_000L

    private fun payment(
        state: PaymentState,
        lastSeq: Seq? = null,
    ) = Payment(id = id, amount = amount, state = state, lastSeq = lastSeq)

    private fun reduce(state: PaymentState, event: PaymentEvent, lastSeq: Seq? = null) =
        PaymentReducer.reduce(payment(state, lastSeq), event)

    private fun valid(state: PaymentState, event: PaymentEvent, lastSeq: Seq? = null) =
        reduce(state, event, lastSeq).let {
            assertIs<TransitionResult.Valid>(it, "expected Valid but got $it")
            it
        }

    // ---------------------------------------------------------------- happy path

    @Nested
    inner class HappyPath {

        @Test
        fun `submit moves Created to Pending and asks the network layer to authorize`() {
            val r = valid(PaymentState.Created, PaymentEvent.Submit(now))

            assertIs<PaymentState.Pending>(r.newState)
            assertTrue(
                r.effects.contains(Effect.CallPspAuthorize(id, amount)),
                "submitting must request the network call; effects were ${r.effects}",
            )
        }

        @Test
        fun `psp acceptance moves Pending to Initiated and stops reconciliation`() {
            val r = valid(
                PaymentState.Pending(pspRef = null, sinceEpochMs = 0),
                PaymentEvent.PspAccepted(ref, Seq(1)),
            )

            assertEquals(PaymentState.Initiated(ref), r.newState)
            assertTrue(
                r.effects.contains(Effect.CancelPoll(id)),
                "leaving Pending must cancel the reconciliation poll; effects were ${r.effects}",
            )
        }

        @Test
        fun `required user action is surfaced as an effect`() {
            val action = UserAction.UpiCollectApproval("aditya@okhdfc")
            val r = valid(
                PaymentState.Initiated(ref),
                PaymentEvent.PspRequiresAction(ref, action, Seq(2)),
                lastSeq = Seq(1),
            )

            assertEquals(PaymentState.AwaitingUserAction(ref, action), r.newState)
            assertTrue(r.effects.contains(Effect.PresentUserAction(action)))
        }

        @Test
        fun `capture from authorized is terminal success and notifies exactly once`() {
            val r = valid(
                PaymentState.Authorized(ref),
                PaymentEvent.PspCaptured(ref, amount, Seq(5)),
                lastSeq = Seq(4),
            )

            assertEquals(PaymentState.Succeeded(ref, amount), r.newState)
            assertEquals(
                1,
                r.effects.count { it is Effect.NotifyTerminal },
                "terminal states must notify exactly once; effects were ${r.effects}",
            )
        }

        @Test
        fun `single message capture without prior authorize is allowed`() {
            // UPI and many wallets are one-shot: there is no separate authorize step.
            val r = valid(
                PaymentState.Initiated(ref),
                PaymentEvent.PspCaptured(ref, amount, Seq(2)),
                lastSeq = Seq(1),
            )
            assertEquals(PaymentState.Succeeded(ref, amount), r.newState)
        }
    }

    // ------------------------------------------------------- terminal absorption

    @Nested
    inner class TerminalStatesAbsorbEverything {

        @Test
        fun `a late decline after success is ignored not applied`() {
            // Real incident shape: capture webhook and a stale decline race.
            // If you apply this, you just told a paying customer their money vanished.
            val r = reduce(
                PaymentState.Succeeded(ref, amount),
                PaymentEvent.PspDeclined(ref, FailureReason.DECLINED_BY_ISSUER, Seq(99)),
                lastSeq = Seq(5),
            )
            assertIs<TransitionResult.Ignored>(r, "got $r")
        }

        @Test
        fun `a late success after failure is ignored`() {
            val r = reduce(
                PaymentState.Failed(ref, FailureReason.INSUFFICIENT_FUNDS),
                PaymentEvent.PspCaptured(ref, amount, Seq(99)),
                lastSeq = Seq(5),
            )
            assertIs<TransitionResult.Ignored>(r, "got $r")
        }

        @Test
        fun `replaying the exact same capture is ignored and emits no second notification`() {
            val r = reduce(
                PaymentState.Succeeded(ref, amount),
                PaymentEvent.PspCaptured(ref, amount, Seq(5)),
                lastSeq = Seq(5),
            )
            assertIs<TransitionResult.Ignored>(r, "duplicate webhook must be a no-op; got $r")
        }
    }

    // -------------------------------------------------------- out-of-order events

    @Nested
    inner class OutOfOrderDelivery {

        @Test
        fun `a lower sequence arriving after a higher one is dropped`() {
            val r = reduce(
                PaymentState.Authorized(ref),
                PaymentEvent.PspStillPending(ref, Seq(3)),
                lastSeq = Seq(7),
            )
            assertIs<TransitionResult.Ignored>(r, "stale seq must be dropped; got $r")
        }

        @Test
        fun `an equal sequence is dropped as a duplicate`() {
            val r = reduce(
                PaymentState.Initiated(ref),
                PaymentEvent.PspAccepted(ref, Seq(4)),
                lastSeq = Seq(4),
            )
            assertIs<TransitionResult.Ignored>(r, "got $r")
        }

        @Test
        fun `a higher sequence is applied`() {
            val r = valid(
                PaymentState.Initiated(ref),
                PaymentEvent.PspAuthorized(ref, Seq(5)),
                lastSeq = Seq(4),
            )
            assertEquals(PaymentState.Authorized(ref), r.newState)
        }

        @Test
        fun `locally originated events have no sequence and are never seq-filtered`() {
            // Submit / cancel / timers must work even when lastSeq is far ahead.
            val r = valid(PaymentState.Created, PaymentEvent.Submit(now), lastSeq = Seq(900))
            assertIs<PaymentState.Pending>(r.newState)
        }

        @Test
        fun `a still-pending poll never downgrades an already advanced state`() {
            // Poll result raced ahead of a webhook: seq is newer but the state is older.
            // Rank must protect us even when sequence says "apply this".
            val r = reduce(
                PaymentState.Authorized(ref),
                PaymentEvent.PspStillPending(ref, Seq(9)),
                lastSeq = Seq(4),
            )
            assertIs<TransitionResult.Ignored>(
                r,
                "a Pending notification must not walk back an Authorized payment; got $r",
            )
        }
    }

    // ------------------------------------------------------ timeout is not failure

    @Nested
    inner class TimeoutIsNotFailure {

        @Test
        fun `submit timeout produces Pending never Failed`() {
            val r = valid(
                PaymentState.Pending(pspRef = null, sinceEpochMs = 0),
                PaymentEvent.SubmitTimedOut(atEpochMs = 1_000),
            )
            assertIs<PaymentState.Pending>(
                r.newState,
                "a dead socket tells you nothing about the money; got ${r.newState}",
            )
        }

        @Test
        fun `entering Pending schedules a reconciliation poll`() {
            val r = valid(PaymentState.Created, PaymentEvent.Submit(now))
            assertTrue(
                r.effects.any { it is Effect.SchedulePoll },
                "a Pending payment nobody polls is lost money; effects were ${r.effects}",
            )
        }

        @Test
        fun `deadline elapsed while still pending escalates and does not fail the payment`() {
            val r = valid(
                PaymentState.Pending(ref, sinceEpochMs = 0),
                PaymentEvent.ReconciliationDeadlineElapsed(
                    atEpochMs = PaymentReducer.STUCK_THRESHOLD_MS + 1,
                ),
            )
            assertIs<PaymentState.Pending>(
                r.newState,
                "we still do not know the outcome, so the state cannot change",
            )
            assertTrue(
                r.effects.any { it is Effect.RaiseStuckPaymentAlert },
                "stuck money must page a human; effects were ${r.effects}",
            )
        }

        @Test
        fun `deadline elapsed before the threshold just keeps polling`() {
            val r = valid(
                PaymentState.Pending(ref, sinceEpochMs = 0),
                PaymentEvent.ReconciliationDeadlineElapsed(atEpochMs = 5_000),
            )
            assertTrue(r.effects.any { it is Effect.SchedulePoll })
            assertTrue(r.effects.none { it is Effect.RaiseStuckPaymentAlert })
        }

        @Test
        fun `a decline arriving while Pending is a real terminal failure`() {
            val r = valid(
                PaymentState.Pending(ref, sinceEpochMs = 0),
                PaymentEvent.PspDeclined(ref, FailureReason.INSUFFICIENT_FUNDS, Seq(3)),
            )
            assertEquals(PaymentState.Failed(ref, FailureReason.INSUFFICIENT_FUNDS), r.newState)
            assertTrue(r.effects.any { it is Effect.CancelPoll })
        }
    }

    // ------------------------------------------------------------ illegal, be loud

    @Nested
    inner class IllegalTransitions {

        @Test
        fun `cancelling after the money already left is illegal not ignored`() {
            // The UI should never have offered Cancel here. That is a bug worth alarming on.
            val r = reduce(PaymentState.Authorized(ref), PaymentEvent.UserCancelled(now))
            assertIs<TransitionResult.Illegal>(r, "got $r")
        }

        @Test
        fun `a capture arriving before we ever submitted is illegal`() {
            val r = reduce(PaymentState.Created, PaymentEvent.PspCaptured(ref, amount, Seq(1)))
            assertIs<TransitionResult.Illegal>(r, "got $r")
        }

        @Test
        fun `user cancel from Created is a legitimate terminal failure`() {
            val r = valid(PaymentState.Created, PaymentEvent.UserCancelled(now))
            assertEquals(PaymentState.Failed(null, FailureReason.USER_CANCELLED), r.newState)
        }
    }

    // ------------------------------------------------- regressions from the review

    @Nested
    inner class RegressionsFromReview {

        @Test
        fun `submit records the wall clock so stuck detection measures a duration`() {
            // The bug: sinceEpochMs hardcoded to 0 makes stuckFor == absolute epoch,
            // so every payment in production trips the alert on its first poll tick.
            val submitted = valid(PaymentState.Created, PaymentEvent.Submit(now))
            val pending = assertIs<PaymentState.Pending>(submitted.newState)
            assertEquals(now, pending.sinceEpochMs)

            // Feed the reducer its own output — 10s later must NOT be stuck.
            val tick = PaymentReducer.reduce(
                submitted.payment,
                PaymentEvent.ReconciliationDeadlineElapsed(atEpochMs = now + 10_000),
            )
            assertIs<TransitionResult.Valid>(tick)
            assertTrue(
                tick.effects.none { it is Effect.RaiseStuckPaymentAlert },
                "a 10s-old payment is not stuck; effects were ${tick.effects}",
            )
        }

        @Test
        fun `a deadline firing after the payment resolved is ignored not illegal`() {
            // CancelPoll is best-effort; a queued timer always races the webhook.
            val r = reduce(
                PaymentState.Authorized(ref),
                PaymentEvent.ReconciliationDeadlineElapsed(atEpochMs = now),
            )
            assertIs<TransitionResult.Ignored>(r, "timer races must not page on-call; got $r")
        }

        @Test
        fun `cancelling a live challenge keeps the payment pending for reconciliation`() {
            // The user dismissed the UPI PIN pad. The collect request is still live on
            // their bank app and can still be approved. Marking this Failed is how you
            // debit someone while showing them "cancelled".
            val r = valid(
                PaymentState.AwaitingUserAction(ref, UserAction.UpiCollectApproval("a@okhdfc")),
                PaymentEvent.UserCancelled(now),
            )
            val pending = assertIs<PaymentState.Pending>(r.newState)
            assertEquals(ref, pending.pspRef, "we must keep the reference to reconcile against")
            assertTrue(r.effects.any { it is Effect.SchedulePoll })
        }

        @Test
        fun `psp escalating the challenge type is applied despite equal rank`() {
            // OTP -> 3DS. Same state class, same rank, genuinely new instruction.
            // Dropping it strands the user on a screen that will never resolve.
            val threeDs = UserAction.ThreeDsChallenge("https://acs.example/challenge")
            val r = valid(
                PaymentState.AwaitingUserAction(ref, UserAction.OtpEntry("+91••••••1234")),
                PaymentEvent.PspRequiresAction(ref, threeDs, Seq(6)),
                lastSeq = Seq(5),
            )
            assertEquals(PaymentState.AwaitingUserAction(ref, threeDs), r.newState)
            assertTrue(r.effects.contains(Effect.PresentUserAction(threeDs)))
        }

        @Test
        fun `an identical repeated challenge is still a no-op`() {
            val action = UserAction.OtpEntry("+91••••••1234")
            val r = reduce(
                PaymentState.AwaitingUserAction(ref, action),
                PaymentEvent.PspRequiresAction(ref, action, Seq(6)),
                lastSeq = Seq(5),
            )
            assertIs<TransitionResult.Ignored>(r, "same payload must not re-present; got $r")
        }

        @Test
        fun `every psp event for a never-submitted payment is illegal`() {
            // Write-ahead ordering means Pending is persisted before the network call,
            // so the PSP cannot hold a ref to a payment still in Created. One rule for
            // all PSP events — not a per-event judgement call.
            val events = listOf(
                PaymentEvent.PspAccepted(ref, Seq(1)),
                PaymentEvent.PspAuthorized(ref, Seq(1)),
                PaymentEvent.PspCaptured(ref, amount, Seq(1)),
                PaymentEvent.PspDeclined(ref, FailureReason.RISK_REJECTED, Seq(1)),
                PaymentEvent.PspStillPending(ref, Seq(1)),
                PaymentEvent.PspRequiresAction(ref, UserAction.OtpEntry("x"), Seq(1)),
            )
            events.forEach { event ->
                assertIs<TransitionResult.Illegal>(
                    reduce(PaymentState.Created, event),
                    "PSP event $event on a Created payment must be Illegal",
                )
            }
        }

        @Test
        fun `a valid transition advances the sequence high water mark atomically`() {
            val r = valid(
                PaymentState.Initiated(ref),
                PaymentEvent.PspAuthorized(ref, Seq(5)),
                lastSeq = Seq(4),
            )
            assertEquals(Seq(5), r.payment.lastSeq, "state and seq must move together")
            assertEquals(PaymentState.Authorized(ref), r.payment.state)
        }

        @Test
        fun `a fresher sequence is recorded even when the transition is ignored`() {
            // The rank guard blocked the downgrade, but seq=9 is still the newest thing
            // the PSP has told us. Forget it and a later seq=5 sneaks past the gate.
            val ignored = reduce(
                PaymentState.Authorized(ref),
                PaymentEvent.PspStillPending(ref, Seq(9)),
                lastSeq = Seq(4),
            )
            assertIs<TransitionResult.Ignored>(ignored)
            assertEquals(Seq(9), ignored.payment.lastSeq)

            // Now prove the follow-on: an older event must be rejected by the gate.
            val stale = PaymentReducer.reduce(
                ignored.payment,
                PaymentEvent.PspCaptured(ref, amount, Seq(5)),
            )
            assertIs<TransitionResult.Ignored>(
                stale,
                "seq 5 is older than the recorded 9 and must not capture; got $stale",
            )
        }

        @Test
        fun `local events never advance the sequence high water mark`() {
            val r = valid(
                PaymentState.Pending(ref, sinceEpochMs = now),
                PaymentEvent.SubmitTimedOut(atEpochMs = now + 30_000),
                lastSeq = Seq(4),
            )
            assertEquals(Seq(4), r.payment.lastSeq, "the client is not the ordering authority")
        }
    }

    // --------------------------------------------------------- effect discipline

    @Nested
    inner class EffectDiscipline {

        @Test
        fun `no transition emits both a schedule and a cancel for the same payment`() {
            val cases = listOf(
                PaymentState.Created to PaymentEvent.Submit(now),
                PaymentState.Pending(null, 0) to PaymentEvent.PspAccepted(ref, Seq(1)),
                PaymentState.Pending(ref, 0) to
                    PaymentEvent.PspCaptured(ref, amount, Seq(2)),
            )
            cases.forEach { (state, event) ->
                val r = valid(state, event)
                val schedules = r.effects.count { it is Effect.SchedulePoll }
                val cancels = r.effects.count { it is Effect.CancelPoll }
                assertTrue(
                    schedules == 0 || cancels == 0,
                    "$state + $event emitted both schedule and cancel: ${r.effects}",
                )
            }
        }

        @Test
        fun `ignored transitions never emit effects`() {
            val r = reduce(
                PaymentState.Succeeded(ref, amount),
                PaymentEvent.PspCaptured(ref, amount, Seq(5)),
                lastSeq = Seq(5),
            )
            assertIs<TransitionResult.Ignored>(r)
            // Nothing to assert on effects — Ignored carries none by construction.
            // That is the point: the type makes the bug unrepresentable.
        }
    }
}
