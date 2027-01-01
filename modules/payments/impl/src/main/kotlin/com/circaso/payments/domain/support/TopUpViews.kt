package com.circaso.payments.domain.support

import com.circaso.integrations.api.TopUpLimits
import com.circaso.payments.api.CashOutFees
import com.circaso.payments.api.TopUpActionsView
import com.circaso.payments.api.TopUpLimitsView
import com.circaso.payments.api.TopUpPriceView
import com.circaso.payments.api.TopUpView
import com.circaso.payments.domain.models.PriceFees
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.models.TopUpPrice
import com.circaso.payments.domain.models.TopUpState
import java.time.Clock

/** Top-ups and their prices as their person may see them, with what they may do about one now. */
class TopUpViews(private val wordings: TopUpWordings, private val calls: PartnerCalls, private val clock: Clock) {
    suspend fun of(order: TopUp): TopUpView {
        val made = calls.of(order.orderId)
        val actions = TopUpActions.of(order, made, clock.instant())
        return TopUpView(
            orderId = order.orderId.value,
            userId = order.userId,
            network = order.network,
            blockchain = order.blockchain,
            state = order.state.name,
            failureReason = order.failureReason?.code,
            charge = TopUpActions.chargeOf(order, made).name,
            partnerName = nameOf(order.partner),
            pay = order.pay,
            receive = order.receive,
            fees = order.fees.toView(),
            maskedPayer = order.maskedPayer,
            actions =
                TopUpActionsView(
                    sendPrompt = actions.sendPrompt,
                    sendAgain = actions.sendAgain,
                    sendAgainAt = actions.sendAgainAt,
                    confirm = actions.confirm,
                    confirmAt = actions.confirmAt,
                    cancel = actions.cancel,
                    mpesaCode = actions.mpesaCode,
                    noPrompt = actions.noPrompt,
                ),
            expiresAt = order.expiresAt,
            txHash = order.payoutTxHash.takeIf { order.state == TopUpState.COMPLETED },
            createdAt = order.createdAt,
            updatedAt = order.updatedAt,
        )
    }

    fun of(price: TopUpPrice, maskedPayer: String): TopUpPriceView =
        TopUpPriceView(
            quoteId = price.quoteId,
            network = price.network,
            blockchain = price.ask.route.blockchain,
            partnerName = nameOf(price.partner),
            pay = price.quote.pay,
            receive = price.quote.receive,
            fees = PriceFees(price.quote.fees, price.quote.coinFees).toView(),
            maskedPayer = maskedPayer,
            expiresAt = price.expiresAt,
        )

    fun of(limits: TopUpLimits): TopUpLimitsView = limits.toView()

    fun nameOf(partner: String): String = wordings.nameOf(partner)

    private fun PriceFees.toView() = CashOutFees(inFiat.map { it.amount }, inCoin.map { it.amount })
}

internal fun TopUpLimits.toView() = TopUpLimitsView(payMin, payMax, payStep, receiveMin, receiveMax)
