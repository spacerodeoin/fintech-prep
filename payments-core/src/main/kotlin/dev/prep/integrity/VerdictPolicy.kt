package dev.prep.integrity

import dev.prep.payments.Money

/**
 * Stage two: given a token that is authentic and about this request, how much do we trust
 * the device — and what does that mean for *this* amount?
 *
 * Assumes binding already passed. Call [TokenBinding.verify] first; a token that fails
 * binding never reaches here.
 *
 * ## The rule that matters
 *
 * **[DeviceIntegrity.Unevaluated] must never produce [IntegrityDecision.Block].**
 *
 * Unevaluated means Play could not answer: a GMS outage, no network, exhausted quota, a
 * device without Play services at all. Blocking on it converts every Google incident into
 * a total payments outage for a slice of your users, and the users it hits are
 * disproportionately the ones on older devices and worse connectivity. This is
 * `PaymentState.Pending` wearing a different hat — the fourth time in this track that
 * "unknown" has needed its own handling rather than being folded into "bad".
 *
 * An **empty** [DeviceIntegrity.Evaluated] label set is the opposite: Play looked and the
 * device met nothing. That is a real signal and may be acted on.
 *
 * ## Scaling by stake
 *
 * A weak signal on a ₹50 top-up and on a ₹5,00,000 transfer are not the same risk. A
 * policy that returns one answer regardless of amount is either too strict to use or too
 * loose to matter.
 */
object VerdictPolicy {

    fun evaluate(
        verdict: IntegrityVerdict,
        context: RequestContext,
    ): IntegrityDecision {
        val amount = context.amount.minorUnits
        val highValue = context.thresholds.highValueThreshold.minorUnits
        val lowValueCeiling = context.thresholds.lowValueCeiling.minorUnits

        // 1. App recognition outranks every device signal. A repackaged, re-signed, or
        //    patched build running under our package name has no benign reading — block it
        //    at any amount, even on a perfect device. UNEVALUATED is absence of evidence,
        //    not tampering, so it does not block.
        if (verdict.appRecognition == AppRecognitionVerdict.UNRECOGNIZED_VERSION) {
            return IntegrityDecision.Block(
                "app running under our package name is not recognised by Play (repackaged/re-signed)",
            )
        }

        // No device evidence at all — Play could not look. Distinct from "looked and the
        // device met little": a device that passed BASIC has been evaluated and has passed
        // something, which is positive evidence even if it is weak evidence.
        val noDeviceEvidence = verdict.deviceIntegrity is DeviceIntegrity.Unevaluated

        // 2. Device integrity. Unknown ("could not look") is never a refusal; a real but
        //    failing signal ("looked and met nothing") scales with the amount.
        var decision: IntegrityDecision = when (val device = verdict.deviceIntegrity) {
            is DeviceIntegrity.Unevaluated ->
                if (amount > highValue) {
                    IntegrityDecision.Challenge(
                        "device integrity unevaluated on a high-value transfer; stepping up rather than refusing a signal we failed to collect",
                    )
                } else {
                    IntegrityDecision.Allow(
                        "device integrity unevaluated; absence of evidence is not evidence of tampering",
                    )
                }

            is DeviceIntegrity.Evaluated -> {
                val labels = device.labels
                val cleanDevice = DeviceRecognitionLabel.MEETS_STRONG_INTEGRITY in labels ||
                    DeviceRecognitionLabel.MEETS_DEVICE_INTEGRITY in labels
                val emulator = DeviceRecognitionLabel.MEETS_VIRTUAL_INTEGRITY in labels
                val basicPresent = DeviceRecognitionLabel.MEETS_BASIC_INTEGRITY in labels
                when {
                    // STRONG/DEVICE (even alongside a VIRTUAL label) is a genuine device.
                    cleanDevice -> IntegrityDecision.Allow("device integrity verified")

                    // Emulator is checked BEFORE basic, on purpose. A Play-enabled emulator
                    // routinely also satisfies basic integrity, so {BASIC, VIRTUAL} is the
                    // ordinary emulator, not an exotic one. If basic were checked first,
                    // adding the weaker VIRTUAL label would buy a MORE permissive outcome
                    // (Challenge instead of Block on a large sum) — an inversion that rewards
                    // an attacker for emitting extra labels. VIRTUAL owns its own branch so
                    // that can never happen, and so the fraud-facing reason is distinct.
                    emulator ->
                        if (amount <= lowValueCeiling) {
                            IntegrityDecision.Challenge(
                                "emulator (virtual integrity); stepping up at this amount",
                            )
                        } else {
                            IntegrityDecision.Block(
                                "emulator (virtual integrity) on a high-value transfer; likely automation/fraud, not a single customer",
                            )
                        }

                    // BASIC can be reached by a rooted device, so it is weaker than DEVICE,
                    // but is not evidence of anything on its own — step up only for large sums.
                    basicPresent ->
                        if (amount > highValue) {
                            IntegrityDecision.Challenge(
                                "only basic integrity for a high-value transfer",
                            )
                        } else {
                            IntegrityDecision.Allow("basic integrity is adequate at this amount")
                        }

                    // Empty set: Play looked and the device met nothing — rooted or unlocked
                    // bootloader. Usually one real customer, not a farm; a support macro, not
                    // an investigation. Challenge a small payment, refuse a large one.
                    else ->
                        if (amount <= lowValueCeiling) {
                            IntegrityDecision.Challenge(
                                "device met no certifiable integrity signal (rooted/unlocked bootloader); stepping up at this amount",
                            )
                        } else {
                            IntegrityDecision.Block(
                                "device met no certifiable integrity signal (rooted/unlocked bootloader) for this amount",
                            )
                        }
                }
            }
        }

        // 3. Licensing escalates, it does not decide. UNEVALUATED is routine for free apps
        //    and is not a signal. UNLICENSED never turns an Allow into a Block — but two
        //    *absences* compound: a sideloaded APK on a device Play could not evaluate at
        //    all is the profile of an attacker's test rig, and warrants a step-up even below
        //    the high-value line. It is also the profile of a legitimate Huawei/no-GMS user,
        //    which is exactly why it is a Challenge and never a Block.
        //
        //    Deliberately NOT "anything less than a clean device": a device that passed
        //    BASIC has been evaluated and has passed something. Compounding on that would
        //    challenge every sideloaded install on a mid-range handset — routine traffic in
        //    the markets where sideloading is most common, and friction with no signal
        //    behind it.
        if (verdict.licensing == LicensingVerdict.UNLICENSED &&
            decision is IntegrityDecision.Allow &&
            (amount > highValue || noDeviceEvidence)
        ) {
            decision = IntegrityDecision.Challenge(
                "unlicensed install compounding a high value or an unevaluable device; stepping up",
            )
        }

        return decision
    }
}
