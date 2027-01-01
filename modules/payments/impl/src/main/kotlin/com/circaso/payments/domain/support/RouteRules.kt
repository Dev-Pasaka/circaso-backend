package com.circaso.payments.domain.support

import com.circaso.integrations.api.MobileOperator
import com.circaso.integrations.api.PartnerLimits
import com.circaso.integrations.api.PayoutKind
import com.circaso.integrations.api.PayoutRoute
import com.circaso.integrations.api.TopUpLimits
import com.circaso.payments.domain.models.ContractMatch
import com.circaso.payments.domain.models.RouteClosure
import com.circaso.shared.Asset
import com.circaso.shared.Network

/**
 * What a partner's route must be before anybody is paid through it, whoever is asking: [PartnerChoice] uses only what
 * passes, and staff are told what didn't, by the same rules.
 */
internal object RouteRules {
    private const val COUNTRY = "KE"
    private const val CURRENCY = "KES"

    /** Payouts are shillings in Kenya, from USDC: nothing else is offered, whatever a partner lists. */
    fun isUsdcToShillings(route: PayoutRoute): Boolean =
        route.asset == Asset.USDC && route.countryIso == COUNTRY && route.currency == CURRENCY

    /** Limits in another coin or currency say nothing about this route. */
    fun areFor(limits: PartnerLimits, route: PayoutRoute): Boolean =
        listOf(limits.payMin, limits.payMax).all { it.asset == route.asset } &&
            listOfNotNull(
                limits.receiveMin,
                limits.receiveMax,
                limits.receiveStep,
            ).all { it.currency == route.currency }

    fun areFor(limits: TopUpLimits, route: PayoutRoute): Boolean =
        listOf(limits.receiveMin, limits.receiveMax).all { it.asset == route.asset } &&
            listOfNotNull(limits.payMin, limits.payMax, limits.payStep).all { it.currency == route.currency }

    /** [closureOf] for a top-up's [route]. */
    fun topUpClosureOf(
        route: PayoutRoute,
        all: List<PayoutRoute>,
        network: Network,
        limits: TopUpLimits?,
        matchOf: (PayoutRoute) -> ContractMatch,
    ): RouteClosure? =
        closureOf(route, all, network, null, matchOf)
            ?: RouteClosure.OPERATOR_NOT_USED.takeIf {
                route.kind != PayoutKind.MOBILE_MONEY || route.operator != MobileOperator.SAFARICOM
            }
            ?: RouteClosure.LIMITS_UNUSABLE.takeIf { limits != null && !areFor(limits, route) }

    /**
     * Why [route] is never used, among [all] the partner lists; null when it is. [matchOf] compares a route's coin
     * with ours. Its [limits] are null when they couldn't be read, which closes nothing for good.
     */
    fun closureOf(
        route: PayoutRoute,
        all: List<PayoutRoute>,
        network: Network,
        limits: PartnerLimits?,
        matchOf: (PayoutRoute) -> ContractMatch,
    ): RouteClosure? =
        when {
            !isUsdcToShillings(route) -> RouteClosure.NOT_USDC_TO_KES
            route.blockchain != CashOutChains.of(network) -> RouteClosure.CHAIN_NOT_USED
            route.kind == PayoutKind.MOBILE_MONEY && route.operator == null -> RouteClosure.OPERATOR_UNKNOWN
            matchOf(route) == ContractMatch.DIFFERS -> RouteClosure.CONTRACT_DIFFERS
            matchOf(route) == ContractMatch.NOT_SET -> RouteClosure.CONTRACT_NOT_SET
            isListedTwice(route, all, matchOf) -> RouteClosure.LISTED_TWICE
            limits != null && !areFor(limits, route) -> RouteClosure.LIMITS_UNUSABLE
            else -> null
        }

    private fun isListedTwice(
        route: PayoutRoute,
        all: List<PayoutRoute>,
        matchOf: (PayoutRoute) -> ContractMatch,
    ): Boolean =
        all.count {
            it.blockchain == route.blockchain &&
                it.kind == route.kind &&
                it.operator == route.operator &&
                isUsdcToShillings(it) &&
                matchOf(it) == ContractMatch.MATCHES
        } > 1
}
