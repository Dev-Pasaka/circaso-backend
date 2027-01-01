package com.circaso.ramp.presentation.services

import com.circaso.payments.api.TopUpView
import com.circaso.ramp.api.RampOrderId
import com.circaso.ramp.domain.models.UserOrder
import com.circaso.ramp.domain.usecases.AskWhetherPaid
import com.circaso.ramp.domain.usecases.ConfirmPartnerPurchase
import com.circaso.ramp.domain.usecases.GivePurchaseMpesaCode
import com.circaso.ramp.domain.usecases.PromptPartnerPurchase
import com.circaso.ramp.domain.usecases.TellPartnerPurchaseMoved
import com.circaso.shared.Resource
import com.circaso.shared.UserId

/** Around a purchase through a payment partner: what only such an order has (R11 to R13), and what payments tells us. */
class PartnerPurchaseService(
    private val promptPurchase: PromptPartnerPurchase,
    private val confirmPurchase: ConfirmPartnerPurchase,
    private val giveMpesaCode: GivePurchaseMpesaCode,
    private val tellMoved: TellPartnerPurchaseMoved,
    private val askWhetherPaid: AskWhetherPaid,
) {
    suspend fun prompt(userId: UserId, orderId: RampOrderId): Resource<UserOrder> = promptPurchase(userId, orderId)

    suspend fun confirm(userId: UserId, orderId: RampOrderId): Resource<UserOrder> = confirmPurchase(userId, orderId)

    suspend fun mpesaCode(
        userId: UserId,
        orderId: RampOrderId,
        code: String,
    ): Resource<UserOrder> = giveMpesaCode(userId, orderId, code)

    suspend fun moved(order: TopUpView) = tellMoved(order)

    suspend fun didYouPay(order: TopUpView) = askWhetherPaid(order)
}
