package com.circaso.ramp.presentation.controllers

import com.circaso.ramp.presentation.dto.MpesaCodeRequest
import com.circaso.ramp.presentation.dto.OrderResponse
import com.circaso.ramp.presentation.mappers.orderIdOf
import com.circaso.ramp.presentation.mappers.toAnyResponse
import com.circaso.ramp.presentation.services.PartnerPurchaseService
import com.circaso.shared.Scope
import com.circaso.shared.flatMap
import com.circaso.web.NoBody
import com.circaso.web.authenticateOnNetwork
import com.circaso.web.docs
import com.circaso.web.principal
import com.circaso.web.respondDefault
import com.circaso.web.toDefaultResponse
import io.ktor.server.request.receive
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route

private const val TAG = "Ramp"
private const val SCOPE = "Scope: `app`. Network: `X-Wallet-Network`."
private const val NOT_FOUND = "ramp.order_not_found"
private const val PARTNER_UNAVAILABLE = "ramp.partner_unavailable"
private const val MALFORMED = "request.malformed"
private const val ONLY_PARTNER = "Only for an order with `route` `PARTNER` and `direction` `ON_RAMP`."

/** What a purchase through a payment partner has and a merchant's doesn't (2027-01-01). */
fun Route.partnerPurchaseController(purchases: PartnerPurchaseService) {
    route("/ramp/orders/{orderId}") {
        authenticateOnNetwork(Scope.APP) {
            promptRoute(purchases)
            confirmRoute(purchases)
            mpesaCodeRoute(purchases)
        }
    }
}

private fun Route.promptRoute(purchases: PartnerPurchaseService) {
    post("prompt") {
        val userId = call.principal().userId
        val result = orderIdOf(call.parameters["orderId"]).flatMap { purchases.prompt(userId, it) }
        call.respondDefault(result.toDefaultResponse { it.toAnyResponse() })
    }.docs<NoBody, OrderResponse>(
        "R11 · Send the M-Pesa request",
        TAG,
        listOf(NOT_FOUND, "ramp.prompt_not_available", "ramp.blocked", PARTNER_UNAVAILABLE, MALFORMED),
        notes =
            "$SCOPE $ONLY_PARTNER No body. For the first request and for sending it again, while the order's " +
                "`actions.sendPrompt` or `actions.sendAgain` is true. Making the order sends none. The answer is the " +
                "order; if the partner doesn't answer in time it is a 200 with both actions false, since the " +
                "request may be on its way: never ask the person to pay twice.",
    )
}

private fun Route.confirmRoute(purchases: PartnerPurchaseService) {
    post("confirm") {
        val userId = call.principal().userId
        val result = orderIdOf(call.parameters["orderId"]).flatMap { purchases.confirm(userId, it) }
        call.respondDefault(result.toDefaultResponse { it.toAnyResponse() })
    }.docs<NoBody, OrderResponse>(
        "R12 · I've paid",
        TAG,
        listOf(NOT_FOUND, "ramp.confirm_not_available", PARTNER_UNAVAILABLE, MALFORMED),
        notes =
            "$SCOPE $ONLY_PARTNER No body. Only when the person taps \"I've paid\", while `actions.confirm` is " +
                "true; never by itself. Told to the partner once, whatever is tapped. The order is then `CHECKING` " +
                "until the partner has seen the payment.",
    )
}

private fun Route.mpesaCodeRoute(purchases: PartnerPurchaseService) {
    post("mpesa-code") {
        val userId = call.principal().userId
        val request = call.receive<MpesaCodeRequest>()
        val result = orderIdOf(call.parameters["orderId"]).flatMap { purchases.mpesaCode(userId, it, request.code) }
        call.respondDefault(result.toDefaultResponse { it.toAnyResponse() })
    }.docs<MpesaCodeRequest, OrderResponse>(
        "R13 · The M-Pesa code, for support",
        TAG,
        listOf(NOT_FOUND, "ramp.mpesa_code_invalid", "ramp.mpesa_code_not_needed", MALFORMED),
        notes =
            "$SCOPE $ONLY_PARTNER The ten characters of the M-Pesa message, while `actions.mpesaCode` is true. Kept " +
                "for support; it changes nothing about the order.",
    )
}
