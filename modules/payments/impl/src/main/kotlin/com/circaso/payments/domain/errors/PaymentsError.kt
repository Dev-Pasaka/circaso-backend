package com.circaso.payments.domain.errors

import com.circaso.integrations.api.PartnerLimits
import com.circaso.integrations.api.PayoutAmount
import com.circaso.shared.DomainError
import com.circaso.shared.ErrorDetails
import com.circaso.shared.ErrorKind
import com.circaso.shared.FiatAmount
import com.circaso.shared.FieldError
import com.circaso.shared.Money

/** Payments' own codes (payments.md → Error codes). */
sealed class PaymentsError(
    override val code: String,
    override val message: String,
    override val kind: ErrorKind,
    override val details: ErrorDetails? = null,
) : DomainError {
    data object Unavailable : PaymentsError(
        "payments.unavailable",
        "Cashing out this way isn't open to you yet.",
        ErrorKind.FORBIDDEN,
    )

    /** No partner can take this payout now: none is set, none has its keys, or none could be read. */
    data object PartnerUnavailable : PaymentsError(
        "payments.partner_unavailable",
        "Cashing out isn't available right now. Try again in a moment.",
        ErrorKind.UNAVAILABLE,
    )

    /** The amount is outside the partner's live [limits], on the side the person typed. Circaso adds none of its own. */
    class LimitExceeded private constructor(val limits: PartnerLimits, shown: String, problem: String) :
        PaymentsError(
            "payments.limit_exceeded",
            shown,
            ErrorKind.INVALID,
            ErrorDetails(fields = listOf(FieldError("amountMinor", problem))),
        ) {
            companion object {
                fun of(limits: PartnerLimits, asked: PayoutAmount): LimitExceeded =
                    when (asked) {
                        is PayoutAmount.Receive -> {
                            val step = limits.receiveStep
                            LimitExceeded(
                                limits,
                                "Right now the amount must be from ${show(limits.receiveMin)} to " +
                                    "${show(limits.receiveMax)}${step?.let { ", in steps of ${show(it)}" }.orEmpty()}.",
                                "must be ${limits.receiveMin.amountMinor} to ${limits.receiveMax.amountMinor}" +
                                    step?.let { ", a multiple of ${it.amountMinor}" }.orEmpty(),
                            )
                        }

                        is PayoutAmount.Pay -> {
                            LimitExceeded(
                                limits,
                                "Right now the amount must be from ${show(limits.payMin)} to ${show(limits.payMax)}.",
                                "must be ${limits.payMin.amountMinor} to ${limits.payMax.amountMinor}",
                            )
                        }
                    }

                private fun show(amount: FiatAmount): String = "${amount.currency} ${amount.display()}"

                private fun show(amount: Money): String =
                    "${amount.whole.stripTrailingZeros().toPlainString()} ${amount.asset.symbol}"
            }
        }

    // ---- staff ---------------------------------------------------------------------------------------------

    class SettingsInvalid(field: String, problem: String) :
        PaymentsError(
            "payments.settings_invalid",
            "Those settings aren't valid: $field $problem.",
            ErrorKind.INVALID,
            ErrorDetails(fields = listOf(FieldError(field, problem))),
        )

    data object SettingsChanged : PaymentsError(
        "payments.settings_changed",
        "Someone else changed these settings. Read them again.",
        ErrorKind.CONFLICT,
    )

    data object PartnerUnknown : PaymentsError(
        "payments.partner_unknown",
        "This server doesn't offer that partner.",
        ErrorKind.NOT_FOUND,
    )
}
