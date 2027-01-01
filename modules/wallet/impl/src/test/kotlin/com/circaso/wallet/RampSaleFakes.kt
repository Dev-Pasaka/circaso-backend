package com.circaso.wallet

import com.circaso.shared.UserId
import com.circaso.wallet.api.RampSaleDeposits
import com.circaso.wallet.api.SaleDeposit
import java.time.Clock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * A module's answer about its sales: one recorded here waits for its USDC until its `fundBy`, as ramp's own does. With
 * [isExact] they are a payment partner's, known by their id even when they no longer wait.
 */
class FakeRampSales(private val clock: Clock, private val isExact: Boolean = false) : RampSaleDeposits {
    val ended = ConcurrentHashMap.newKeySet<UUID>()
    val sales = ConcurrentHashMap<UUID, SaleDeposit>()

    override suspend fun awaiting(orderId: UUID): SaleDeposit? =
        sales[orderId]?.takeIf { orderId !in ended && clock.instant().isBefore(it.fundBy) }

    override suspend fun mustMatch(orderId: UUID): Boolean = isExact && sales.containsKey(orderId)

    override suspend fun payerOf(orderId: UUID): UserId? = sales[orderId]?.payer
}
