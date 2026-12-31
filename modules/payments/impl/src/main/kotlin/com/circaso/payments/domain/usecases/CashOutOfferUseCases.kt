package com.circaso.payments.domain.usecases

import com.circaso.identity.api.SignInEmails
import com.circaso.payments.api.CashOutConsent
import com.circaso.payments.api.CashOutOffer
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.Consent
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.repositories.ConsentRepository
import com.circaso.payments.domain.support.CashOutChains
import com.circaso.payments.domain.support.CashOutGate
import com.circaso.payments.domain.support.CashOutViews
import com.circaso.payments.domain.support.PartnerChoice
import com.circaso.payments.domain.support.RoutePartner
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.getOrNull
import java.time.Clock

/** Whether a person cashes out through a partner on a network, rather than with a merchant. Asks no partner. */
class IsPartnerRoute(private val gate: CashOutGate) {
    suspend operator fun invoke(userId: UserId, network: Network): Boolean =
        gate.route(userId, network) is Resource.Success
}

/**
 * What a person on the partner route needs before selling: the live limits, or that nothing can be taken now, and what
 * they still have to do. Null for anybody else.
 */
class GetCashOutOffer(
    private val gate: CashOutGate,
    private val choice: PartnerChoice,
    private val emails: SignInEmails,
    private val views: CashOutViews,
) {
    suspend operator fun invoke(userId: UserId, network: Network): CashOutOffer? {
        val settings = gate.route(userId, network).getOrNull() ?: return null
        val partner = gate.partnerOf(userId, settings) ?: return null
        return CashOutOffer(
            partnerName = partner.wording.partnerName,
            blockchains = listOf(CashOutChains.of(network)),
            limits = limits(settings)?.let(views::of),
            isConsentRequired = partner.consent == null,
            consentVersion = partner.wording.version,
            isEmailConfirmed = emails.of(userId) != null,
        )
    }

    /** With no order left to allow, nothing can be taken, whatever the partner says. */
    private suspend fun limits(settings: PaymentSettings) =
        settings.takeIf { it.ordersAllowed > 0 }?.let {
            choice.openFor(it.network, CashOutChains.way(it.network))?.limits
        }
}

/** The wording a person is shown, and when they agreed to it. */
class GetConsent(private val gate: CashOutGate) {
    suspend operator fun invoke(userId: UserId, network: Network): Resource<CashOutConsent> {
        val settings =
            when (val route = gate.route(userId, network)) {
                is Resource.Error -> return route
                is Resource.Success -> route.data
            }
        val partner = gate.partnerOf(userId, settings) ?: return Resource.error(PaymentsError.Unavailable)
        return Resource.success(partner.toView(partner.consent))
    }
}

/**
 * Records that a person agreed to the wording that was on their screen. Any other version than the one in force is
 * `payments.consent_outdated`; agreeing again keeps the first time.
 */
class RecordConsent(private val gate: CashOutGate, private val consents: ConsentRepository, private val clock: Clock) {
    suspend operator fun invoke(
        userId: UserId,
        network: Network,
        version: String,
    ): Resource<CashOutConsent> {
        val settings =
            when (val route = gate.route(userId, network)) {
                is Resource.Error -> return route
                is Resource.Success -> route.data
            }
        val partner = gate.partnerOf(userId, settings) ?: return Resource.error(PaymentsError.Unavailable)
        if (version != partner.wording.version) return Resource.error(PaymentsError.ConsentOutdated)
        consents.record(Consent(userId, partner.name, version, clock.instant()))
        return Resource.success(partner.toView(consents.find(userId, partner.name, version)))
    }
}

private fun RoutePartner.toView(consent: Consent?) =
    CashOutConsent(
        partnerName = wording.partnerName,
        version = wording.version,
        title = wording.title,
        text = wording.text,
        shares = wording.shares,
        agreedAt = consent?.agreedAt,
    )
