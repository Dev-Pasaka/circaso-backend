package com.circaso.payments.domain.support

import com.circaso.integrations.api.PartnerLimits
import com.circaso.integrations.api.TopUpLimits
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
 * up, nor hide the next one. All are asked at once and the first in staff's order that answers counts. They are waited
 * for [patience] and no longer, and one without an answer isn't waited for again for [REST]. Its question goes on, so a
 * partner that is only slow is there for the next look.
 */
class LiveLimits(
    choice: PartnerChoice,
    alerts: PaymentAlerts,
    clock: Clock,
    patience: Duration = PATIENCE,
) : FirstLimits<PartnerLimits>(
        askable = choice::askable,
        read = { partner, network -> choice.limitsAt(partner, network, CashOutChains.way(network)) },
        alerts = alerts,
        clock = clock,
        patience = patience,
    ) {
    companion object {
        /** Two short reads at most, and usually none: what is known is kept for a minute. */
        val PATIENCE: Duration = Duration.ofSeconds(2)
        val REST: Duration = Duration.ofSeconds(15)
    }
}

/** [LiveLimits] for topping up. */
class LiveTopUpLimits(
    choice: TopUpChoice,
    alerts: PaymentAlerts,
    clock: Clock,
    patience: Duration = LiveLimits.PATIENCE,
) : FirstLimits<TopUpLimits>(
        askable = choice::askable,
        read = choice::limitsAt,
        alerts = alerts,
        clock = clock,
        patience = patience,
    )

/** How both of them ask: [askable] names the partners in staff's order and [read] asks one of them. */
abstract class FirstLimits<T : Any>(
    private val askable: suspend (Network) -> List<String>,
    private val read: suspend (String, Network) -> T?,
    private val alerts: PaymentAlerts,
    private val clock: Clock,
    private val patience: Duration,
) {
    private data class Asked(val network: Network, val partner: String)

    private val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val asking = ConcurrentHashMap<Asked, Deferred<T?>>()
    private val failedAt = ConcurrentHashMap<Asked, Instant>()

    /** Null when no partner is known to take a cash-out on [network] now. */
    suspend fun on(network: Network): T? {
        val questions =
            askable(network)
                .map { Asked(network, it) }
                .filterNot(::isResting)
                .map { it to ask(it) }
        val inOrder = withTimeoutOrNull(patience.toMillis()) { questions.firstNotNullOfOrNull { it.second.await() } }
        // One is still silent. The others have had as long to answer.
        val limits = inOrder ?: questions.firstNotNullOfOrNull { (_, answer) -> answer.now() }
        for ((asked, answer) in questions) {
            val given = answer.now()
            if (given == null) {
                failedAt[asked] = clock.instant()
            } else if (given == limits) {
                break
            }
        }
        return limits
    }

    private fun isResting(asked: Asked): Boolean =
        failedAt[asked]?.let { clock.instant().isBefore(it.plus(LiveLimits.REST)) } == true

    /** Null too while there is no answer yet. */
    private suspend fun Deferred<T?>.now(): T? = if (isCompleted) await() else null

    /** One question to a partner at a time, however many people look. */
    private fun ask(asked: Asked): Deferred<T?> =
        asking.computeIfAbsent(asked) {
            background.async {
                try {
                    answerOf(asked)?.also { failedAt -= asked }
                } finally {
                    asking -= asked
                }
            }
        }

    private suspend fun answerOf(asked: Asked): T? =
        try {
            read(asked.partner, asked.network)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            alerts.stuck("live limits of ${asked.partner} on ${asked.network}", e::class.simpleName.orEmpty())
            null
        }
}
