package com.circaso.ops.presentation.dto

import kotlinx.serialization.Serializable

/**
 * `GET /ops/payments/orders?network=&state=&cursor=&limit=`, newest first. `atRiskMinor`: USDC people have sent on the
 * network that is neither paid out nor back, in `ordersAtRisk` orders, whatever the filter.
 */
@Serializable
data class PaymentOrdersResponse(
    val network: String,
    val ordersAtRisk: Int,
    val atRiskMinor: String,
    val items: List<PaymentOrderDto>,
    val nextCursor: String? = null,
)

/**
 * Amounts in minor units as strings: `pay` is USDC, `receive` the shillings. `partnerStatus`: the partner's own last
 * word. `partnerMissingSince` and `partnerMissingAt` are there while it says it has no such order: the first and the
 * last time it did.
 */
@Serializable
data class PaymentOrderDto(
    val orderId: String,
    val userId: String,
    val network: String,
    val partner: String,
    val state: String,
    val failureReason: String? = null,
    val blockchain: String,
    val payMinor: String,
    val receiveMinor: String,
    val currency: String,
    val maskedDestination: String,
    val depositAddress: String? = null,
    val partnerOrderId: String? = null,
    val partnerStatus: String? = null,
    val partnerMissingSince: String? = null,
    val partnerMissingAt: String? = null,
    val walletTransferId: String? = null,
    val fundingTxHash: String? = null,
    val fundedAt: String? = null,
    val receipt: String? = null,
    val refundTxHash: String? = null,
    val payBy: String,
    val createdAt: String,
    val updatedAt: String,
)

/** `GET /ops/payments/orders/{orderId}`: the order, its history (oldest first) and what was sent to the partner. */
@Serializable
data class PaymentOrderDetailResponse(
    val order: PaymentOrderDto,
    val events: List<PaymentOrderEventDto>,
    val calls: List<PartnerCallDto>,
)

/** `source`: `PERSON`, `PARTNER`, `WALLET` or `SWEEP`. `partnerStatus` `no_such_order`: the partner had none then. */
@Serializable
data class PaymentOrderEventDto(
    val from: String? = null,
    val to: String,
    val partnerStatus: String? = null,
    val reason: String? = null,
    val source: String,
    val at: String,
)

/**
 * A request that is never repeated. `kind`: `CREATE_ORDER`, `CONFIRM_DEPOSIT`, `CANCEL_ORDER`, and for a top-up
 * `CREATE_TOP_UP`, `PROMPT_TOP_UP` (`attempt` says which, from 1), `CONFIRM_TOP_UP`, `CANCEL_TOP_UP`. `outcome`: `SENDING`,
 * `UNKNOWN` (being read back), `ACCEPTED`, `REFUSED` with `refusal`, `NOT_SENT`, `ABSENT` or `NEEDS_STAFF`.
 */
@Serializable
data class PartnerCallDto(
    val kind: String,
    val outcome: String,
    val refusal: String? = null,
    val at: String,
    val settledAt: String? = null,
    val attempt: Int? = null,
)
