package dev.prep.handoff

/**
 * Decides which app receives the payment intent, and what to make of the callback.
 *
 * This boundary is where the majority of real-world Android payment exploits actually
 * live — not in your crypto, in the four lines that pick an Activity.
 *
 * ## Rules
 *
 * 1. **Identity is the signing certificate, never the package name.** Anyone can declare an
 *    intent filter for `upi://pay`; on a sideloaded device anyone can publish a package
 *    *named* `com.phonepe.app`.
 * 2. **A trusted package name with the wrong signature is an attack**, not a missing app.
 *    Reporting it as "no handler found" hides an active impersonation attempt.
 * 3. **Launch explicitly.** Resolve, verify, then set the component. An implicit intent
 *    re-resolves at launch and can land somewhere you never verified.
 * 4. **Never auto-pick among several trusted handlers.** Choosing the user's payment app
 *    for them is a product decision you are not entitled to make, and the "best" one is
 *    whichever ordering the package manager happened to return.
 * 5. **The return URL is a hint, never an outcome.** It is attacker-controllable input;
 *    `status=SUCCESS` in a deep link means the user's browser said so.
 */
object HandoffPolicy {

    fun choose(
        resolved: List<ResolvedHandler>,
        trusted: List<TrustedPsp>,
    ): HandoffDecision {
        TODO("Session 9: implement me")
    }

    /**
     * Structural validation of the callback deep link.
     *
     * Everything here is necessary and none of it is sufficient: a well-formed return URL
     * still tells you nothing about whether money moved.
     */
    fun verifyReturnUrl(
        url: ReturnUrl,
        expectedScheme: String,
        expectedHost: String,
        expectedNonce: String,
    ): ReturnUrlVerdict {
        TODO("Session 9: implement me")
    }
}
