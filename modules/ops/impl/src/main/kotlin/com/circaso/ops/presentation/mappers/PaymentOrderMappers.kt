package com.circaso.ops.presentation.mappers

import com.circaso.ops.presentation.dto.PartnerCallDto
import com.circaso.ops.presentation.dto.PaymentOrderDetailResponse
import com.circaso.ops.presentation.dto.PaymentOrderDto
import com.circaso.ops.presentation.dto.PaymentOrderEventDto
import com.circaso.ops.presentation.dto.PaymentOrdersResponse
import com.circaso.payments.api.CashOutCursor
import com.circaso.payments.api.OpsCashOut
import com.circaso.payments.api.OpsCashOutDetail
import com.circaso.payments.api.OpsCashOutEvent
import com.circaso.payments.api.OpsCashOutPage
import com.circaso.payments.api.OpsPartnerCall
import com.circaso.shared.Network
import com.circaso.shared.Resource
import java.time.Instant
import java.util.UUID

internal const val PAGE_SEPARATOR = "~"

fun parsePaymentOrderId(raw: String?): Resource<UUID> =
    raw?.let(::uuidOrNull)?.let { Resource.success(it) } ?: malformed("orderId", "must be an order id")

/** A page's cursor: `<createdAt>~<orderId>` of its last order, as `nextCursor` gave it. */
fun paymentOrderCursor(raw: String?): Resource<CashOutCursor?> {
    if (raw == null) return Resource.success(null)
    val at = runCatching { Instant.parse(raw.substringBefore(PAGE_SEPARATOR)) }.getOrNull()
    val orderId = uuidOrNull(raw.substringAfter(PAGE_SEPARATOR))
    return if (at == null || orderId == null) {
        malformed("cursor", "must be a nextCursor of this list")
    } else {
        Resource.success(CashOutCursor(at, orderId))
    }
}

private fun uuidOrNull(raw: String): UUID? = runCatching { UUID.fromString(raw) }.getOrNull()

fun OpsCashOutPage.toResponse(network: Network, limit: Int) =
    PaymentOrdersResponse(
        network = network.name,
        ordersAtRisk = ordersAtRisk,
        atRiskMinor = atRisk.amountMinor.toString(),
        items = orders.map { it.toDto() },
        nextCursor =
            orders
                .lastOrNull()
                ?.takeIf { orders.size >= limit }
                ?.let { "${it.createdAt}$PAGE_SEPARATOR${it.orderId}" },
    )

fun OpsCashOut.toDto() =
    PaymentOrderDto(
        orderId = orderId.toString(),
        userId = userId.toString(),
        network = network.name,
        partner = partner,
        state = state,
        failureReason = failureReason,
        blockchain = blockchain,
        payMinor = pay.amountMinor.toString(),
        receiveMinor = receive.amountMinor.toString(),
        currency = receive.currency,
        maskedDestination = maskedDestination,
        depositAddress = depositAddress,
        partnerOrderId = partnerOrderId,
        partnerStatus = partnerStatus,
        partnerMissingSince = partnerMissingSince?.toString(),
        partnerMissingAt = partnerMissingAt?.toString(),
        walletTransferId = walletTransferId?.toString(),
        fundingTxHash = fundingTxHash,
        fundedAt = fundedAt?.toString(),
        receipt = receipt,
        refundTxHash = refundTxHash,
        payBy = payBy.toString(),
        createdAt = createdAt.toString(),
        updatedAt = updatedAt.toString(),
    )

fun OpsCashOutDetail.toResponse() =
    PaymentOrderDetailResponse(
        order = order.toDto(),
        events = events.map { it.toDto() },
        calls = calls.map { it.toDto() },
    )

internal fun OpsCashOutEvent.toDto() =
    PaymentOrderEventDto(
        from = from,
        to = to,
        partnerStatus = partnerStatus,
        reason = reason,
        source = source,
        at = at.toString(),
    )

internal fun OpsPartnerCall.toDto() =
    PartnerCallDto(
        kind = kind,
        outcome = outcome,
        refusal = refusal,
        at = at.toString(),
        settledAt = settledAt?.toString(),
        attempt = attempt,
    )
