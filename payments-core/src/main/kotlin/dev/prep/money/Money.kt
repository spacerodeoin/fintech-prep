package dev.prep.money

/**
 * ISO 4217 with the exponent that actually matters: how many minor units make a major one.
 *
 * Assuming two is a bug you ship to one market and discover in another. JPY has none —
 * ¥100 is a hundred yen, not one yen — and KWD has three. Hard-coding `/ 100` anywhere is
 * how a Kuwaiti customer gets billed a thousand times too little.
 */
enum class Currency(val code: String, val minorUnitDigits: Int) {
    INR("INR", 2),
    USD("USD", 2),
    JPY("JPY", 0),
    KWD("KWD", 3),
}

/**
 * An exact amount of money.
 *
 * `Long` minor units, never `Double`. 0.1 + 0.2 != 0.3 in binary floating point, and a
 * ledger that disagrees with itself by a paise per transaction disagrees by a fortune per
 * quarter. There is no rounding mode that fixes a representation error.
 */
data class MonetaryAmount(
    val minorUnits: Long,
    val currency: Currency,
) {
    override fun toString(): String {
        val digits = currency.minorUnitDigits
        if (digits == 0) return "${currency.code} $minorUnits"
        val divisor = generateSequence(1L) { it * 10 }.take(digits + 1).last()
        val major = minorUnits / divisor
        val minor = (if (minorUnits < 0) -minorUnits else minorUnits) % divisor
        return "${currency.code} $major.${minor.toString().padStart(digits, '0')}"
    }
}

/**
 * Rounding is a *policy*, never a default.
 *
 * Which one you pick decides who absorbs the fraction of a paise, and the answer differs
 * by direction: rounding a fee HALF_UP quietly favours you, rounding a refund the same way
 * quietly favours you again. Auditors notice the pattern before you do.
 */
enum class Rounding {
    /** Toward zero. The customer keeps the fraction. */
    DOWN,

    /** Away from zero. You keep the fraction. */
    UP,

    /** Nearest, ties away from zero. Biased over many transactions. */
    HALF_UP,

    /**
     * Nearest, ties to the even neighbour. Unbiased across a large population, which is
     * why it is the banking default and why regulators expect to see it.
     */
    HALF_EVEN,
}

sealed interface MoneyError {
    /** Arithmetic across currencies is not arithmetic; it is a missing FX conversion. */
    data class CurrencyMismatch(val left: Currency, val right: Currency) : MoneyError

    /** Ratios that are empty, negative, or sum to zero cannot allocate anything. */
    data class InvalidRatios(val ratios: List<Long>) : MoneyError

    /** A negative total has no meaningful allocation here. */
    data class NegativeAmount(val amount: MonetaryAmount) : MoneyError
}

sealed interface MoneyResult<out T> {
    data class Ok<T>(val value: T) : MoneyResult<T>
    data class Failed(val error: MoneyError) : MoneyResult<Nothing>
}
