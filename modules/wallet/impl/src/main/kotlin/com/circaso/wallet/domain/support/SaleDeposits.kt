package com.circaso.wallet.domain.support

import com.circaso.wallet.api.RampSaleDeposits
import com.circaso.wallet.api.SaleDeposit
import java.util.UUID

/**
 * Every module that has cash-out orders (ramp's own sales, a payment partner's), asked as one: an order belongs to one
 * of them, and the others answer null for it. [sources] is read on first use, because those modules ask the wallet
 * questions of their own.
 *
 * A source that can't answer fails the payment: an order nobody could check is never paid.
 */
class SaleDeposits(sources: () -> List<RampSaleDeposits>) {
    private val all by lazy(sources)

    suspend fun awaiting(orderId: UUID): SaleDeposit? = all.firstNotNullOfOrNull { it.awaiting(orderId) }

    /** Whether [orderId] takes its exact payment or none at all. */
    suspend fun mustMatch(orderId: UUID): Boolean = all.any { it.mustMatch(orderId) }
}
