package com.circaso.payments.domain.support

import com.circaso.integrations.api.MobileOperator
import com.circaso.integrations.api.PaymentPartners
import com.circaso.integrations.api.PayoutKind
import com.circaso.integrations.api.PayoutRoute
import com.circaso.integrations.api.TopUpAmount
import com.circaso.integrations.api.TopUpLimits
import com.circaso.integrations.api.TopUpPartner
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.ContractMatch
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.shared.Asset
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.getOrNull

/** The partner a top-up goes to: its [route] sends our own USDC and [limits] fit the amount. */
class TopUpPick(
    val name: String,
    val partner: TopUpPartner,
    val route: PayoutRoute,
    val limits: TopUpLimits,
)

/**
 * [PartnerChoice] for topping up: the first of staff's partners that is here, takes shillings from a Safaricom M-Pesa,
 * sends our own USDC on the one chain we use, and whose live limits fit. Those limits are the only ones.
 */
class TopUpChoice(
    private val settings: SettingsBook,
    private val partners: PaymentPartners,
    private val reads: PartnerReads,
    private val contracts: RouteContracts,
    private val alerts: PaymentAlerts,
    private val wordings: TopUpWordings,
) {
    suspend fun forTopUp(network: Network, amount: TopUpAmount): Resource<TopUpPick> {
        var outside: TopUpLimits? = null
        for (name in settings.of(network).onRampPartners) {
            val partner = usable(name, network) ?: continue
            val route = routeOf(name, partner, network) ?: continue
            val limits = reads.topUpLimits(name, partner, network, route).getOrNull() ?: continue
            if (!RouteRules.areFor(limits, route)) continue
            if (limits.fit(amount)) return Resource.success(TopUpPick(name, partner, route, limits))
            outside = outside ?: limits
        }
        return Resource.error(
            outside?.let { PaymentsError.TopUpLimitExceeded.of(it, amount) } ?: PaymentsError.PartnerUnavailable,
        )
    }

    /** Staff's partners that can be asked on [network], in their order. Asks none of them. */
    suspend fun askable(network: Network): List<String> =
        settings.of(network).onRampPartners.filter { usable(it, network) != null }

    suspend fun limitsAt(name: String, network: Network): TopUpLimits? {
        val partner = usable(name, network) ?: return null
        val route = routeOf(name, partner, network) ?: return null
        return reads.topUpLimits(name, partner, network, route).getOrNull()?.takeIf { RouteRules.areFor(it, route) }
    }

    /** [partner] as far as [network] and its wording go. */
    suspend fun usable(name: String, network: Network): TopUpPartner? {
        val isShown = wordings.shownIn(settings.of(network).onRampState, name) != null
        return partners.named(name)?.takeIf { isShown && it.isAvailable(network) }?.topUps
    }

    /** The one way in: a partner that lists several isn't guessed about. */
    private suspend fun routeOf(
        name: String,
        partner: TopUpPartner,
        network: Network,
    ): PayoutRoute? {
        val routes =
            reads
                .topUpRoutes(name, partner, network)
                .getOrNull()
                .orEmpty()
                .filter { it.isOurs(network) && isOurContract(name, network, it) }
        if (routes.size > 1) alerts.ambiguousRoute(name, network, CashOutChains.way(network))
        return routes.singleOrNull()
    }

    private fun PayoutRoute.isOurs(network: Network): Boolean =
        blockchain == CashOutChains.of(network) && kind == PayoutKind.MOBILE_MONEY &&
            operator == MobileOperator.SAFARICOM && RouteRules.isUsdcToShillings(this)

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

    private fun TopUpLimits.fit(asked: TopUpAmount): Boolean =
        when (asked) {
            is TopUpAmount.Pay -> {
                val minor = asked.amount.amountMinor
                val step = payStep?.amountMinor ?: 1
                minor > 0 && minor in payMin.amountMinor..payMax.amountMinor && step > 0 && minor % step == 0L
            }

            is TopUpAmount.Receive -> {
                asked.amount.asset == Asset.USDC && asked.amount.amountMinor.signum() > 0 &&
                    asked.amount in receiveMin..receiveMax
            }
        }
}
