package com.circaso.payments.domain.support

import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.models.TopUpReason
import com.circaso.payments.domain.models.TopUpState
import java.time.Duration
import java.time.Instant

/** When `payments.top-ups` next looks at a top-up by itself. One with somebody's shillings in it is never let go. */
internal object TopUpSchedule {
    /** How long a late payment is looked for after an order ended unpaid. The partner gives no limit of its own. */
    val LATE_WATCH: Duration = Duration.ofDays(7)

    /** The partner says it sent the USDC: this long after, it must be in the wallet. */
    val USDC_SEEN_WITHIN: Duration = Duration.ofMinutes(30)

    private val SOON = Duration.ofSeconds(10)
    private val MINUTE = Duration.ofMinutes(1)
    private val LATE_OFTEN = Duration.ofMinutes(5)
    private val HOUR = Duration.ofHours(1)
    private val BRISK_FOR = Duration.ofMinutes(10)
    private val CLOSE_FOR = Duration.ofMinutes(15)
    private val DAY = Duration.ofDays(1)

    /** Null: never by itself. */
    fun next(order: TopUp, now: Instant): Instant? {
        val age = Duration.between(order.stateSince, now)
        return when (order.state) {
            TopUpState.CREATING, TopUpState.AWAITING_PAYMENT -> {
                now.plus(SOON)
            }

            TopUpState.CHECKING, TopUpState.PAID, TopUpState.DELAYED, TopUpState.REFUNDING -> {
                now.plus(held(age))
            }

            TopUpState.COMPLETED -> {
                if (order.deposit == null) now.plus(held(age)) else null
            }

            TopUpState.REVIEW -> {
                now.plus(if (age < HOUR || isWaitingForUsdc(order, age)) MINUTE else HOUR)
            }

            TopUpState.EXPIRED, TopUpState.CANCELLED, TopUpState.FAILED -> {
                late(order, age, now)
            }

            TopUpState.REFUNDED -> {
                null
            }
        }
    }

    private fun isWaitingForUsdc(order: TopUp, age: Duration): Boolean =
        order.failureReason == TopUpReason.USDC_NOT_SEEN && age < DAY

    private fun held(age: Duration): Duration =
        when {
            age < BRISK_FOR -> SOON
            age < DAY -> MINUTE
            else -> HOUR
        }

    private fun late(
        order: TopUp,
        age: Duration,
        now: Instant,
    ): Instant? {
        if (!order.mayBeAtPartner) return null
        val step =
            when {
                age < CLOSE_FOR -> MINUTE
                age < HOUR -> LATE_OFTEN
                else -> HOUR
            }
        return now.plus(step).takeIf { it.isBefore(order.stateSince.plus(LATE_WATCH)) }
    }

    /** Whether a payment may still change an order that ended, or that a person is looking at. */
    fun isUnsettled(order: TopUp, now: Instant): Boolean =
        order.state == TopUpState.REVIEW || watchedUntil(order)?.isAfter(now) == true

    /** Until when an order that ended unpaid is still looked at; null for any other. */
    fun watchedUntil(order: TopUp): Instant? =
        order.stateSince.plus(LATE_WATCH).takeIf { order.state.isUnpaidEnd && order.mayBeAtPartner }
}
