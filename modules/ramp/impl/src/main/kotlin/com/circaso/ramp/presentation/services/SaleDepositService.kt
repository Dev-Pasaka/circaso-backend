package com.circaso.ramp.presentation.services

import com.circaso.ramp.domain.usecases.FindSaleDeposit
import com.circaso.ramp.domain.usecases.FindSaleSeller
import com.circaso.shared.UserId
import com.circaso.wallet.api.SaleDeposit
import java.util.UUID

/** What the wallet asks about a sale's funding (decision 2026-11-24: Cash Out carries no wallet fee). */
class SaleDepositService(private val findSaleDeposit: FindSaleDeposit, private val findSeller: FindSaleSeller) {
    suspend fun awaiting(orderId: UUID): SaleDeposit? = findSaleDeposit(orderId)

    suspend fun payerOf(orderId: UUID): UserId? = findSeller(orderId)
}
