package com.circaso.payments.domain.support

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerLimits
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PayoutRoute
import com.circaso.integrations.api.TopUpLimits
import com.circaso.integrations.api.TopUpPartner
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.shared.Network
import com.circaso.shared.Resource
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * A partner's routes and limits, kept in memory for [maxAge] so a screen of quotes doesn't ask for them each time. A
 * failed read isn't kept, and an old answer is never used in its place: limits move with the rate, and a payout made
 * under yesterday's would be refused after the person agreed to it.
 */
class PartnerReads(
    private val alerts: PaymentAlerts,
    private val clock: Clock,
    private val maxAge: Duration = MAX_AGE,
) {
    private class Held<T>(val value: T, val at: Instant)

    private data class RoutesKey(val partner: String, val network: Network)

    private data class LimitsKey(val partner: String, val network: Network, val route: PayoutRoute)

    private val routes = ConcurrentHashMap<RoutesKey, Held<List<PayoutRoute>>>()
    private val topUpRoutes = ConcurrentHashMap<RoutesKey, Held<List<PayoutRoute>>>()
    private val topUpLimits = ConcurrentHashMap<LimitsKey, Held<TopUpLimits>>()
    private val limits = ConcurrentHashMap<LimitsKey, Held<PartnerLimits>>()

    /** The routes of [partner], known here as [name]; [isLive] asks it now whatever is kept. */
    suspend fun routes(
        name: String,
        partner: PaymentPartner,
        network: Network,
        isLive: Boolean = false,
    ): Resource<List<PayoutRoute>> =
        kept(routes, RoutesKey(name, network), name, network, isLive) { partner.payoutRoutes(network) }

    /** The limits of [partner] on [route]; [isLive] asks it now whatever is kept. */
    suspend fun limits(
        name: String,
        partner: PaymentPartner,
        network: Network,
        route: PayoutRoute,
        isLive: Boolean = false,
    ): Resource<PartnerLimits> =
        kept(limits, LimitsKey(name, network, route), name, network, isLive) { partner.limits(network, route) }

    /** [routes] the other way round: where a top-up may be paid from. */
    suspend fun topUpRoutes(
        name: String,
        partner: TopUpPartner,
        network: Network,
        isLive: Boolean = false,
    ): Resource<List<PayoutRoute>> =
        kept(topUpRoutes, RoutesKey(name, network), name, network, isLive) { partner.routes(network) }

    suspend fun topUpLimits(
        name: String,
        partner: TopUpPartner,
        network: Network,
        route: PayoutRoute,
        isLive: Boolean = false,
    ): Resource<TopUpLimits> =
        kept(topUpLimits, LimitsKey(name, network, route), name, network, isLive) { partner.limits(network, route) }

    private suspend fun <K : Any, T> kept(
        held: ConcurrentHashMap<K, Held<T>>,
        key: K,
        partner: String,
        network: Network,
        isLive: Boolean,
        read: suspend () -> Resource<T>,
    ): Resource<T> {
        // The age counts from when the partner was asked, not from when its answer arrived.
        val asked = clock.instant()
        val current = held[key]
        if (!isLive && current != null &&
            asked.isBefore(current.at.plus(maxAge))
        ) {
            return Resource.success(current.value)
        }
        val answer = read()
        when (answer) {
            is Resource.Success -> {
                held[key] = Held(answer.data, asked)
            }

            is Resource.Error -> {
                val refusal = answer.error as? IntegrationError.PartnerRefused
                refusal?.let { alerts.refused(partner, network, it.reason) }
            }
        }
        return answer
    }

    companion object {
        val MAX_AGE: Duration = Duration.ofSeconds(60)
    }
}
