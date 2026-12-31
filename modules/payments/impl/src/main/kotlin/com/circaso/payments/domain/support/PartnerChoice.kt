package com.circaso.payments.domain.support

import com.circaso.integrations.api.PartnerLimits
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PaymentPartners
import com.circaso.integrations.api.PayoutAmount
import com.circaso.integrations.api.PayoutRoute
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.ContractMatch
import com.circaso.payments.domain.models.PartnerPick
import com.circaso.payments.domain.models.PayoutWay
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.shared.Asset
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.getOrNull

/**
 * Picks who pays a payout: the first of staff's partners, in their order, that is available here, offers the route,
 * takes our own USDC contract, and whose live limits fit. Those limits are the only ones (decision 2026-12-31). A
 * partner that can't be read is passed over.
 */
class PartnerChoice(
    private val settings: SettingsBook,
    private val partners: PaymentPartners,
    private val reads: PartnerReads,
    private val contracts: RouteContracts,
    private val alerts: PaymentAlerts,
) {
    /**
     * The payout goes the [way] it was asked for or not at all: a payee is never moved to another operator, nor the
     * USDC to another chain, because an amount fits there. `payments.limit_exceeded`, with the limits of the first
     * partner that would otherwise do, when only the amount stands in the way; `payments.partner_unavailable` when
     * nobody offers the payout, or a partner lists it more than once.
     */
    suspend fun forPayout(
        network: Network,
        way: PayoutWay,
        amount: PayoutAmount,
    ): Resource<PartnerPick> {
        var outside: PartnerLimits? = null
        for (name in settings.of(network).offRampPartners) {
            val partner = partners.named(name)?.takeIf { it.isAvailable(network) } ?: continue
            val routes = usableRoutes(name, partner, network, way, amount)
            if (routes.size > 1) {
                alerts.ambiguousRoute(name, network, way)
                return Resource.error(PaymentsError.PartnerUnavailable)
            }
            val route = routes.firstOrNull() ?: continue
            val limits = reads.limits(name, partner, network, route).getOrNull()?.takeIf { it.isFor(route) } ?: continue
            if (limits.fit(amount)) return Resource.success(PartnerPick(name, partner, route, limits))
            outside = outside ?: limits
        }
        return Resource.error(
            outside?.let { PaymentsError.LimitExceeded.of(it, amount) } ?: PaymentsError.PartnerUnavailable,
        )
    }

    private suspend fun usableRoutes(
        name: String,
        partner: PaymentPartner,
        network: Network,
        way: PayoutWay,
        amount: PayoutAmount,
    ): List<PayoutRoute> =
        reads
            .routes(name, partner, network)
            .getOrNull()
            .orEmpty()
            .filter { it.serves(way, amount) && isOurContract(name, network, it) }

    /** Payouts are shillings in Kenya, from USDC: nothing else is offered, whatever a partner lists. */
    private fun PayoutRoute.serves(way: PayoutWay, amount: PayoutAmount): Boolean =
        blockchain == way.blockchain && kind == way.kind && operator == way.operator && asset == Asset.USDC &&
            countryIso == COUNTRY &&
            currency == CURRENCY &&
            when (amount) {
                is PayoutAmount.Receive -> amount.amount.currency == currency
                is PayoutAmount.Pay -> amount.amount.asset == asset
            }

    private fun isOurContract(
        partner: String,
        network: Network,
        route: PayoutRoute,
    ): Boolean {
        val match = contracts.match(network, route)
        if (match == ContractMatch.MATCHES) return true
        alerts.contractMismatch(partner, network, route.blockchain, match.name)
        return false
    }

    private fun PartnerLimits.fit(asked: PayoutAmount): Boolean =
        when (asked) {
            is PayoutAmount.Receive -> {
                val minor = asked.amount.amountMinor
                val step = receiveStep?.amountMinor ?: 1
                minor > 0 && minor in receiveMin.amountMinor..receiveMax.amountMinor && step > 0 && minor % step == 0L
            }

            is PayoutAmount.Pay -> {
                asked.amount.amountMinor.signum() > 0 && asked.amount in payMin..payMax
            }
        }

    /** Limits in another coin or currency say nothing about this route. */
    private fun PartnerLimits.isFor(route: PayoutRoute): Boolean =
        listOf(payMin, payMax).all { it.asset == route.asset } &&
            listOfNotNull(receiveMin, receiveMax, receiveStep).all { it.currency == route.currency }

    private companion object {
        const val COUNTRY = "KE"
        const val CURRENCY = "KES"
    }
}
