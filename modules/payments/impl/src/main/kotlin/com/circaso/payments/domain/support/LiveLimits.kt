package com.circaso.payments.domain.support

import com.circaso.integrations.api.PartnerLimits
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.shared.Network
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

/**
 * What a person may cash out now, for the screen that also sells them USDC: a partner that stalls must not hold that
 * up. It is waited for [patience] and no longer; without an answer nothing can be cashed out, and for [REST] nobody
 * waits for it again. The question itself goes on, so a partner that is only slow is there for the next look.
 */
class LiveLimits(
    private val choice: PartnerChoice,
    private val alerts: PaymentAlerts,
    private val clock: Clock,
    private val patience: Duration = PATIENCE,
) {
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val asking = ConcurrentHashMap<Network, Deferred<PartnerLimits?>>()
    private val failedAt = ConcurrentHashMap<Network, Instant>()

    /** Null when no partner is known to take a cash-out on [network] now. */
    suspend fun on(network: Network): PartnerLimits? {
        val failed = failedAt[network]
        if (failed != null && clock.instant().isBefore(failed.plus(REST))) return null
        val limits = withTimeoutOrNull(patience.toMillis()) { ask(network).await() }
        if (limits == null) failedAt[network] = clock.instant()
        return limits
    }

    /** One question at a time, however many people look. */
    private fun ask(network: Network): Deferred<PartnerLimits?> =
        asking.computeIfAbsent(network) {
            background.async {
                try {
                    read(network)?.also { failedAt -= network }
                } finally {
                    asking -= network
                }
            }
        }

    private suspend fun read(network: Network): PartnerLimits? =
        try {
            choice.openFor(network, CashOutChains.way(network))?.limits
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            alerts.stuck("live limits on $network", e::class.simpleName.orEmpty())
            null
        }

    companion object {
        /** Two short reads at most, and usually none: what is known is kept for a minute. */
        val PATIENCE: Duration = Duration.ofSeconds(2)
        val REST: Duration = Duration.ofSeconds(15)
    }
}
