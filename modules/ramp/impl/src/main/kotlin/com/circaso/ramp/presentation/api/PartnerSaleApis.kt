package com.circaso.ramp.presentation.api

import com.circaso.payments.api.CashOutOrder
import com.circaso.payments.api.CashOutOrderListener
import com.circaso.payments.api.CashOutPolicy
import com.circaso.payments.api.CashOutStanding
import com.circaso.ramp.presentation.services.PartnerSaleService
import com.circaso.shared.Network
import com.circaso.shared.UserId

/** What payments asks of the ramp before a cash-out through a partner: the block list, the identity check, our orders. */
class CashOutPolicyImpl(private val sales: PartnerSaleService) : CashOutPolicy {
    override suspend fun standing(userId: UserId, network: Network): CashOutStanding = sales.standing(userId, network)

    override suspend fun hasOpenOrder(userId: UserId): Boolean = sales.hasMerchantOrder(userId)
}

/** Payments' orders move through the ramp's frames, so the app follows one kind of order. */
class CashOutOrderListenerImpl(private val sales: PartnerSaleService) : CashOutOrderListener {
    override suspend fun orderMoved(order: CashOutOrder) = sales.moved(order)
}
