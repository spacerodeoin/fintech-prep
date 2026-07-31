package dev.prep.observability

/**
 * What may be logged, and when to wake someone up.
 *
 * ## Allowlist, not denylist
 *
 * A denylist — "redact these known-bad keys" — is **fail-open**: the field nobody
 * classified sails through verbatim, and the field nobody classified is always the one
 * added last week. This is the single most common way payment apps leak PII into an APM
 * vendor, and it leaks quietly, for months, into a third party's storage.
 *
 * An allowlist is fail-closed: an unclassified field is redacted by default and someone
 * has to consciously mark it safe. The cost is friction on every new field; the benefit is
 * that the failure mode is a missing log line instead of a disclosure notice.
 *
 * ## Rate over count
 *
 * Alerting on stuck-payment *count* pages you on Diwali because volume tripled. Alerting on
 * *rate* holds across traffic, which is what makes it comparable week to week — but a rate
 * over a tiny denominator is noise, so volume gates the rate rather than replacing it.
 */
object TelemetryPolicy {

    /** Below this, a rate in the window is not evidence of anything. */
    const val MIN_VOLUME_FOR_RATE = 50

    /** Stuck-payment rate that warrants a dashboard and a ticket. */
    const val WARN_STUCK_RATE = 0.005

    /** Stuck-payment rate that warrants waking someone. */
    const val PAGE_STUCK_RATE = 0.02

    /**
     * Decide how one field may appear.
     *
     * Unknown classification is not a parameter here — [TelemetryField] forces a decision
     * at construction. What this function decides is what each *class* becomes.
     */
    fun redact(field: TelemetryField, salt: String): Redaction {
        TODO("Session 10: implement me")
    }

    /**
     * Filter a whole event, dropping keys that are not on the allowlist entirely.
     *
     * The allowlist is over **keys**, applied before classification: a field whose key
     * nobody has reviewed does not get to argue about its own classification.
     */
    fun sanitiseEvent(
        fields: List<TelemetryField>,
        allowedKeys: Set<String>,
        salt: String,
    ): Map<String, String> {
        TODO("Session 10: implement me")
    }

    fun evaluate(window: PaymentHealthWindow): AlertDecision {
        TODO("Session 10: implement me")
    }
}
