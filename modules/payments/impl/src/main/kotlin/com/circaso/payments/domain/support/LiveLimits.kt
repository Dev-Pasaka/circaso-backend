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
 * up, nor hide the next one. All are asked at once and the first in staff's order that answers counts. They are waited
 * for [patience] and no longer, and one without an answer isn't waited for again for [REST]. Its question goes on, so a
 * partner that is only slow is there for the next look.
 */
class LiveLimits(
    private val choice: PartnerChoice,
    private val alerts: PaymentAlerts,
    private val clock: Clock,
    private val patience: Duration = PATIENCE,
) {
    private data class Asked(val network: Network, val partner: String)

    private val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val asking = ConcurrentHashMap<Asked, Deferred<PartnerLimits?>>()
    private val failedAt = ConcurrentHashMap<Asked, Instant>()

    /** Null when no partner is known to take a cash-out on [network] now. */
    suspend fun on(network: Network): PartnerLimits? {
        val questions =
            choice
                .askable(network)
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
        failedAt[asked]?.let { clock.instant().isBefore(it.plus(REST)) } == true

    /** Null too while there is no answer yet. */
    private suspend fun Deferred<PartnerLimits?>.now(): PartnerLimits? = if (isCompleted) await() else null

    /** One question to a partner at a time, however many people look. */
    private fun ask(asked: Asked): Deferred<PartnerLimits?> =
        asking.computeIfAbsent(asked) {
            background.async {
                try {
                    read(asked)?.also { failedAt -= asked }
                } finally {
                    asking -= asked
                }
            }
        }

    private suspend fun read(asked: Asked): PartnerLimits? =
        try {
            choice.limitsAt(asked.partner, asked.network, CashOutChains.way(asked.network))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            alerts.stuck("live limits of ${asked.partner} on ${asked.network}", e::class.simpleName.orEmpty())
            null
        }

    companion object {
        /** Two short reads at most, and usually none: what is known is kept for a minute. */
        val PATIENCE: Duration = Duration.ofSeconds(2)
        val REST: Duration = Duration.ofSeconds(15)
    }
}
