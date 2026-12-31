package com.circaso.payments.presentation.services

import com.circaso.payments.domain.usecases.CompareCashOuts
import com.circaso.payments.domain.usecases.FindCashOutDeposit
import com.circaso.payments.domain.usecases.FindCashOutPayer
import com.circaso.payments.domain.usecases.HandleCashOutTransfer
import com.circaso.payments.domain.usecases.IsCashOut
import com.circaso.payments.domain.usecases.SweepCashOuts
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.wallet.api.SaleDeposit
import java.util.UUID

/** What moves orders without their person asking, and what the wallet asks before it prepares a payment of one. */
class CashOutEventsService(
    private val handleTransfer: HandleCashOutTransfer,
    private val sweepCashOuts: SweepCashOuts,
    private val findDeposit: FindCashOutDeposit,
    private val isCashOut: IsCashOut,
    private val findPayer: FindCashOutPayer,
    private val compareCashOuts: CompareCashOuts,
) {
    suspend fun transferConfirmed(orderId: UUID, transferId: UUID): Resource<Unit> = handleTransfer(orderId, transferId)

    suspend fun sweep(): Int = sweepCashOuts()

    suspend fun compare(): Int = compareCashOuts()

    suspend fun deposit(orderId: UUID): SaleDeposit? = findDeposit(orderId)

    suspend fun isOrder(orderId: UUID): Boolean = isCashOut(orderId)

    suspend fun payerOf(orderId: UUID): UserId? = findPayer(orderId)
}
