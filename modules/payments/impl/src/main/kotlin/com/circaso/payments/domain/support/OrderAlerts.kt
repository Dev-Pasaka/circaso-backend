package com.circaso.payments.domain.support

import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.ports.OrderAlert
import com.circaso.payments.domain.ports.PaymentAlerts
import java.util.concurrent.ConcurrentHashMap

/**
 * Tells staff about what stays wrong with an order, once a process: the job finds it again at every look. Each server,
 * and one that was restarted, says it for itself, so nothing is lost when the first stops before it could.
 */
class OrderAlerts(private val alerts: PaymentAlerts) {
    private data class About(val orderId: PaymentOrderId, val what: OrderAlert)

    /** The detail that was said last. */
    private val said = ConcurrentHashMap<About, String>()

    fun once(
        what: OrderAlert,
        order: CashOut,
        detail: String? = null,
    ) {
        if (said.put(About(order.orderId, what), detail.orEmpty()) !=
            detail.orEmpty()
        ) {
            alerts.order(what, order, detail)
        }
    }

    /** It is over: should it come back, it is said again. */
    fun over(what: OrderAlert, orderId: PaymentOrderId) {
        said -= About(orderId, what)
    }
}
