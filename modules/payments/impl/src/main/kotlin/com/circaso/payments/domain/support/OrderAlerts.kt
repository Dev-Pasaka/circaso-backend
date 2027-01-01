package com.circaso.payments.domain.support

import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.ports.OrderAlert
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.ports.TopUpAlert
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Tells staff about what stays wrong with an order, once a process: the job finds it again at every look. Each server,
 * and one that was restarted, says it for itself, so nothing is lost when the first stops before it could.
 */
class OrderAlerts(private val alerts: PaymentAlerts, private val clock: Clock) {
    /** [what] is an [OrderAlert] or a [TopUpAlert]. */
    private data class About(val orderId: PaymentOrderId, val what: Enum<*>)

    /** [seenAt]: when it was last found wrong. */
    private data class Said(val detail: String, val seenAt: Instant)

    private val said = ConcurrentHashMap<About, Said>()

    /** How many things are remembered. */
    val size: Int get() = said.size

    fun once(
        what: OrderAlert,
        order: CashOut,
        detail: String? = null,
    ) = once(About(order.orderId, what), detail) { alerts.order(what, order, detail) }

    fun once(
        what: TopUpAlert,
        order: TopUp,
        detail: String? = null,
    ) = once(About(order.orderId, what), detail) { alerts.topUp(what, order, detail) }

    private fun once(
        about: About,
        detail: String?,
        say: () -> Unit,
    ) {
        val now = clock.instant()
        val before = said.put(about, Said(detail.orEmpty(), now))
        if (before?.detail == detail.orEmpty()) return
        // Only something new makes the list longer, so that is when it is tidied.
        said.values.removeIf { it.seenAt.isBefore(now.minus(KEPT)) }
        say()
    }

    /** It is over: should it come back, it is said again. */
    fun over(what: OrderAlert, orderId: PaymentOrderId) {
        said -= About(orderId, what)
    }

    fun over(what: TopUpAlert, orderId: PaymentOrderId) {
        said -= About(orderId, what)
    }

    companion object {
        /** Longer than any job lets pass between two looks at an order that is still wrong. */
        val KEPT: Duration = Duration.ofHours(24)
    }
}
