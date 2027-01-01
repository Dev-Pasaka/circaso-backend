package com.circaso.payments.domain.usecases

import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.models.CallCursor
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CallOutcome
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.repositories.PartnerCallRepository
import java.time.Clock
import java.time.Duration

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
    private var said: Set<PaymentOrderId> = emptySet()

    /** How many are late. */
    suspend operator fun invoke(): Int {
        val late = mutableSetOf<PaymentOrderId>()
        var after: CallCursor? = null
        do {
            val page = calls.unsentConfirms(clock.instant().minus(LATE_AFTER), after, PAGE)
            for (call in page) {
                val orderId = call.key.orderId
                late += orderId
                if (orderId !in said) alerts.unsentConfirm(call)
            }
            after = page.lastOrNull()?.let { CallCursor(it.firstClaimedAt, it.callId) }
        } while (page.size == PAGE)
        said = late + (said - late).filterNot { isOver(it) }
        return late.size
    }

    /**
     * Whether the confirmation ended some other way. One being sent again right now has not: it may fail once more, and
     * staff already know of it.
     */
    private suspend fun isOver(orderId: PaymentOrderId): Boolean {
        val outcome = calls.find(orderId, CallKind.CONFIRM_DEPOSIT)?.outcome ?: return true
        return outcome.isSettled && outcome != CallOutcome.NOT_SENT
    }

    private companion object {
        val LATE_AFTER: Duration = Duration.ofMinutes(5)
        const val PAGE = 100
    }
}
