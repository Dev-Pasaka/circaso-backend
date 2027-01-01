package com.circaso.ramp.presentation.api

import com.circaso.payments.api.TopUpListener
import com.circaso.payments.api.TopUpView
import com.circaso.ramp.presentation.services.PartnerPurchaseService

/** Payments' top-ups move through the ramp's frames too. */
class TopUpListenerImpl(private val purchases: PartnerPurchaseService) : TopUpListener {
    override suspend fun orderMoved(order: TopUpView) = purchases.moved(order)

    override suspend fun didYouPay(order: TopUpView) = purchases.didYouPay(order)
}
