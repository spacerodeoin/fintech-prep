package dev.prep.observability

/**
 * How a field may appear in telemetry.
 *
 * The classification exists because "don't log PII" is not implementable advice. Someone
 * has to decide, per field, and the decision has to live somewhere a reviewer can see it.
 */
enum class FieldClass {
    /** Safe verbatim: enum values, our own state names, boolean flags. */
    PUBLIC,

    /**
     * Pseudonymous identifiers — payment id, our internal driver id. Not PII on their own,
     * and removing them destroys your ability to debug a specific failure. Keep them.
     */
    INTERNAL_ID,

    /**
     * Directly identifies a person or their instrument: name, VPA, phone, address, PAN,
     * card number. Never appears, in any form, at any log level.
     */
    PII,

    /**
     * Cardholder data or credentials under PCI scope: PAN, CVV, track data, auth tokens.
     * Stricter than PII — its presence in a log puts the log store itself in scope for
     * audit, which is a compliance problem long before it is a breach.
     */
    CARDHOLDER,
}

/** One key/value pair headed for a log line, a crash report, or an APM span. */
data class TelemetryField(
    val key: String,
    val value: String,
    val classification: FieldClass,
)

sealed interface Redaction {
    /** Emit as-is. */
    data class Keep(val value: String) : Redaction

    /** Replace entirely. The key still appears so the shape of the event is preserved. */
    data class Drop(val placeholder: String) : Redaction

    /**
     * Replace with a stable, salted digest.
     *
     * The point is correlation without identification: you can tell that the same VPA
     * appears in a thousand failed payments without learning whose it is. An *unsalted*
     * hash of a phone number is not a redaction — the space is small enough to enumerate
     * in seconds.
     */
    data class Pseudonymise(val digest: String) : Redaction
}

/**
 * The health signal that actually matters for a payments system.
 *
 * Crash-free rate is the wrong headline metric: a payment stuck in Pending forever never
 * crashes anything, and a system that silently strands 2% of transactions can hold a
 * 99.9% crash-free session rate indefinitely.
 */
data class PaymentHealthWindow(
    val windowMinutes: Int,
    val totalPayments: Int,
    /** Still non-terminal past the reconciliation deadline from Session 1. */
    val stuckPayments: Int,
    /** Reached a terminal failure the PSP declared. Not an outage signal. */
    val declinedPayments: Int,
    /** StopAndReconcile outcomes from Session 2 — retries gave up without an answer. */
    val unresolvedAfterRetry: Int,
)

sealed interface AlertDecision {
    data object Quiet : AlertDecision

    /** Degraded, worth a dashboard and a ticket. */
    data class Warn(val reason: String, val stuckRate: Double) : AlertDecision

    /** Money is stranded at a rate that needs a human now. */
    data class Page(val reason: String, val stuckRate: Double) : AlertDecision

    /**
     * Not enough traffic in the window for a rate to mean anything. Three stuck payments
     * out of four is 75% and tells you nothing at 3am on a Tuesday.
     */
    data class InsufficientVolume(val totalPayments: Int, val minimum: Int) : AlertDecision
}
