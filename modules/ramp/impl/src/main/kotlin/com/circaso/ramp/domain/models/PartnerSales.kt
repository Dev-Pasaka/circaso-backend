package com.circaso.ramp.domain.models

import com.circaso.payments.api.CashOutOrder
import com.circaso.payments.api.CashOutQuote
import java.time.Instant
import java.util.UUID

/**
 * A price for the person: a merchant's ([Quote]) or a payment partner's ([PartnerQuote]). Which of the two is decided
 * by who they are, never by the amount.
 */
sealed interface UserQuote

/** A payment partner's price (E3, decision 2026-12-31). Its rules are payments'; the ramp only shows it. */
data class PartnerQuote(val quote: CashOutQuote) : UserQuote

/** One of the person's orders, whoever it is with: a merchant ([OrderView]) or a payment partner ([PartnerSale]). */
sealed interface UserOrder {
    val id: UUID
    val createdAt: Instant
}

/** A sale through a payment partner (E3): it lives in payments, and the app sees it among the ramp's orders. */
data class PartnerSale(val order: CashOutOrder) : UserOrder {
    override val id: UUID get() = order.orderId
    override val createdAt: Instant get() = order.createdAt
}
