package com.circaso.payments.domain.usecases

import com.circaso.payments.domain.models.CallCursor
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.repositories.PartnerCallRepository
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * Tells staff about a confirmation that has not left this server for [LATE_AFTER], counted from its first try: the
 * person's USDC may be at the partner already, and nobody has told the partner so. It sends nothing; the orders (E3)
 * try again.
 */
class WatchUnsentConfirms(
    private val calls: PartnerCallRepository,
    private val alerts: PaymentAlerts,
    private val clock: Clock,
) {
    /** The orders staff were already told of by this process. */
    @Volatile
    private var said: Set<UUID> = emptySet()

    /** How many are late. */
    suspend operator fun invoke(): Int {
        val late = mutableSetOf<UUID>()
        var after: CallCursor? = null
        do {
            val page = calls.unsentConfirms(clock.instant().minus(LATE_AFTER), after, PAGE)
            for (call in page) {
                val orderId = call.key.orderId.value
                late += orderId
                if (orderId !in said) alerts.unsentConfirm(call)
            }
            after = page.lastOrNull()?.let { CallCursor(it.firstClaimedAt, it.callId) }
        } while (page.size == PAGE)
        said = late
        return late.size
    }

    private companion object {
        val LATE_AFTER: Duration = Duration.ofMinutes(5)
        const val PAGE = 100
    }
}
