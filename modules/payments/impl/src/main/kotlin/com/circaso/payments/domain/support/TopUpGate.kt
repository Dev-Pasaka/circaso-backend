package com.circaso.payments.domain.support

import com.circaso.identity.api.AccountDirectory
import com.circaso.identity.api.AccountStatus
import com.circaso.identity.api.VerifiedPhones
import com.circaso.integrations.api.MobileOperator
import com.circaso.integrations.api.PaymentPartners
import com.circaso.integrations.api.TopUpQuote
import com.circaso.payments.api.CashOutPolicy
import com.circaso.payments.api.CashOutStanding
import com.circaso.payments.api.PartnerKyc
import com.circaso.payments.api.PartnerKycAnswer
import com.circaso.payments.api.PartnerKycAsk
import com.circaso.payments.api.PartnerKycDecision
import com.circaso.payments.api.PartnerKycReason
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.shared.Network
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import kotlinx.coroutines.CancellationException

/** Whose M-Pesa pays: the number the account is verified with, never one the app sent. */
class TopUpPayer(val phone: PhoneNumber, val operator: MobileOperator) {
    override fun toString(): String = "TopUpPayer(***)"
}

/**
 * Who may top up through a partner. Every question somebody can't answer is a no: a person without an answer from the
 * block list, from our identity check or from the partner's is not let through.
 */
class TopUpGate(
    private val gate: PaymentGate,
    private val partners: PaymentPartners,
    private val wordings: TopUpWordings,
    private val accounts: AccountDirectory,
    private val phones: VerifiedPhones,
    private val alerts: PaymentAlerts,
    /** Ours: the block list and the identity check, as for a cash-out. */
    private val policy: () -> CashOutPolicy?,
    /** The partner's own check of the person. */
    private val kyc: () -> PartnerKyc?,
) {
    /**
     * Whether staff have it on for [userId]: `ON`, or `PREVIEW` with them on the list. They then never buy from a
     * merchant, also when no partner can take them (Pasaka, 2027-01-01).
     */
    suspend fun isOn(userId: UserId, network: Network): Boolean = gate.openOnRamp(userId, network) is Resource.Success

    /** The settings when topping up [isOn] for [userId] and a partner that does it is set. Asks no partner. */
    suspend fun route(userId: UserId, network: Network): Resource<PaymentSettings> =
        when (val open = gate.openOnRamp(userId, network)) {
            is Resource.Error -> open
            is Resource.Success -> if (offered(open.data).isEmpty()) noAnswer() else open
        }

    fun offered(settings: PaymentSettings): List<String> =
        settings.onRampPartners.filter {
            wordings.shownIn(settings.onRampState, it) != null && partners.named(it)?.topUps != null
        }

    /** The settings when nothing known about the person stops a new price or order on [network]. */
    suspend fun enter(userId: UserId, network: Network): Resource<PaymentSettings> {
        val settings = route(userId, network)
        if (settings is Resource.Error) return settings
        if (accounts.status(userId) != AccountStatus.ACTIVE) return Resource.error(PaymentsError.AccountRestricted)
        val asked = policy() ?: return closed()
        return when (asked.standing(userId, network)) {
            CashOutStanding.CLEAR -> settings
            CashOutStanding.BLOCKED -> Resource.error(PaymentsError.Blocked)
            CashOutStanding.KYC_REQUIRED -> Resource.error(PaymentsError.KycRequired)
        }
    }

    /** Whether the person is known not to be barred now. False when nobody can say. */
    suspend fun isKnownClear(userId: UserId, network: Network): Boolean =
        try {
            policy()?.standing(userId, network)?.let { it != CashOutStanding.BLOCKED } == true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            alerts.stuck("block check for a top-up", e::class.simpleName.orEmpty())
            false
        }

    /** False while nothing here can say whether the partner takes a person: then no price can be given. */
    val canAskIdentity: Boolean get() = kyc() != null

    suspend fun payerOf(userId: UserId): Resource<TopUpPayer> {
        val phone = phones.of(userId)?.value ?: return Resource.error(PaymentsError.PhoneUnsupported)
        val operator = SafaricomNumbers.operatorOf(phone) ?: return Resource.error(PaymentsError.PhoneUnsupported)
        return Resource.success(TopUpPayer(phone, operator))
    }

    suspend fun hasOtherOrder(userId: UserId): Boolean = policy()?.hasOpenOrder(userId) ?: true

    /**
     * Whether the partner takes [userId] for the amounts of [quote]. Its rules go by its own dollar figures, so a quote
     * without them can't be asked about.
     */
    suspend fun identity(
        userId: UserId,
        network: Network,
        partner: String,
        quote: TopUpQuote,
    ): Resource<Unit> {
        val asked = kyc() ?: return closed()
        val depositUsd = quote.depositUsd ?: return noAnswer()
        val payoutUsd = quote.payoutUsd ?: return noAnswer()
        val decision =
            try {
                asked.check(PartnerKycAsk(userId, network, partner, depositUsd, payoutUsd))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                alerts.stuck("identity check at $partner", e::class.simpleName.orEmpty())
                return noAnswer()
            }
        return if (decision.isAllowed) Resource.success(Unit) else Resource.error(refusalOf(decision))
    }

    private fun refusalOf(decision: PartnerKycDecision): PaymentsError =
        when (decision.answer) {
            PartnerKycAnswer.NEEDS_PAGE, PartnerKycAnswer.PENDING -> {
                PaymentsError.PartnerKycRequired
            }

            PartnerKycAnswer.REFUSED -> {
                when (decision.reason) {
                    PartnerKycReason.CLOSED -> PaymentsError.PartnerUnavailable

                    PartnerKycReason.IDENTITY_REQUIRED -> PaymentsError.KycRequired

                    PartnerKycReason.EMAIL_UNCONFIRMED -> PaymentsError.EmailUnconfirmed

                    PartnerKycReason.ACCOUNT_RESTRICTED -> PaymentsError.AccountRestricted

                    PartnerKycReason.BLOCKED -> PaymentsError.Blocked

                    PartnerKycReason.CONSENT_REQUIRED, PartnerKycReason.UNDER_REVIEW,
                    PartnerKycReason.LIMIT_REACHED, null,
                    -> PaymentsError.PartnerKycRefused
                }
            }

            PartnerKycAnswer.CANT_SAY, PartnerKycAnswer.PASSED, PartnerKycAnswer.NOT_NEEDED -> {
                PaymentsError.PartnerUnavailable
            }
        }

    private fun closed(): Resource<Nothing> = Resource.error(PaymentsError.Unavailable)

    private fun noAnswer(): Resource<Nothing> = Resource.error(PaymentsError.PartnerUnavailable)
}
