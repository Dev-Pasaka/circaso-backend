package com.circaso.ramp.domain.support

import com.circaso.payments.api.PartnerCashOut
import com.circaso.payments.api.PartnerTopUps
import com.circaso.payments.api.PaymentErrorCodes
import com.circaso.ramp.api.RampOrderId
import com.circaso.ramp.domain.errors.RampError
import com.circaso.shared.DomainError
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId

/**
 * Trading through a payment partner (E3, decision 2026-12-31), and buying since 2027-01-01), as the ramp sees it: payments
 * decides who is on that route and keeps its orders. Both are null in a process without payments, where everybody
 * trades with merchants.
 */
class PartnerRoute(private val findTopUps: () -> PartnerTopUps? = { null }, private val find: () -> PartnerCashOut?) {
    val cashOut: PartnerCashOut? get() = find()
    val topUps: PartnerTopUps? get() = findTopUps()

    /** Whether [userId] sells through a partner on [network]. They never go to a merchant instead. */
    suspend fun isOpenTo(userId: UserId, network: Network): Boolean = cashOut?.isOpenTo(userId, network) == true

    /** Whether [userId] buys through a partner on [network]. They never go to a merchant instead either. */
    suspend fun isOpenToBuy(userId: UserId, network: Network): Boolean = topUps?.isOpenTo(userId, network) == true

    /** In either direction. */
    suspend fun openOrderId(userId: UserId): RampOrderId? = cashOut?.openOrderId(userId)?.let(::RampOrderId)

    companion object {
        /** Payments' refusal in the ramp's words, which the app knows. One we don't know is passed on as it is. */
        fun <T> inOurWords(result: Resource<T>): Resource<T> =
            if (result is Resource.Error) Resource.Error(ours(result.error), result.cause) else result

        /** [inOurWords] for somebody buying, who is told of other things than somebody selling. */
        fun <T> inBuyersWords(result: Resource<T>): Resource<T> =
            if (result is Resource.Error) Resource.Error(buyers(result.error), result.cause) else result

        private fun buyers(error: DomainError): DomainError =
            when (error.code) {
                PaymentErrorCodes.UNAVAILABLE -> RampError.Unavailable
                PaymentErrorCodes.PARTNER_UNAVAILABLE -> RampError.PurchasePartnerUnavailable
                PaymentErrorCodes.PHONE_UNSUPPORTED -> RampError.PurchasePhoneUnsupported
                PaymentErrorCodes.PARTNER_KYC_REQUIRED -> RampError.PartnerKycRequired
                PaymentErrorCodes.PARTNER_KYC_REFUSED -> RampError.PartnerKycRefused
                PaymentErrorCodes.PROMPT_NOT_AVAILABLE -> RampError.PromptNotAvailable
                PaymentErrorCodes.CONFIRM_NOT_AVAILABLE -> RampError.ConfirmNotAvailable
                PaymentErrorCodes.MPESA_CODE_INVALID -> RampError.MpesaCodeInvalid
                PaymentErrorCodes.MPESA_CODE_NOT_NEEDED -> RampError.MpesaCodeNotNeeded
                else -> ours(error)
            }

        private fun ours(error: DomainError): DomainError =
            when (error.code) {
                PaymentErrorCodes.UNAVAILABLE -> RampError.OffRampUnavailable
                PaymentErrorCodes.PARTNER_UNAVAILABLE -> RampError.PartnerUnavailable
                PaymentErrorCodes.LIMIT_EXCEEDED -> RampError.PartnerLimitExceeded(error.message, error.details)
                PaymentErrorCodes.AMOUNT_INVALID -> RampError.AmountInvalid
                PaymentErrorCodes.CHAIN_UNSUPPORTED -> RampError.ChainUnsupported
                PaymentErrorCodes.ACCOUNT_RESTRICTED -> RampError.AccountRestricted
                PaymentErrorCodes.BLOCKED -> RampError.Blocked
                PaymentErrorCodes.KYC_REQUIRED -> RampError.KycRequired
                PaymentErrorCodes.PHONE_UNSUPPORTED -> RampError.PhoneUnsupported
                PaymentErrorCodes.PHONE_NOT_YOURS -> RampError.PhoneNotYours
                PaymentErrorCodes.CONSENT_REQUIRED -> RampError.ConsentRequired
                PaymentErrorCodes.CONSENT_OUTDATED -> RampError.ConsentOutdated
                PaymentErrorCodes.EMAIL_UNCONFIRMED -> RampError.EmailUnconfirmed
                PaymentErrorCodes.WALLET_REQUIRED -> RampError.WalletRequired
                PaymentErrorCodes.QUOTE_NOT_FOUND -> RampError.QuoteNotFound
                PaymentErrorCodes.QUOTE_EXPIRED -> RampError.QuoteExpired
                PaymentErrorCodes.PRICE_CHANGED -> RampError.PriceChanged
                PaymentErrorCodes.ORDER_IN_PROGRESS -> RampError.OrderInProgress
                PaymentErrorCodes.ORDER_NOT_FOUND -> RampError.OrderNotFound
                PaymentErrorCodes.ORDER_NOT_CANCELLABLE -> RampError.OrderNotCancellable
                PaymentErrorCodes.PARTNER_KYC_CLOSED -> RampError.PartnerKycClosed
                PaymentErrorCodes.PARTNER_KYC_UNAVAILABLE -> RampError.PartnerKycUnavailable
                else -> error
            }
    }
}
