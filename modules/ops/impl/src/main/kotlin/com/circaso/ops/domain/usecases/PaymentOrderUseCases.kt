package com.circaso.ops.domain.usecases

import com.circaso.ops.domain.models.Actor
import com.circaso.ops.domain.models.AuditAction
import com.circaso.ops.domain.support.AuditTrail
import com.circaso.payments.api.CashOutCursor
import com.circaso.payments.api.OpsCashOut
import com.circaso.payments.api.OpsCashOutDetail
import com.circaso.payments.api.OpsCashOutPage
import com.circaso.payments.api.PaymentOrdersAdmin
import com.circaso.shared.Network
import com.circaso.shared.Resource
import java.util.UUID

/** A network's cash-outs through a partner, newest first. */
class ListPaymentOrders(private val payments: PaymentOrdersAdmin) {
    suspend operator fun invoke(
        network: Network,
        states: Set<String>,
        limit: Int,
        after: CashOutCursor?,
    ): Resource<OpsCashOutPage> = payments.orders(network, states, limit, after)
}

class GetPaymentOrder(private val payments: PaymentOrdersAdmin) {
    suspend operator fun invoke(orderId: UUID): Resource<OpsCashOutDetail> = payments.order(orderId)
}

/** Has an order read from its partner again now. It decides nothing about the order, so no reason is asked. */
class CheckPaymentOrder(private val payments: PaymentOrdersAdmin, private val trail: AuditTrail) {
    suspend operator fun invoke(actor: Actor, orderId: UUID): Resource<OpsCashOut> =
        trail.record(
            actor,
            AuditAction.PAYMENTS_ORDER_CHECK,
            orderId.toString(),
        ) { payments.checkNow(orderId) }
}
