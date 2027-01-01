package com.circaso.payments.domain.usecases

import com.circaso.integrations.api.OneTimeCode
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PaymentPartners
import com.circaso.integrations.api.PayoutRoute
import com.circaso.integrations.api.TopUpPartner
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.PartnerCheck
import com.circaso.payments.domain.models.RouteCheck
import com.circaso.payments.domain.models.TopUpCheck
import com.circaso.payments.domain.models.TopUpRouteCheck
import com.circaso.payments.domain.support.PartnerReads
import com.circaso.payments.domain.support.RouteContracts
import com.circaso.payments.domain.support.RouteRules
import com.circaso.payments.domain.support.problemCode
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.getOrNull

/**
 * What a partner offers right now, for staff to look at before opening anything: its routes, whether its USDC is ours,
 * its limits, and why a route is never used. It asks the partner live, and only reads: no quote, no order, and nobody is named.
 */
class CheckPartner(
    private val partners: PaymentPartners,
    private val reads: PartnerReads,
    private val contracts: RouteContracts,
) {
    suspend operator fun invoke(name: String, network: Network): Resource<PartnerCheck> {
        val partner = partners.named(name) ?: return Resource.error(PaymentsError.PartnerUnknown)
        if (!partner.isAvailable(network)) {
            return Resource.success(PartnerCheck(name, network, false, null, emptyList()))
        }
        val topUps = partner.topUps?.let { topUps(name, it, network) }
        val check =
            when (val read = reads.routes(name, partner, network, isLive = true)) {
                is Resource.Success -> {
                    val routes = read.data.map { check(name, partner, network, it, read.data) }
                    PartnerCheck(name, network, true, null, routes, topUps)
                }

                is Resource.Error -> {
                    PartnerCheck(name, network, true, read.error.problemCode(), emptyList(), topUps)
                }
            }
        return Resource.success(check)
    }

    private suspend fun check(
        name: String,
        partner: PaymentPartner,
        network: Network,
        route: PayoutRoute,
        all: List<PayoutRoute>,
    ): RouteCheck {
        val read = reads.limits(name, partner, network, route, isLive = true)
        val limits = read.getOrNull()
        return RouteCheck(
            route = route,
            contract = contracts.match(network, route),
            limits = limits,
            problem = (read as? Resource.Error)?.error?.problemCode(),
            closed = RouteRules.closureOf(route, all, network, limits) { contracts.match(network, it) },
        )
    }

    private suspend fun topUps(
        name: String,
        partner: TopUpPartner,
        network: Network,
    ): TopUpCheck {
        val code = partner.oneTimeCode(network).getOrNull() ?: OneTimeCode.UNKNOWN
        return when (val read = reads.topUpRoutes(name, partner, network, isLive = true)) {
            is Resource.Success -> {
                TopUpCheck(null, code, read.data.map { topUp(name, partner, network, it, read.data) })
            }

            is Resource.Error -> {
                TopUpCheck(read.error.problemCode(), code, emptyList())
            }
        }
    }

    private suspend fun topUp(
        name: String,
        partner: TopUpPartner,
        network: Network,
        route: PayoutRoute,
        all: List<PayoutRoute>,
    ): TopUpRouteCheck {
        val read = reads.topUpLimits(name, partner, network, route, isLive = true)
        val limits = read.getOrNull()
        val check =
            RouteCheck(
                route = route,
                contract = contracts.match(network, route),
                limits = null,
                problem = (read as? Resource.Error)?.error?.problemCode(),
                closed = RouteRules.topUpClosureOf(route, all, network, limits) { contracts.match(network, it) },
            )
        return TopUpRouteCheck(check, limits)
    }
}
