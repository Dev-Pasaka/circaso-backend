package com.circaso.ops.presentation.mappers

import com.circaso.ops.presentation.dto.TopUpOrderDetailResponse
import com.circaso.ops.presentation.dto.TopUpOrderDto
import com.circaso.ops.presentation.dto.TopUpOrdersResponse
import com.circaso.payments.api.OpsTopUp
import com.circaso.payments.api.OpsTopUpDetail
import com.circaso.payments.api.OpsTopUpPage
import com.circaso.shared.Network

fun OpsTopUpPage.toResponse(network: Network, limit: Int) =
    TopUpOrdersResponse(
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

fun OpsTopUp.toDto() =
    TopUpOrderDto(
        orderId = orderId.toString(),
        userId = userId.toString(),
        network = network.name,
        partner = partner,
        state = state,
        failureReason = failureReason,
        blockchain = blockchain,
        payMinor = pay.amountMinor.toString(),
        currency = pay.currency,
        receiveMinor = receive.amountMinor.toString(),
        maskedPayer = maskedPayer,
        walletAddress = walletAddress,
        partnerOrderId = partnerOrderId,
        partnerStatus = partnerStatus,
        partnerMissingSince = partnerMissingSince?.toString(),
        partnerMissingAt = partnerMissingAt?.toString(),
        promptAttempts = promptAttempts,
        promptMaxAttempts = promptMaxAttempts,
        saidPaidAt = saidPaidAt?.toString(),
        mpesaCode = mpesaCode,
        payoutTxHash = payoutTxHash,
        walletTransferId = walletTransferId?.toString(),
        walletTransferAt = walletTransferAt?.toString(),
        expiresAt = expiresAt.toString(),
        watchedUntil = watchedUntil?.toString(),
        stateSince = stateSince.toString(),
        createdAt = createdAt.toString(),
        updatedAt = updatedAt.toString(),
    )

fun OpsTopUpDetail.toResponse() =
    TopUpOrderDetailResponse(
        order = order.toDto(),
        events = events.map { it.toDto() },
        calls = calls.map { it.toDto() },
    )
