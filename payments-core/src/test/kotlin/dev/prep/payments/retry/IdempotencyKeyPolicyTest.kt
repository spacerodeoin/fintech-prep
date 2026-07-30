package dev.prep.payments.retry

import dev.prep.payments.PaymentId
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class IdempotencyKeyPolicyTest {

    private val epochNow = 1_785_000_000_000L
    private val boot = "boot-a"
    private val id = PaymentId("pay_local_001")

    private fun stamp(elapsed: Long, bootId: String = boot) = MonotonicStamp(bootId, elapsed)
    private fun now(elapsed: Long, bootId: String = boot, epochMs: Long = epochNow) =
        Now(epochMs = epochMs, monotonic = stamp(elapsed, bootId))

    @Nested
    inner class KeyDerivation {

        @Test
        fun `the key is stable across repeated derivation`() {
            // If this ever varies, every retry becomes a fresh charge.
            assertEquals(
                IdempotencyKeyPolicy.keyFor(id, PaymentOperation.AUTHORIZE),
                IdempotencyKeyPolicy.keyFor(id, PaymentOperation.AUTHORIZE),
            )
        }

        @Test
        fun `distinct payments get distinct keys`() {
            // If this ever collides, a legitimate second payment is silently swallowed.
            assertNotEquals(
                IdempotencyKeyPolicy.keyFor(PaymentId("pay_a"), PaymentOperation.AUTHORIZE),
                IdempotencyKeyPolicy.keyFor(PaymentId("pay_b"), PaymentOperation.AUTHORIZE),
            )
        }

        @Test
        fun `distinct operations on one payment get distinct keys`() {
            // Sharing a key across authorize and capture means the server replays the
            // authorize response to the capture, and you believe money moved when it
            // did not. Every pair must differ.
            val keys = PaymentOperation.entries.map { IdempotencyKeyPolicy.keyFor(id, it) }
            assertEquals(
                PaymentOperation.entries.size,
                keys.toSet().size,
                "every operation needs its own key; got $keys",
            )
        }

        @Test
        fun `the key is non-empty and carries the payment identity`() {
            val key = IdempotencyKeyPolicy.keyFor(id, PaymentOperation.CAPTURE)
            assertTrue(key.value.isNotBlank())
            assertTrue(
                key.value.contains(id.value),
                "the key must be traceable back to its payment for support and reconciliation",
            )
        }
    }

    @Nested
    inner class ServerDeclaredExpiry {

        @Test
        fun `a replay well inside the declared expiry is safe`() {
            val validity = KeyValidity.ServerDeclared(expiresAtEpochMs = epochNow + 6 * 60 * 60 * 1000)
            assertTrue(IdempotencyKeyPolicy.isReplaySafe(validity, now(elapsed = 0)))
        }

        @Test
        fun `the declared expiry beats our local retention constant`() {
            // The PSP cut retention to 30 minutes. Our 24h constant must not override it.
            val validity = KeyValidity.ServerDeclared(expiresAtEpochMs = epochNow + 30 * 60 * 1000)
            assertFalse(
                IdempotencyKeyPolicy.isReplaySafe(validity, now(elapsed = 0)),
                "a server-declared expiry inside our safety margin must be treated as unsafe",
            )
        }

        @Test
        fun `a declared expiry already in the past is unsafe`() {
            val validity = KeyValidity.ServerDeclared(expiresAtEpochMs = epochNow - 1)
            assertFalse(IdempotencyKeyPolicy.isReplaySafe(validity, now(elapsed = 0)))
        }
    }

    @Nested
    inner class LocallyMeasuredExpiry {

        private val first = KeyValidity.LocallyMeasured(stamp(elapsed = 1_000))

        @Test
        fun `a replay well inside the retention window is safe`() {
            assertTrue(IdempotencyKeyPolicy.isReplaySafe(first, now(elapsed = 1_000 + 60_000)))
        }

        @Test
        fun `a replay past the retention window is unsafe`() {
            val past = 1_000 + IdempotencyKeyPolicy.SERVER_KEY_RETENTION_MS + 1
            assertFalse(IdempotencyKeyPolicy.isReplaySafe(first, now(elapsed = past)))
        }

        @Test
        fun `the safety margin makes us stop before the true expiry`() {
            // Handset and PSP clocks disagree. Stop early rather than at the exact
            // boundary, because being wrong here means a duplicate charge.
            val justInsideTrueExpiry = 1_000 +
                IdempotencyKeyPolicy.SERVER_KEY_RETENTION_MS -
                (IdempotencyKeyPolicy.SAFETY_MARGIN_MS / 2)
            assertFalse(
                IdempotencyKeyPolicy.isReplaySafe(first, now(elapsed = justInsideTrueExpiry)),
                "inside the safety margin must already be treated as unsafe",
            )
        }

        @Test
        fun `a reboot between the two stamps fails closed`() {
            // elapsedRealtime restarts at zero, so the stamps are on different timelines
            // and subtracting them is meaningless — not merely inaccurate.
            assertFalse(
                IdempotencyKeyPolicy.isReplaySafe(first, now(elapsed = 5_000, bootId = "boot-b")),
                "cross-boot ages are undefined and must not report safe",
            )
        }

        @Test
        fun `a backwards monotonic reading fails closed`() {
            assertFalse(
                IdempotencyKeyPolicy.isReplaySafe(first, now(elapsed = 500)),
                "an uncomputable age must fail closed, not open",
            )
        }

        @Test
        fun `a wall clock jump cannot make an expired key look fresh`() {
            // The regression that motivated the monotonic switch: true age is 25h, so
            // the key has expired server-side, and the wall clock jumps back 5h. A
            // wall-clock implementation reads 20h and reports "safe" -> double charge.
            val trulyExpired = 1_000 + 25 * 60 * 60 * 1000L
            val skewedWallClock = now(
                elapsed = trulyExpired,
                epochMs = epochNow - 5 * 60 * 60 * 1000L,
            )
            assertFalse(
                IdempotencyKeyPolicy.isReplaySafe(first, skewedWallClock),
                "the monotonic reading must be immune to the wall clock moving",
            )
        }
    }
}
