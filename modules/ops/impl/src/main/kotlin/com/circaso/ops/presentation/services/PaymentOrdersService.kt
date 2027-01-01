package com.circaso.ops.presentation.services

import com.circaso.ops.domain.models.Actor
import com.circaso.ops.domain.usecases.CheckPaymentOrder
import com.circaso.ops.domain.usecases.GetPaymentOrder
import com.circaso.ops.domain.usecases.ListPaymentOrders
import com.circaso.payments.api.CashOutCursor
import com.circaso.payments.api.OpsCashOut
import com.circaso.payments.api.OpsCashOutDetail
import com.circaso.payments.api.OpsCashOutPage
import com.circaso.shared.Network
import com.circaso.shared.Resource
import java.util.UUID

/** People's cash-outs through a payment partner, for staff (E3, decision 2026-12-31). */
class PaymentOrdersService(
    private val listOrders: ListPaymentOrders,
    private val getOrder: GetPaymentOrder,
    private val checkOrder: CheckPaymentOrder,
) {
    suspend fun orders(
        network: Network,
        states: Set<String>,
        limit: Int,
        after: CashOutCursor?,
    ): Resource<OpsCashOutPage> = listOrders(network, states, limit, after)

    suspend fun order(orderId: UUID): Resource<OpsCashOutDetail> = getOrder(orderId)

    suspend fun check(actor: Actor, orderId: UUID): Resource<OpsCashOut> = checkOrder(actor, orderId)
}
