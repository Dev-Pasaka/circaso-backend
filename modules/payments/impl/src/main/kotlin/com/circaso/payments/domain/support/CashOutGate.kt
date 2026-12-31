package com.circaso.payments.domain.support

import com.circaso.identity.api.AccountDirectory
import com.circaso.identity.api.AccountStatus
import com.circaso.integrations.api.MobileOperator
import com.circaso.integrations.api.PaymentPartners
import com.circaso.payments.api.CashOutPolicy
import com.circaso.payments.api.CashOutStanding
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.Consent
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.repositories.ConsentRepository
import com.circaso.shared.Network
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.UserId

/** A partner on somebody's route, with what they are told about it and whether they agreed. */
class RoutePartner(val name: String, val wording: PartnerWording, val consent: Consent?)

/**
 * Who may cash out through a partner, and with which number. [policy] answers for the block list and the identity
 * check; when nobody does, or it can't be read, nobody starts.
 */
class CashOutGate(
    private val gate: PaymentGate,
    private val partners: PaymentPartners,
    private val wordings: PartnerWordings,
    private val consents: ConsentRepository,
    private val accounts: AccountDirectory,
    private val policy: () -> CashOutPolicy?,
) {
    /**
     * The settings when [userId] cashes out through a partner on [network], `payments.unavailable` otherwise. It takes
     * the switch **and** a partner this server offers and has a wording for: turning the switch on alone takes nobody
     * away from the merchants. A partner that is down or without keys still counts, since nobody is moved back and
     * forth.
     */
    suspend fun route(userId: UserId, network: Network): Resource<PaymentSettings> =
        when (val open = gate.open(userId, network)) {
            is Resource.Error -> open
            is Resource.Success -> if (offered(open.data).isEmpty()) closed() else open
        }

    /**
     * The partner to speak of on [network]: the first one the person hasn't agreed to yet, else the first. With more
     * than one, each is agreed to on its own.
     */
    suspend fun partnerOf(userId: UserId, settings: PaymentSettings): RoutePartner? {
        val known =
            offered(settings).map { (name, wording) ->
                RoutePartner(name, wording, consents.find(userId, name, wording.version))
            }
        return known.firstOrNull { it.consent == null } ?: known.firstOrNull()
    }

    /** The partner whose wording has [version], among those offered now; null when none has. */
    suspend fun partnerWith(
        version: String,
        userId: UserId,
        settings: PaymentSettings,
    ): RoutePartner? =
        offered(settings).firstOrNull { (_, wording) -> wording.version == version }?.let { (name, wording) ->
            RoutePartner(name, wording, consents.find(userId, name, wording.version))
        }

    private fun offered(settings: PaymentSettings): List<Pair<String, PartnerWording>> =
        settings.offRampPartners.mapNotNull { name ->
            wordings.of(name)?.takeIf { partners.named(name) != null }?.let { name to it }
        }

    /** The settings when nothing about the person stops a new price or order on [network]. */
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
    suspend fun isKnownClear(userId: UserId, network: Network): Boolean {
        val asked = policy() ?: return false
        return asked.standing(userId, network) != CashOutStanding.BLOCKED
    }

    suspend fun hasOtherOrder(userId: UserId): Boolean = policy()?.hasOpenOrder(userId) ?: true

    /** The operator to pay [phone] through: only the person's own number, and only one a partner is asked to pay. */
    suspend fun operatorFor(userId: UserId, phone: PhoneNumber?): Resource<MobileOperator> {
        val operator =
            phone?.let(SafaricomNumbers::operatorOf) ?: return Resource.error(PaymentsError.PhoneUnsupported)
        val isTheirs = accounts.resolvePhones(setOf(phone))[phone] == userId
        return if (isTheirs) Resource.success(operator) else Resource.error(PaymentsError.PhoneNotYours)
    }

    private fun closed(): Resource<Nothing> = Resource.error(PaymentsError.Unavailable)
}
