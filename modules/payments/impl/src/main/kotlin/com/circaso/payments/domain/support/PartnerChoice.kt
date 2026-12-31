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
    /** A partner people can't be told about is passed over like one that isn't there. */
    private val wordings: PartnerWordings,
) {
    /**
     * The payout goes the [way] it was asked for or not at all: a payee is never moved to another operator, nor the
     * USDC to another chain, because an amount fits there. `payments.limit_exceeded`, with the limits of the first
     * partner that would otherwise do, when only the amount stands in the way; `payments.partner_unavailable` when
     * nobody offers the payout. A partner that lists it more than once ends the search, so no later one is tried.
     */
    suspend fun forPayout(
        network: Network,
        way: PayoutWay,
        amount: PayoutAmount,
    ): Resource<PartnerPick> {
        var outside: PartnerLimits? = null
        for (name in settings.of(network).offRampPartners) {
            val partner = usable(name, network) ?: continue
            val routes = usableRoutes(name, partner, network) { it.serves(way, amount) }
            if (routes.size > 1) {
                alerts.ambiguousRoute(name, network, way)
                break
            }
            val route = routes.firstOrNull() ?: continue
            val limits =
                reads.limits(name, partner, network, route).getOrNull()?.takeIf { RouteRules.areFor(it, route) }
                    ?: continue
            if (limits.fit(amount)) return Resource.success(PartnerPick(name, partner, route, limits))
            outside = outside ?: limits
        }
        return Resource.error(
            outside?.let { PaymentsError.LimitExceeded.of(it, amount) } ?: PaymentsError.PartnerUnavailable,
        )
    }

    /** Staff's partners that can be asked on [network], in their order. Asks none of them. */
    suspend fun askable(network: Network): List<String> =
        settings.of(network).offRampPartners.filter { usable(it, network) != null }

    /** What [name] takes now for payouts that [way], whatever the amount; null when it takes none. */
    suspend fun limitsAt(
        name: String,
        network: Network,
        way: PayoutWay,
    ): PartnerLimits? {
        val partner = usable(name, network) ?: return null
        val route = usableRoutes(name, partner, network) { it.serves(way) }.singleOrNull() ?: return null
        return reads.limits(name, partner, network, route).getOrNull()?.takeIf { RouteRules.areFor(it, route) }
    }

    private fun usable(name: String, network: Network): PaymentPartner? =
        partners.named(name)?.takeIf { it.isAvailable(network) && wordings.of(name) != null }

    private suspend fun usableRoutes(
        name: String,
        partner: PaymentPartner,
        network: Network,
        serves: (PayoutRoute) -> Boolean,
    ): List<PayoutRoute> =
        reads
            .routes(name, partner, network)
            .getOrNull()
            .orEmpty()
            .filter { serves(it) && isOurContract(name, network, it) }

    private fun PayoutRoute.serves(way: PayoutWay): Boolean =
        blockchain == way.blockchain && kind == way.kind && operator == way.operator &&
            RouteRules.isUsdcToShillings(this)

    private fun PayoutRoute.serves(way: PayoutWay, amount: PayoutAmount): Boolean =
        serves(way) &&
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
}
