package com.circaso.payments.domain.support

import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutState
import java.time.Duration
import java.time.Instant

/**
 * When `payments.cash-outs` next looks at an order by itself, though events and webhooks usually come first. An order
 * with somebody's USDC in it is looked at for as long as it isn't over.
 */
internal object CheckSchedule {
    /** One left in `CREATING` this long was cut off: longer than any request to a partner may take. */
    val CREATING_CUT_OFF: Duration = Duration.ofMinutes(2)

    /** How long a payment that lands late is looked for after an order ended unpaid. */
    val LATE_WATCH: Duration = Duration.ofHours(72)

    private val SOON = Duration.ofSeconds(10)
    private val MINUTE = Duration.ofMinutes(1)
    private val LATE_OFTEN = Duration.ofMinutes(5)
    private val HOUR = Duration.ofHours(1)
    private val BRISK_FOR = Duration.ofMinutes(10)

    /** While the person is likely still looking at the screen; a webhook usually comes first. */
    private val WATCHED_FOR = Duration.ofMinutes(2)
    private val WATCHED = Duration.ofSeconds(15)

    /** Null: never by itself. */
    fun next(order: CashOut, now: Instant): Instant? =
        when (order.state) {
            CashOutState.CREATING -> {
                maxOf(order.createdAt.plus(CREATING_CUT_OFF), now)
            }

            CashOutState.AWAITING_TRANSFER -> {
                now.plus(SOON)
            }

            CashOutState.EXPIRED, CashOutState.CANCELLED -> {
                late(order, now)
            }

            CashOutState.FUNDED, CashOutState.PAYING_OUT, CashOutState.REFUNDING, CashOutState.REVIEW -> {
                held(
                    order,
                    now,
                )
            }

            CashOutState.COMPLETED, CashOutState.REFUNDED, CashOutState.FAILED -> {
                null
            }
        }

    private fun late(order: CashOut, now: Instant): Instant? {
        val step = if (now.isBefore(order.payBy.plus(HOUR))) LATE_OFTEN else HOUR
        return now.plus(step).takeIf { it.isBefore(order.payBy.plus(LATE_WATCH)) }
    }

    private fun held(order: CashOut, now: Instant): Instant {
        val since = order.funding?.at ?: order.payBy
        return when {
            order.state == CashOutState.FUNDED && now.isBefore(since.plus(BRISK_FOR)) -> now.plus(SOON)
            order.state != CashOutState.REVIEW && now.isBefore(since.plus(WATCHED_FOR)) -> now.plus(WATCHED)
            now.isBefore(since.plus(LATE_WATCH)) -> now.plus(MINUTE)
            else -> now.plus(HOUR)
        }
    }
}
