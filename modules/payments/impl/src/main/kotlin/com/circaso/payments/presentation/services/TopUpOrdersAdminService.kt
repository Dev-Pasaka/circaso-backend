package com.circaso.payments.presentation.services

import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.models.CashOutPageCursor
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.models.TopUpHistory
import com.circaso.payments.domain.models.TopUpList
import com.circaso.payments.domain.models.TopUpState
import com.circaso.payments.domain.usecases.CheckTopUpNow
import com.circaso.payments.domain.usecases.GetStaffTopUp
import com.circaso.payments.domain.usecases.ListStaffTopUps
import com.circaso.shared.Network
import com.circaso.shared.Resource

/** People's top-ups for staff, behind `payments:api`'s `TopUpOrdersAdmin`. */
class TopUpOrdersAdminService(
    private val listTopUps: ListStaffTopUps,
    private val getTopUp: GetStaffTopUp,
    private val checkTopUp: CheckTopUpNow,
) {
    suspend fun orders(
        network: Network,
        states: Set<TopUpState>,
        isSaidPaid: Boolean,
        limit: Int,
        after: CashOutPageCursor?,
    ): Resource<TopUpList> = listTopUps(network, states, isSaidPaid, limit, after)

    suspend fun order(orderId: PaymentOrderId): Resource<TopUpHistory> = getTopUp(orderId)

    suspend fun checkNow(orderId: PaymentOrderId): Resource<TopUp> = checkTopUp(orderId)
}
