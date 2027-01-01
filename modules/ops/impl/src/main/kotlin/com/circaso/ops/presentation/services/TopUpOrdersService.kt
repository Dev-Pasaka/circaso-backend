package com.circaso.ops.presentation.services

import com.circaso.ops.domain.models.Actor
import com.circaso.ops.domain.usecases.CheckTopUpOrder
import com.circaso.ops.domain.usecases.GetTopUpOrder
import com.circaso.ops.domain.usecases.ListTopUpOrders
import com.circaso.payments.api.CashOutCursor
import com.circaso.payments.api.OpsTopUp
import com.circaso.payments.api.OpsTopUpDetail
import com.circaso.payments.api.OpsTopUpPage
import com.circaso.shared.Network
import com.circaso.shared.Resource
import java.util.UUID

/** People's top-ups through a payment partner, for staff (E3, decision 2026-12-31). */
class TopUpOrdersService(
    private val listOrders: ListTopUpOrders,
    private val getOrder: GetTopUpOrder,
    private val checkOrder: CheckTopUpOrder,
) {
    suspend fun orders(
        network: Network,
        states: Set<String>,
        saidPaid: Boolean,
        limit: Int,
        after: CashOutCursor?,
    ): Resource<OpsTopUpPage> = listOrders(network, states, saidPaid, limit, after)

    suspend fun order(orderId: UUID): Resource<OpsTopUpDetail> = getOrder(orderId)

    suspend fun check(actor: Actor, orderId: UUID): Resource<OpsTopUp> = checkOrder(actor, orderId)
}
