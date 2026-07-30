package dev.prep.payments

/**
 * Money as minor units (paise / cents). Never, ever use Double for money.
 */
@JvmInline
value class Money(val minorUnits: Long) {
    init {
        require(minorUnits >= 0) { "Money cannot be negative: $minorUnits" }
    }

    operator fun plus(other: Money) = Money(minorUnits + other.minorUnits)
    override fun toString() = "₹${minorUnits / 100}.${(minorUnits % 100).toString().padStart(2, '0')}"
}

/** Client-generated, stable across retries. The idempotency key. */
@JvmInline
value class PaymentId(val value: String)

/** PSP-assigned reference. Only exists once the PSP has acknowledged the payment. */
@JvmInline
value class PspRef(val value: String)

/**
 * Monotonic ordering token. The PSP stamps every state notification with an increasing
 * sequence for a given payment. Used to reject out-of-order delivery.
 *
 * In the real world this is a webhook `event_id` ordering, a `version` column, or an
 * `updated_at` high-water mark. Never trust wall-clock arrival order.
 */
@JvmInline
value class Seq(val value: Long) : Comparable<Seq> {
    override fun compareTo(other: Seq) = value.compareTo(other.value)
}

enum class FailureReason {
    INSUFFICIENT_FUNDS,
    DECLINED_BY_ISSUER,
    RISK_REJECTED,
    USER_CANCELLED,
    EXPIRED,
    /** PSP returned a hard error we can't classify. Terminal. */
    UNKNOWN_TERMINAL,
}

/** What the user must do out-of-band before the payment can proceed. */
sealed interface UserAction {
    data class ThreeDsChallenge(val url: String) : UserAction
    data class UpiCollectApproval(val vpa: String) : UserAction
    data class OtpEntry(val maskedPhone: String) : UserAction
}

/**
 * The payment lifecycle.
 *
 * INVARIANT: [isTerminal] states never transition again. A refund is a *new* payment
 * object, not a transition on this one.
 *
 * [rank] exists so that out-of-order PSP notifications can be resolved without relying
 * on arrival order. A lower-ranked state may never overwrite a higher-ranked one.
 */
sealed interface PaymentState {
    val rank: Int
    val isTerminal: Boolean get() = false

    /** Local intent exists. Nothing has left the device. */
    data object Created : PaymentState {
        override val rank = 0
    }

    /**
     * We attempted to submit and do NOT know the outcome. Network died, or PSP said
     * "processing". This is the most important state in any payment system: it is
     * NOT a failure, and the UI must never render it as one.
     */
    data class Pending(val pspRef: PspRef?, val sinceEpochMs: Long) : PaymentState {
        override val rank = 1
    }

    /** PSP acknowledged and is processing. We have a reference. */
    data class Initiated(val pspRef: PspRef) : PaymentState {
        override val rank = 2
    }

    /** Blocked on the user: 3DS page, UPI PIN, OTP. */
    data class AwaitingUserAction(val pspRef: PspRef, val action: UserAction) : PaymentState {
        override val rank = 3
    }

    /** Funds held on the instrument but not yet moved. Card-style two-phase. */
    data class Authorized(val pspRef: PspRef) : PaymentState {
        override val rank = 4
    }

    /** Terminal success. Money has moved. */
    data class Succeeded(val pspRef: PspRef, val capturedAmount: Money) : PaymentState {
        override val rank = 100
        override val isTerminal = true
    }

    /** Terminal failure. Money has NOT moved. */
    data class Failed(val pspRef: PspRef?, val reason: FailureReason) : PaymentState {
        override val rank = 100
        override val isTerminal = true
    }
}

/**
 * Inputs to the state machine.
 *
 * [seq] is null for locally-originated events (user taps, timers) because the client
 * is never the ordering authority. PSP-originated events always carry one.
 */
sealed interface PaymentEvent {
    val seq: Seq?

    /**
     * User confirmed. Hand off to the network layer.
     *
     * Carries the wall clock because the reducer is pure: it has no clock of its own, and
     * the [PaymentState.Pending] it produces needs a real origin timestamp for stuck
     * detection to be a *duration* rather than an absolute epoch value.
     */
    data class Submit(val atEpochMs: Long) : PaymentEvent {
        override val seq: Seq? = null
    }

    /** Request left the device but no usable response came back. */
    data class SubmitTimedOut(val atEpochMs: Long) : PaymentEvent {
        override val seq: Seq? = null
    }

    data class PspAccepted(val pspRef: PspRef, override val seq: Seq) : PaymentEvent

    data class PspRequiresAction(
        val pspRef: PspRef,
        val action: UserAction,
        override val seq: Seq,
    ) : PaymentEvent

    data class PspAuthorized(val pspRef: PspRef, override val seq: Seq) : PaymentEvent

    data class PspCaptured(
        val pspRef: PspRef,
        val amount: Money,
        override val seq: Seq,
    ) : PaymentEvent

    data class PspDeclined(
        val pspRef: PspRef?,
        val reason: FailureReason,
        override val seq: Seq,
    ) : PaymentEvent

    /** Reconciliation poll came back saying "still working on it". */
    data class PspStillPending(val pspRef: PspRef, override val seq: Seq) : PaymentEvent

    /**
     * User backed out — closed the 3DS sheet, dismissed the UPI PIN pad, killed the app.
     *
     * Only means "payment failed" before anything left the device. Once the PSP holds a
     * live challenge, the user walking away does not retract it: the collect request can
     * still be approved out-of-band, so this degrades to [PaymentState.Pending].
     */
    data class UserCancelled(val atEpochMs: Long) : PaymentEvent {
        override val seq: Seq? = null
    }

    /** Local TTL expired while Pending. Does NOT mean the payment failed. */
    data class ReconciliationDeadlineElapsed(val atEpochMs: Long) : PaymentEvent {
        override val seq: Seq? = null
    }
}

/**
 * Side effects the machine *requests*. The reducer stays pure; an executor performs these.
 * Keeping effects as data is what makes the whole lifecycle unit-testable without mocks.
 */
sealed interface Effect {
    data class CallPspAuthorize(val paymentId: PaymentId, val amount: Money) : Effect
    data class SchedulePoll(val paymentId: PaymentId, val delayMs: Long) : Effect
    data class CancelPoll(val paymentId: PaymentId) : Effect
    data class PresentUserAction(val action: UserAction) : Effect
    data class NotifyTerminal(val paymentId: PaymentId, val state: PaymentState) : Effect
    /** Escalate to a human / on-call. Money may be stuck. */
    data class RaiseStuckPaymentAlert(val paymentId: PaymentId, val stuckForMs: Long) : Effect
}

/**
 * The three-way outcome. Most implementations only have two (valid / invalid) and that
 * conflation is a real production bug: a duplicate webhook is *expected* and must be
 * silently absorbed, whereas an genuinely impossible transition is a code defect that
 * must be alarmed on.
 */
sealed interface TransitionResult {

    /**
     * Both non-[Illegal] outcomes carry the snapshot to persist.
     *
     * This is deliberate: the sequence high-water mark must advance atomically with the
     * state, and an *ignored* event can still be the freshest thing the PSP has told us.
     * Returning a bare state would push that coupling onto every call site, where a
     * crash between the two writes silently disables replay protection.
     */
    sealed interface Persistable : TransitionResult {
        val payment: Payment
    }

    data class Valid(
        override val payment: Payment,
        val effects: List<Effect> = emptyList(),
    ) : Persistable {
        val newState: PaymentState get() = payment.state
    }

    /** Expected no-op: duplicate delivery, stale sequence, replay after terminal. */
    data class Ignored(
        override val payment: Payment,
        val reason: String,
    ) : Persistable

    /** Impossible given the current state. A bug. Must be loud. */
    data class Illegal(val from: PaymentState, val event: PaymentEvent) : TransitionResult
}

/** Snapshot persisted to disk. [lastSeq] is what makes replay safe across process death. */
data class Payment(
    val id: PaymentId,
    val amount: Money,
    val state: PaymentState,
    val lastSeq: Seq?,
)
