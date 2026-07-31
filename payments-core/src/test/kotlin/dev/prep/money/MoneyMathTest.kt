package dev.prep.money

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * This suite IS the spec. The first group is the one that breaks a ledger.
 */
class MoneyMathTest {

    private fun inr(minor: Long) = MonetaryAmount(minor, Currency.INR)
    private fun jpy(minor: Long) = MonetaryAmount(minor, Currency.JPY)

    private fun allocateOk(total: MonetaryAmount, ratios: List<Long>): List<MonetaryAmount> {
        val result = MoneyMath.allocate(total, ratios)
        return assertIs<MoneyResult.Ok<List<MonetaryAmount>>>(result, "got $result").value
    }

    private fun rateOk(amount: MonetaryAmount, bp: Long, rounding: Rounding): MonetaryAmount {
        val result = MoneyMath.applyRate(amount, bp, rounding)
        return assertIs<MoneyResult.Ok<MonetaryAmount>>(result, "got $result").value
    }

    // ---------------------------------------------- money is neither lost nor created

    @Nested
    inner class AllocationConserves {

        @Test
        fun `an indivisible split still sums to the total`() {
            // 100.00 three ways. 33.33 each loses a paise; 33.34 each invents one.
            val parts = allocateOk(inr(100_00), listOf(1, 1, 1))
            assertEquals(100_00, parts.sumOf { it.minorUnits })
        }

        @Test
        fun `the remainder goes to the earliest ratios`() {
            val parts = allocateOk(inr(100_00), listOf(1, 1, 1))
            assertEquals(listOf(3334L, 3333L, 3333L), parts.map { it.minorUnits })
        }

        @Test
        fun `weighted splits also conserve exactly`() {
            val parts = allocateOk(inr(1_000_01), listOf(3, 2, 1))
            assertEquals(1_000_01, parts.sumOf { it.minorUnits })
            assertEquals(3, parts.size)
        }

        @Test
        fun `conservation holds across many awkward totals`() {
            // Property-style sweep: any total, any ratio set, parts must sum to the total.
            val ratioSets = listOf(listOf(1L, 1L, 1L), listOf(7L, 3L), listOf(1L, 2L, 3L, 5L))
            (99_97L..100_07L).forEach { total ->
                ratioSets.forEach { ratios ->
                    val parts = allocateOk(inr(total), ratios)
                    assertEquals(
                        total,
                        parts.sumOf { it.minorUnits },
                        "total=$total ratios=$ratios parts=${parts.map { it.minorUnits }}",
                    )
                }
            }
        }

        @Test
        fun `the split is deterministic`() {
            // A settlement that reshuffles between runs cannot be reconciled.
            assertEquals(
                allocateOk(inr(100_00), listOf(1, 1, 1)),
                allocateOk(inr(100_00), listOf(1, 1, 1)),
            )
        }

        @Test
        fun `a zero ratio receives nothing even while remainder is distributed`() {
            val parts = allocateOk(inr(100_01), listOf(1, 0, 1))
            assertEquals(0L, parts[1].minorUnits, "got ${parts.map { it.minorUnits }}")
            assertEquals(100_01, parts.sumOf { it.minorUnits })
        }

        @Test
        fun `allocating zero gives everyone zero`() {
            val parts = allocateOk(inr(0), listOf(1, 2, 3))
            assertTrue(parts.all { it.minorUnits == 0L }, "got $parts")
        }

        @Test
        fun `every part keeps the currency of the total`() {
            val parts = allocateOk(jpy(100), listOf(1, 1, 1))
            assertTrue(parts.all { it.currency == Currency.JPY }, "got $parts")
        }

        @Test
        fun `a zero-currency split has no sub-unit to lose`() {
            // JPY has no minor unit. 100 yen three ways is 34/33/33 yen.
            val parts = allocateOk(jpy(100), listOf(1, 1, 1))
            assertEquals(listOf(34L, 33L, 33L), parts.map { it.minorUnits })
        }
    }

    // ------------------------------------------------------------- invalid inputs

    @Nested
    inner class RejectsNonsense {

        @Test
        fun `empty ratios are rejected`() {
            val result = MoneyMath.allocate(inr(100_00), emptyList())
            assertIs<MoneyResult.Failed>(result, "got $result")
        }

        @Test
        fun `ratios summing to zero are rejected`() {
            // Dividing by the total weight would divide by zero.
            val result = MoneyMath.allocate(inr(100_00), listOf(0, 0))
            assertIs<MoneyResult.Failed>(result, "got $result")
        }

        @Test
        fun `a negative ratio is rejected`() {
            val result = MoneyMath.allocate(inr(100_00), listOf(3, -1))
            assertIs<MoneyResult.Failed>(result, "got $result")
        }

        @Test
        fun `a negative total is rejected`() {
            val result = MoneyMath.allocate(inr(-1), listOf(1, 1))
            assertIs<MoneyResult.Failed>(result, "got $result")
        }
    }

    // ------------------------------------------------------- rounding is a decision

    @Nested
    inner class RateApplication {

        @Test
        fun `an exact rate needs no rounding at all`() {
            assertEquals(inr(25_00), rateOk(inr(1_000_00), 250, Rounding.HALF_EVEN))
        }

        @Test
        fun `rounding down favours the customer`() {
            // 235 bp of 999.99 = 2349.9765 minor units.
            assertEquals(inr(2349), rateOk(inr(999_99), 235, Rounding.DOWN))
        }

        @Test
        fun `rounding up favours you`() {
            assertEquals(inr(2350), rateOk(inr(999_99), 235, Rounding.UP))
        }

        @Test
        fun `half up rounds a tie away from zero`() {
            // 50 bp of 101 minor units = 0.505 -> ties at .5 go up.
            assertEquals(inr(1), rateOk(inr(101), 50, Rounding.HALF_UP))
        }

        @Test
        fun `half even breaks ties toward the even neighbour`() {
            // 5000 bp (50%) of 1 minor unit = 0.5 exactly. HALF_UP gives 1; HALF_EVEN
            // gives 0, because 0 is even. Over a large population this is the difference
            // between a biased fee and an unbiased one.
            assertEquals(inr(0), rateOk(inr(1), 5000, Rounding.HALF_EVEN))
            assertEquals(inr(1), rateOk(inr(1), 5000, Rounding.HALF_UP))
        }

        @Test
        fun `half even rounds up when the even neighbour is above`() {
            // 5000 bp of 3 = 1.5 exactly; neighbours are 1 and 2, and 2 is even.
            assertEquals(inr(2), rateOk(inr(3), 5000, Rounding.HALF_EVEN))
        }

        @Test
        fun `a zero rate yields nothing`() {
            assertEquals(inr(0), rateOk(inr(999_99), 0, Rounding.HALF_EVEN))
        }

        @Test
        fun `the rate result keeps the source currency`() {
            assertEquals(Currency.JPY, rateOk(jpy(1000), 250, Rounding.HALF_EVEN).currency)
        }
    }

    // ------------------------------------------------------------ currency safety

    @Nested
    inner class CurrencyIsPartOfTheValue {

        @Test
        fun `adding two amounts of the same currency works`() {
            val result = MoneyMath.add(inr(100), inr(250))
            assertEquals(inr(350), assertIs<MoneyResult.Ok<MonetaryAmount>>(result).value)
        }

        @Test
        fun `adding across currencies is refused not silently summed`() {
            // A cross-currency sum is not arithmetic, it is a missing FX conversion. The
            // number it would produce is meaningless and looks completely plausible.
            val result = MoneyMath.add(inr(100), jpy(100))
            val failed = assertIs<MoneyResult.Failed>(result, "got $result")
            assertIs<MoneyError.CurrencyMismatch>(failed.error)
        }
    }

    // --------------------------------------------------------------- presentation

    @Nested
    inner class Formatting {

        @Test
        fun `two-digit currencies render with a decimal point`() {
            assertEquals("INR 1234.05", inr(1234_05).toString())
        }

        @Test
        fun `a zero-digit currency renders without one`() {
            assertEquals("JPY 1500", jpy(1500).toString())
        }

        @Test
        fun `a three-digit currency renders three places`() {
            assertEquals("KWD 1.234", MonetaryAmount(1234, Currency.KWD).toString())
        }
    }
}
