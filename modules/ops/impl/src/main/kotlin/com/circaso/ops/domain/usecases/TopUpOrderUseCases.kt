package com.circaso.ops.domain.usecases

import com.circaso.ops.domain.models.Actor
import com.circaso.ops.domain.models.AuditAction
import com.circaso.ops.domain.support.AuditTrail
import com.circaso.payments.api.CashOutCursor
import com.circaso.payments.api.OpsTopUp
import com.circaso.payments.api.OpsTopUpDetail
import com.circaso.payments.api.OpsTopUpPage
import com.circaso.payments.api.TopUpOrdersAdmin
import com.circaso.shared.Network
import com.circaso.shared.Resource
import java.util.UUID

/** A network's top-ups through a partner, newest first. */
class ListTopUpOrders(private val payments: TopUpOrdersAdmin) {
    suspend operator fun invoke(
        network: Network,
        states: Set<String>,
        saidPaid: Boolean,
        limit: Int,
        after: CashOutCursor?,
    ): Resource<OpsTopUpPage> = payments.orders(network, states, saidPaid, limit, after)
}

class GetTopUpOrder(private val payments: TopUpOrdersAdmin) {
    suspend operator fun invoke(orderId: UUID): Resource<OpsTopUpDetail> = payments.order(orderId)
}

/** Has a top-up read from its partner again now. It decides nothing about the order, so no reason is asked. */
class CheckTopUpOrder(private val payments: TopUpOrdersAdmin, private val trail: AuditTrail) {
    suspend operator fun invoke(actor: Actor, orderId: UUID): Resource<OpsTopUp> =
        trail.record(
            actor,
            AuditAction.PAYMENTS_TOP_UP_CHECK,
            orderId.toString(),
        ) { payments.checkNow(orderId) }
}
