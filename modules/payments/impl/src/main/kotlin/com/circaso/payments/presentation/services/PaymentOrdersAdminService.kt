package com.circaso.payments.presentation.services

import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutHistory
import com.circaso.payments.domain.models.CashOutList
import com.circaso.payments.domain.models.CashOutPageCursor
import com.circaso.payments.domain.models.CashOutState
import com.circaso.payments.domain.usecases.CheckCashOutNow
import com.circaso.payments.domain.usecases.GetStaffCashOut
import com.circaso.payments.domain.usecases.ListStaffCashOuts
import com.circaso.shared.Network
import com.circaso.shared.Resource

/** People's cash-outs for staff, behind `payments:api`'s `PaymentOrdersAdmin`. */
class PaymentOrdersAdminService(
    private val listCashOuts: ListStaffCashOuts,
    private val getCashOut: GetStaffCashOut,
    private val checkCashOut: CheckCashOutNow,
) {
    suspend fun orders(
        network: Network,
        states: Set<CashOutState>,
        limit: Int,
        after: CashOutPageCursor?,
    ): Resource<CashOutList> = listCashOuts(network, states, limit, after)

    suspend fun order(orderId: PaymentOrderId): Resource<CashOutHistory> = getCashOut(orderId)

    suspend fun checkNow(orderId: PaymentOrderId): Resource<CashOut> = checkCashOut(orderId)
}
