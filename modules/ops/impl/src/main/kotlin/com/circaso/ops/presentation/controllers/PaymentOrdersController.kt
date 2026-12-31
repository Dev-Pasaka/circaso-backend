package com.circaso.ops.presentation.controllers

import com.circaso.ops.domain.models.Permission
import com.circaso.ops.domain.support.OpsSettings
import com.circaso.ops.presentation.dto.PaymentOrderDetailResponse
import com.circaso.ops.presentation.dto.PaymentOrderDto
import com.circaso.ops.presentation.dto.PaymentOrdersResponse
import com.circaso.ops.presentation.mappers.FORBIDDEN
import com.circaso.ops.presentation.mappers.MALFORMED
import com.circaso.ops.presentation.mappers.PAGED
import com.circaso.ops.presentation.mappers.TAG_PAYMENTS
import com.circaso.ops.presentation.mappers.actor
import com.circaso.ops.presentation.mappers.malformed
import com.circaso.ops.presentation.mappers.pageLimit
import com.circaso.ops.presentation.mappers.parsePaymentOrderId
import com.circaso.ops.presentation.mappers.paymentOrderCursor
import com.circaso.ops.presentation.mappers.query
import com.circaso.ops.presentation.mappers.roles
import com.circaso.ops.presentation.mappers.toDto
import com.circaso.ops.presentation.mappers.toResponse
import com.circaso.ops.presentation.services.PaymentOrdersService
import com.circaso.shared.Resource
import com.circaso.shared.flatMap
import com.circaso.shared.map
import com.circaso.shared.networkFilter
import com.circaso.web.NoBody
import com.circaso.web.docs
import com.circaso.web.respondDefault
import com.circaso.web.staffOnly
import com.circaso.web.toDefaultResponse
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

private const val ORDER_NOT_FOUND = "payments.order_not_found"

/**
 * People's cash-outs through a payment partner (E3, decision 2026-12-31): staff read them, and ADMIN may have one read
 * from the partner again. Nobody settles an order here: only the partner's own answer pays or refunds one.
 */
fun Route.paymentOrdersController(orders: PaymentOrdersService, settings: OpsSettings) {
    route("/ops/payments/orders") {
        staffOnly(Permission.PAYMENTS_READ.roles) {
            paymentOrderList(orders, settings)
            paymentOrderDetail(orders)
        }
        staffOnly(Permission.PAYMENTS_MANAGE.roles) { paymentOrderCheck(orders) }
    }
}

private suspend fun ApplicationCall.ordersPage(
    orders: PaymentOrdersService,
    settings: OpsSettings,
): Resource<PaymentOrdersResponse> {
    val network = networkFilter() ?: return malformed("network", "is required: MAINNET or TESTNET")
    val states = setOfNotNull(query("state")?.uppercase())
    return pageLimit(settings).flatMap { limit ->
        paymentOrderCursor(query("cursor"))
            .flatMap { orders.orders(network, states, limit, it) }
            .map { it.toResponse(network, limit) }
    }
}

private fun Route.paymentOrderList(orders: PaymentOrdersService, settings: OpsSettings) {
    get {
        call.respondDefault(call.ordersPage(orders, settings).toDefaultResponse { it })
    }.docs<NoBody, PaymentOrdersResponse>(
        "OPS · Cash-outs through a payment partner",
        TAG_PAYMENTS,
        listOf(MALFORMED, FORBIDDEN),
        notes =
            "${roles("FINANCE", "ADMIN")} `?network=MAINNET|TESTNET` is required. Newest first. $PAGED `?state=` " +
                "narrows to one state; `REVIEW` waits for a person. `atRiskMinor` is the USDC people have sent that " +
                "is neither paid out nor back, on the whole network. The payee is always masked.",
    )
}

private fun Route.paymentOrderDetail(orders: PaymentOrdersService) {
    get("{orderId}") {
        val result = parsePaymentOrderId(call.parameters["orderId"]).flatMap { orders.order(it) }
        call.respondDefault(result.toDefaultResponse { it.toResponse() })
    }.docs<NoBody, PaymentOrderDetailResponse>(
        "OPS · A cash-out and its history",
        TAG_PAYMENTS,
        listOf(ORDER_NOT_FOUND, MALFORMED, FORBIDDEN),
        notes =
            "${roles("FINANCE", "ADMIN")} `events` oldest first. `calls` are the requests to the partner that are " +
                "never repeated, with how each ended.",
    )
}

private fun Route.paymentOrderCheck(orders: PaymentOrdersService) {
    post("{orderId}/check") {
        val result = parsePaymentOrderId(call.parameters["orderId"]).flatMap { orders.check(call.actor(), it) }
        call.respondDefault(result.toDefaultResponse { it.toDto() })
    }.docs<NoBody, PaymentOrderDto>(
        "OPS · Read a cash-out from the partner again now",
        TAG_PAYMENTS,
        listOf(ORDER_NOT_FOUND, "payments.order_over", MALFORMED, FORBIDDEN),
        notes =
            "${roles("ADMIN")} No body. Audited. The app's server reads the partner's order within about ten " +
                "seconds; the answer is the order as it was before, so read it again. It never pays, refunds or " +
                "confirms anything a second time.",
    )
}
