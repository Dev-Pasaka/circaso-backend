package com.circaso.payments.domain.errors

import com.circaso.integrations.api.PartnerLimits
import com.circaso.integrations.api.PayoutAmount
import com.circaso.integrations.api.TopUpAmount
import com.circaso.integrations.api.TopUpLimits
import com.circaso.payments.api.PaymentErrorCodes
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
        PaymentErrorCodes.UNAVAILABLE,
        "Cashing out this way isn't open to you yet.",
        ErrorKind.FORBIDDEN,
    )

    /** No partner can take this payout now: none is set, none has its keys, or none could be read. */
    data object PartnerUnavailable : PaymentsError(
        PaymentErrorCodes.PARTNER_UNAVAILABLE,
        "Cashing out isn't available right now. Try again in a moment.",
        ErrorKind.UNAVAILABLE,
    )

    /**
     * An amount outside the partner's live [limits]: the one the person typed, or what the price makes of it. The words
     * are about that side. Circaso adds no limits of its own.
     */
    class LimitExceeded private constructor(val limits: PartnerLimits, shown: String, problem: String) :
        PaymentsError(
            PaymentErrorCodes.LIMIT_EXCEEDED,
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

    /** [LimitExceeded] for a top-up: shillings are paid and USDC is received. */
    class TopUpLimitExceeded private constructor(shown: String, problem: String) :
        PaymentsError(
            PaymentErrorCodes.LIMIT_EXCEEDED,
            shown,
            ErrorKind.INVALID,
            ErrorDetails(fields = listOf(FieldError("amountMinor", problem))),
        ) {
            companion object {
                fun of(limits: TopUpLimits, asked: TopUpAmount): TopUpLimitExceeded =
                    when (asked) {
                        is TopUpAmount.Pay -> {
                            val step = limits.payStep
                            TopUpLimitExceeded(
                                "Right now the amount must be from ${show(limits.payMin)} to " +
                                    "${show(limits.payMax)}${step?.let { ", in steps of ${show(it)}" }.orEmpty()}.",
                                "must be ${limits.payMin.amountMinor} to ${limits.payMax.amountMinor}" +
                                    step?.let { ", a multiple of ${it.amountMinor}" }.orEmpty(),
                            )
                        }

                        is TopUpAmount.Receive -> {
                            TopUpLimitExceeded(
                                "Right now the amount must be from ${show(limits.receiveMin)} to " +
                                    "${show(limits.receiveMax)}.",
                                "must be ${limits.receiveMin.amountMinor} to ${limits.receiveMax.amountMinor}",
                            )
                        }
                    }

                private fun show(amount: FiatAmount): String = "${amount.currency} ${amount.display()}"

                private fun show(amount: Money): String =
                    "${amount.whole.stripTrailingZeros().toPlainString()} ${amount.asset.symbol}"
            }
        }

    data object AmountInvalid :
        PaymentsError(PaymentErrorCodes.AMOUNT_INVALID, "That amount isn't right.", ErrorKind.INVALID)

    data object ChainUnsupported :
        PaymentsError(
            PaymentErrorCodes.CHAIN_UNSUPPORTED,
            "Cashing out isn't offered on that chain.",
            ErrorKind.INVALID,
        )

    data object AccountRestricted : PaymentsError(
        PaymentErrorCodes.ACCOUNT_RESTRICTED,
        "Your account can't cash out right now.",
        ErrorKind.FORBIDDEN,
    )

    data object Blocked : PaymentsError(
        PaymentErrorCodes.BLOCKED,
        "You can't cash out here. Contact support if you think this is a mistake.",
        ErrorKind.FORBIDDEN,
    )

    data object KycRequired :
        PaymentsError(PaymentErrorCodes.KYC_REQUIRED, "Verify your identity before you cash out.", ErrorKind.FORBIDDEN)

    data object PhoneUnsupported : PaymentsError(
        PaymentErrorCodes.PHONE_UNSUPPORTED,
        "Cashing out works with Safaricom M-Pesa numbers only.",
        ErrorKind.INVALID,
    )

    data object PhoneNotYours : PaymentsError(
        PaymentErrorCodes.PHONE_NOT_YOURS,
        "Use the number your account is verified with.",
        ErrorKind.INVALID,
    )

    data object ConsentRequired : PaymentsError(
        PaymentErrorCodes.CONSENT_REQUIRED,
        "Agree to share your details with the payment company first.",
        ErrorKind.FORBIDDEN,
    )

    data object ConsentOutdated :
        PaymentsError(PaymentErrorCodes.CONSENT_OUTDATED, "This text has changed. Read it again.", ErrorKind.CONFLICT)

    data object EmailUnconfirmed :
        PaymentsError(PaymentErrorCodes.EMAIL_UNCONFIRMED, "Confirm your email to continue.", ErrorKind.FORBIDDEN)

    data object WalletRequired :
        PaymentsError(PaymentErrorCodes.WALLET_REQUIRED, "Set up your wallet on this chain first.", ErrorKind.CONFLICT)

    data object QuoteNotFound :
        PaymentsError(PaymentErrorCodes.QUOTE_NOT_FOUND, "We couldn't find that quote.", ErrorKind.NOT_FOUND)

    data object QuoteExpired : PaymentsError(
        PaymentErrorCodes.QUOTE_EXPIRED,
        "That price has expired. Ask for a new one.",
        ErrorKind.CONFLICT,
    )

    /** The partner didn't keep its own price. Its deposit address is never shown. */
    data object PriceChanged : PaymentsError(
        PaymentErrorCodes.PRICE_CHANGED,
        "The price changed. Nothing was taken. Ask for a new one.",
        ErrorKind.CONFLICT,
    )

    data object OrderInProgress :
        PaymentsError(PaymentErrorCodes.ORDER_IN_PROGRESS, "Finish your current order first.", ErrorKind.CONFLICT)

    data object OrderNotFound :
        PaymentsError(PaymentErrorCodes.ORDER_NOT_FOUND, "We couldn't find that order.", ErrorKind.NOT_FOUND)

    data object OrderNotCancellable : PaymentsError(
        PaymentErrorCodes.ORDER_NOT_CANCELLABLE,
        "This order can't be cancelled now.",
        ErrorKind.CONFLICT,
    )

    // ---- topping up ----------------------------------------------------------------------------------------

    /** The partner asks for its own identity check, or is still looking at it. */
    data object PartnerKycRequired : PaymentsError(
        PaymentErrorCodes.PARTNER_KYC_REQUIRED,
        "The payment company needs to verify you first.",
        ErrorKind.FORBIDDEN,
    )

    data object PartnerKycRefused : PaymentsError(
        PaymentErrorCodes.PARTNER_KYC_REFUSED,
        "The payment company couldn't verify you. Contact support if you think this is a mistake.",
        ErrorKind.FORBIDDEN,
    )

    data object PromptNotAvailable : PaymentsError(
        PaymentErrorCodes.PROMPT_NOT_AVAILABLE,
        "An M-Pesa request can't be sent now.",
        ErrorKind.CONFLICT,
    )

    data object ConfirmNotAvailable : PaymentsError(
        PaymentErrorCodes.CONFIRM_NOT_AVAILABLE,
        "You can't confirm the payment now.",
        ErrorKind.CONFLICT,
    )

    data object MpesaCodeInvalid : PaymentsError(
        PaymentErrorCodes.MPESA_CODE_INVALID,
        "That isn't an M-Pesa code. It has 10 letters and numbers.",
        ErrorKind.INVALID,
    )

    data object MpesaCodeNotNeeded : PaymentsError(
        PaymentErrorCodes.MPESA_CODE_NOT_NEEDED,
        "This top-up doesn't need an M-Pesa code.",
        ErrorKind.CONFLICT,
    )

    data object PartnerKycClosed : PaymentsError(
        PaymentErrorCodes.PARTNER_KYC_CLOSED,
        "Topping up this way isn't open to you yet.",
        ErrorKind.FORBIDDEN,
    )

    /** Our identity provider or the partner didn't answer. */
    data object PartnerKycUnavailable : PaymentsError(
        PaymentErrorCodes.PARTNER_KYC_UNAVAILABLE,
        "We couldn't check your verification. Try again in a moment.",
        ErrorKind.UNAVAILABLE,
    )

    // ---- staff ---------------------------------------------------------------------------------------------

    class SettingsInvalid(field: String, problem: String) :
        PaymentsError(
            "payments.settings_invalid",
            "Those settings aren't valid: $field $problem.",
            ErrorKind.INVALID,
            ErrorDetails(fields = listOf(FieldError(field, problem))),
        )

    /** `ON` closes the merchants to everybody, so without a partner that lets anybody in nobody could top up at all. */
    data object TopUpWordingNotApproved : PaymentsError(
        "payments.top_up_wording_not_approved",
        "Topping up can't be on for everybody yet: none of its partners is ready with an approved wording. Use PREVIEW.",
        ErrorKind.CONFLICT,
    )

    data object SettingsChanged : PaymentsError(
        "payments.settings_changed",
        "Someone else changed these settings. Read them again.",
        ErrorKind.CONFLICT,
    )

    /** It ended for good, so there is nothing to read again. */
    data object OrderOver : PaymentsError("payments.order_over", "That order is over.", ErrorKind.CONFLICT)

    data object PartnerUnknown : PaymentsError(
        "payments.partner_unknown",
        "This server doesn't offer that partner.",
        ErrorKind.NOT_FOUND,
    )
}
