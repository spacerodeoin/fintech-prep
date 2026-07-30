package dev.prep.payments.retry

import dev.prep.payments.PaymentId
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class IdempotencyKeyPolicyTest {

    private val now = 1_785_000_000_000L
    private val id = PaymentId("pay_local_001")

    @Test
    fun `the key is stable across repeated derivation`() {
        // If this ever varies, every retry becomes a fresh charge.
        assertEquals(
            IdempotencyKeyPolicy.keyFor(id),
            IdempotencyKeyPolicy.keyFor(id),
        )
    }

    @Test
    fun `distinct payments get distinct keys`() {
        // If this ever collides, a legitimate second payment is silently swallowed.
        assertNotEquals(
            IdempotencyKeyPolicy.keyFor(PaymentId("pay_a")),
            IdempotencyKeyPolicy.keyFor(PaymentId("pay_b")),
        )
    }

    @Test
    fun `the key is non-empty and carries the payment identity`() {
        val key = IdempotencyKeyPolicy.keyFor(id)
        assertTrue(key.value.isNotBlank())
        assertTrue(
            key.value.contains(id.value),
            "the key must be traceable back to its payment for support and reconciliation",
        )
    }

    @Test
    fun `a replay well inside the retention window is safe`() {
        assertTrue(IdempotencyKeyPolicy.isReplaySafe(firstAttemptAtMs = now, nowMs = now + 60_000))
    }

    @Test
    fun `a replay past the retention window is unsafe`() {
        val past = now + IdempotencyKeyPolicy.SERVER_KEY_RETENTION_MS + 1
        assertFalse(IdempotencyKeyPolicy.isReplaySafe(firstAttemptAtMs = now, nowMs = past))
    }

    @Test
    fun `the safety margin makes us stop before the true expiry`() {
        // Handset and PSP clocks disagree. Stop early rather than at the exact boundary,
        // because being wrong here means a duplicate charge.
        val justInsideTrueExpiry = now +
            IdempotencyKeyPolicy.SERVER_KEY_RETENTION_MS -
            (IdempotencyKeyPolicy.SAFETY_MARGIN_MS / 2)
        assertFalse(
            IdempotencyKeyPolicy.isReplaySafe(firstAttemptAtMs = now, nowMs = justInsideTrueExpiry),
            "inside the safety margin must already be treated as unsafe",
        )
    }

    @Test
    fun `a backwards clock fails closed`() {
        // NTP correction, user changed the date, device rebooted with a bad RTC.
        // We cannot compute an age, so we must not claim the replay is safe.
        assertFalse(
            IdempotencyKeyPolicy.isReplaySafe(firstAttemptAtMs = now, nowMs = now - 5_000),
            "an uncomputable age must fail closed, not open",
        )
    }
}
