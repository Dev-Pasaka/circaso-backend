package com.circaso.payments.api

import com.circaso.shared.DomainEvent
import com.circaso.shared.UserId
import kotlinx.serialization.Serializable

// Published on `events:payments`. Ids and words only: never a payee, an amount, an address or a receipt.

/**
 * A top-up through a payment partner moved to [state]. Only `REFUNDED` is final for good: an `EXPIRED`, `CANCELLED` or
 * `FAILED` one may still move when a payment lands late, and a `COMPLETED` one goes to `REVIEW` when its USDC never
 * shows, so a consumer reads the state it is told last.
 */
@Serializable
data class TopUpMoved(
    val orderId: PaymentOrderId,
    val userId: UserId,
    /** `MAINNET` or `TESTNET`. */
    val network: String,
    val state: String,
    val failureReason: String? = null,
) : DomainEvent {
    override val type: String get() = TYPE

    companion object {
        const val TYPE = "payments.TopUpMoved"
    }
}

/**
 * A cash-out order moved to [state]. `COMPLETED`, `REFUNDED` and `FAILED` are final; an `EXPIRED` or `CANCELLED` order
 * may still move when its USDC lands late, so a consumer reads the state it is told last.
 */
@Serializable
data class CashOutMoved(
    val orderId: PaymentOrderId,
    val userId: UserId,
    /** `MAINNET` or `TESTNET`. */
    val network: String,
    val state: String,
    val failureReason: String? = null,
) : DomainEvent {
    override val type: String get() = TYPE

    companion object {
        const val TYPE = "payments.CashOutMoved"
    }
}
