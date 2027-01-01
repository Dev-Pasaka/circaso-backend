package com.circaso.ops.presentation.controllers

import com.circaso.ops.domain.models.Permission
import com.circaso.ops.domain.support.OpsSettings
import com.circaso.ops.presentation.dto.TopUpOrderDetailResponse
import com.circaso.ops.presentation.dto.TopUpOrderDto
import com.circaso.ops.presentation.dto.TopUpOrdersResponse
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
import com.circaso.ops.presentation.services.TopUpOrdersService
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
 * People's top-ups through a payment partner (2027-01-01), beside [paymentOrdersController]'s cash-outs and with the
 * same rules: staff read them, ADMIN may have one read from the partner again, and nobody settles one here.
 */
fun Route.topUpOrdersController(orders: TopUpOrdersService, settings: OpsSettings) {
    route("/ops/payments/top-ups") {
        staffOnly(Permission.PAYMENTS_READ.roles) {
            topUpOrderList(orders, settings)
            topUpOrderDetail(orders)
        }
        staffOnly(Permission.PAYMENTS_MANAGE.roles) { topUpOrderCheck(orders) }
    }
}

private suspend fun ApplicationCall.topUpsPage(
    orders: TopUpOrdersService,
    settings: OpsSettings,
): Resource<TopUpOrdersResponse> {
    val network = networkFilter() ?: return malformed("network", "is required: MAINNET or TESTNET")
    val states = setOfNotNull(query("state")?.uppercase())
    val saidPaid = query("saidPaid")
    if (saidPaid != null && saidPaid != "true") return malformed("saidPaid", "must be true, or left out")
    return pageLimit(settings).flatMap { limit ->
        paymentOrderCursor(query("cursor"))
            .flatMap { orders.orders(network, states, saidPaid != null, limit, it) }
            .map { it.toResponse(network, limit) }
    }
}

private fun Route.topUpOrderList(orders: TopUpOrdersService, settings: OpsSettings) {
    get {
        call.respondDefault(call.topUpsPage(orders, settings).toDefaultResponse { it })
    }.docs<NoBody, TopUpOrdersResponse>(
        "OPS · Top-ups through a payment partner",
        TAG_PAYMENTS,
        listOf(MALFORMED, FORBIDDEN),
        notes =
            "${roles("FINANCE", "ADMIN")} `?network=MAINNET|TESTNET` is required. Newest first. $PAGED `?state=` " +
                "narrows to one state; `REVIEW` waits for a person. `?saidPaid=true`: only those whose person says " +
                "they paid (\"I've paid\", or an M-Pesa code they typed) and that the partner hasn't completed or " +
                "refunded, whatever their age. `atRiskMinor` is the shillings the partner has without anything to " +
                "show for them, on the whole network. The payer is always masked.",
    )
}

private fun Route.topUpOrderDetail(orders: TopUpOrdersService) {
    get("{orderId}") {
        val result = parsePaymentOrderId(call.parameters["orderId"]).flatMap { orders.order(it) }
        call.respondDefault(result.toDefaultResponse { it.toResponse() })
    }.docs<NoBody, TopUpOrderDetailResponse>(
        "OPS · A top-up and its history",
        TAG_PAYMENTS,
        listOf(ORDER_NOT_FOUND, MALFORMED, FORBIDDEN),
        notes =
            "${roles("FINANCE", "ADMIN")} `events` oldest first. `calls` are the requests to the partner that are " +
                "never repeated, with how each ended.",
    )
}

private fun Route.topUpOrderCheck(orders: TopUpOrdersService) {
    post("{orderId}/check") {
        val result = parsePaymentOrderId(call.parameters["orderId"]).flatMap { orders.check(call.actor(), it) }
        call.respondDefault(result.toDefaultResponse { it.toDto() })
    }.docs<NoBody, TopUpOrderDto>(
        "OPS · Read a top-up from the partner again now",
        TAG_PAYMENTS,
        listOf(ORDER_NOT_FOUND, "payments.order_over", MALFORMED, FORBIDDEN),
        notes =
            "${roles("ADMIN")} No body. Audited. The app's server reads the partner's order within about ten " +
                "seconds; the answer is the order as it was before, so read it again. It never prompts, confirms or " +
                "cancels anything.",
    )
}
