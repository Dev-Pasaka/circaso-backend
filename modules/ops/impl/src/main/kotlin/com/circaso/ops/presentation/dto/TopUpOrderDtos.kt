package com.circaso.ops.presentation.dto

import kotlinx.serialization.Serializable

/**
 * `GET /ops/payments/top-ups?network=&state=&saidPaid=&cursor=&limit=`, newest first. `atRiskMinor`: shillings the
 * partner has, or may have, in `ordersAtRisk` orders on the network without USDC or a refund, whatever the filter.
 */
@Serializable
data class TopUpOrdersResponse(
    val network: String,
    val ordersAtRisk: Int,
    val atRiskMinor: String,
    val items: List<TopUpOrderDto>,
    val nextCursor: String? = null,
)

/**
 * Amounts in minor units as strings: `pay` is shillings, `receive` USDC. `stateSince`: when it got its state.
 * `updatedAt` moves only when something about the order changes, never because it was read. `walletTransferId`: the
 * payment in the person's wallet that brought the USDC; `COMPLETED` without it is the partner's word alone.
 * `watchedUntil`: until when a late payment is looked for after it ended unpaid. `mpesaCode`: as the person typed it.
 */
@Serializable
data class TopUpOrderDto(
    val orderId: String,
    val userId: String,
    val network: String,
    val partner: String,
    val state: String,
    val failureReason: String? = null,
    val blockchain: String,
    val payMinor: String,
    val currency: String,
    val receiveMinor: String,
    val maskedPayer: String,
    val walletAddress: String,
    val partnerOrderId: String? = null,
    val partnerStatus: String? = null,
    val partnerMissingSince: String? = null,
    val partnerMissingAt: String? = null,
    val promptAttempts: Int? = null,
    val promptMaxAttempts: Int? = null,
    val saidPaidAt: String? = null,
    val mpesaCode: String? = null,
    val payoutTxHash: String? = null,
    val walletTransferId: String? = null,
    val walletTransferAt: String? = null,
    val expiresAt: String,
    val watchedUntil: String? = null,
    val stateSince: String,
    val createdAt: String,
    val updatedAt: String,
)

/** `GET /ops/payments/top-ups/{orderId}`: the order, its history (oldest first) and what was sent to the partner. */
@Serializable
data class TopUpOrderDetailResponse(
    val order: TopUpOrderDto,
    val events: List<PaymentOrderEventDto>,
    val calls: List<PartnerCallDto>,
)
