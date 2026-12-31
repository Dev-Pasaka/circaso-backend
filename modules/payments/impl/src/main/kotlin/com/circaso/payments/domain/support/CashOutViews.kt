package com.circaso.payments.domain.support

import com.circaso.integrations.api.PartnerLimits
import com.circaso.payments.api.CashOutFees
import com.circaso.payments.api.CashOutLimits
import com.circaso.payments.api.CashOutOrder
import com.circaso.payments.api.CashOutQuote
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutPrice
import com.circaso.payments.domain.models.CashOutState
import com.circaso.payments.domain.models.PriceFees

/** Orders and prices as their person may see them: the deposit address only while it may be paid. */
class CashOutViews(private val wordings: PartnerWordings) {
    fun of(order: CashOut): CashOutOrder =
        CashOutOrder(
            orderId = order.orderId.value,
            userId = order.userId,
            network = order.network,
            blockchain = order.blockchain,
            state = order.state.name,
            failureReason = order.failureReason?.code,
            partnerName = nameOf(order.partner),
            pay = order.pay,
            receive = order.receive,
            fees = order.fees.toView(),
            maskedDestination = order.maskedDestination,
            depositAddress = order.depositAddress.takeIf { order.state == CashOutState.AWAITING_TRANSFER },
            payBy = order.payBy,
            receipt = order.payoutReference.takeIf { order.state == CashOutState.COMPLETED },
            refundTxHash = order.refundTxHash.takeIf { order.state == CashOutState.REFUNDED },
            createdAt = order.createdAt,
            updatedAt = order.updatedAt,
        )

    fun of(price: CashOutPrice): CashOutQuote =
        CashOutQuote(
            quoteId = price.quoteId,
            network = price.network,
            blockchain = price.ask.route.blockchain,
            partnerName = nameOf(price.partner),
            pay = price.quote.pay,
            receive = price.quote.receive,
            fees = PriceFees(price.quote.fees, price.quote.coinFees).toView(),
            expiresAt = price.expiresAt,
        )

    fun of(limits: PartnerLimits): CashOutLimits =
        CashOutLimits(limits.payMin, limits.payMax, limits.receiveMin, limits.receiveMax, limits.receiveStep)

    /** A partner that has since been taken off the list still has old orders. */
    private fun nameOf(partner: String): String = wordings.of(partner)?.partnerName ?: partner

    private fun PriceFees.toView() = CashOutFees(inFiat.map { it.amount }, inCoin.map { it.amount })
}
