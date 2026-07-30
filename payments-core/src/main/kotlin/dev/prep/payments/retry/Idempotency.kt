package dev.prep.payments.retry

/**
 * The value sent as `Idempotency-Key`.
 *
 * Stable across every retry of one logical operation, and *different* for a genuinely new
 * one. Too narrow a key double-charges; too wide a key silently swallows a legitimate
 * second payment. Most implementations only defend the first.
 */
@JvmInline
value class IdempotencyKey(val value: String)

/**
 * Which mutating call the key is scoped to.
 *
 * A payment is not a single request. Scoping the key to the payment alone means the
 * capture reuses the authorize's key, and the server either replays the authorize
 * response — so you believe money moved when it did not — or rejects you for reusing a
 * key with different parameters. The first failure is worse because it is silent.
 */
enum class PaymentOperation(val slug: String) {
    AUTHORIZE("authorize"),
    CAPTURE("capture"),
    VOID("void"),
    REFUND("refund"),
}

/**
 * A reading of a monotonic clock — `SystemClock.elapsedRealtime()` on Android.
 *
 * Durations must never be derived from two wall-clock readings: an NTP correction, a
 * manual date change, or a bad RTC between the two readings makes the difference
 * meaningless, and it fails *open* (reports a smaller age than reality) in exactly the
 * case that matters.
 *
 * [bootId] is required because `elapsedRealtime` restarts at zero on reboot. Two stamps
 * from different boots are not on the same timeline and cannot be subtracted.
 */
data class MonotonicStamp(
    val bootId: String,
    val elapsedRealtimeMs: Long,
)

/** Both clocks, sampled together. */
data class Now(
    val epochMs: Long,
    val monotonic: MonotonicStamp,
)

/** What we know about how much longer the server will deduplicate our key. */
sealed interface KeyValidity {

    /**
     * The PSP told us when the key expires. Authoritative — retention is enforced on
     * *their* clock, so their number beats anything we measure locally.
     */
    data class ServerDeclared(val expiresAtEpochMs: Long) : KeyValidity

    /** No server signal. Fall back to measuring locally, monotonically. */
    data class LocallyMeasured(val firstAttempt: MonotonicStamp) : KeyValidity
}
