package com.circaso.ramp.domain.usecases

import com.circaso.payments.api.CashOutQuoteOwner
import com.circaso.payments.api.PartnerTopUps
import com.circaso.payments.api.TopUpPriceAsk
import com.circaso.payments.api.TopUpStart
import com.circaso.payments.api.TopUpView
import com.circaso.ramp.api.RampOrderId
import com.circaso.ramp.domain.errors.RampError
import com.circaso.ramp.domain.models.BuyCommand
import com.circaso.ramp.domain.models.Direction
import com.circaso.ramp.domain.models.PartnerPurchase
import com.circaso.ramp.domain.models.PartnerPurchaseQuote
import com.circaso.ramp.domain.models.QuoteCommand
import com.circaso.ramp.domain.models.RampSettings
import com.circaso.ramp.domain.ports.FrameSender
import com.circaso.ramp.domain.repositories.OrderRepository
import com.circaso.ramp.domain.repositories.QuoteRepository
import com.circaso.ramp.domain.support.PartnerRoute
import com.circaso.shared.Asset
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.map
import java.time.Clock

/**
 * R2 for a person who buys through a payment partner; null when a merchant's price is wanted. They never get a
 * merchant's, whatever stands in the partner's way, and neither does an app that can't finish a partner's order: that
 * one is told that buying isn't available.
 */
class QuotePartnerPurchase(private val route: PartnerRoute) {
    suspend operator fun invoke(command: QuoteCommand): Resource<PartnerPurchaseQuote>? {
        if (command.direction != Direction.ON_RAMP || !route.isOpenToBuy(command.userId, command.network)) return null
        if (!command.acceptsPartner) return Resource.error(RampError.PurchasePartnerUnavailable)
        val ask =
            TopUpPriceAsk(
                userId = command.userId,
                network = command.network,
                blockchain = command.blockchain,
                pay = command.fiatMinor?.let { FiatAmount(it, RampSettings.FIAT) },
                receive = command.assetMinor?.let { Money(it.toBigInteger(), Asset.USDC) },
            )
        return route.topUps
            ?.quote(ask)
            ?.let { PartnerRoute.inBuyersWords(it) }
            ?.map(::PartnerPurchaseQuote)
    }
}

/**
 * R3 for a price a payment partner gave; null for a merchant's. Somebody who has since been moved to the partner route
 * can't buy from a merchant with an older price, but the same request again still finds the order it made, as
 * [StartPartnerSale] has it.
 */
class StartPartnerPurchase(
    private val route: PartnerRoute,
    private val orders: OrderRepository,
    private val quotes: QuoteRepository,
    private val clock: Clock,
) {
    /** [ipAddress] is the caller's, which the partner is told. */
    suspend operator fun invoke(command: BuyCommand, ipAddress: String): Resource<PartnerPurchase>? {
        val topUps = route.topUps ?: return null
        when (topUps.quoteOwner(command.userId, command.quoteId.value)) {
            CashOutQuoteOwner.THEY -> Unit
            CashOutQuoteOwner.SOMEBODY_ELSE -> return Resource.error(RampError.QuoteNotFound)
            CashOutQuoteOwner.NOBODY -> return refusal(command)?.let { Resource.error(it) }
        }
        val start = TopUpStart(command.userId, command.network, command.quoteId.value, ipAddress)
        return PartnerRoute.inBuyersWords(topUps.start(start)).map(::PartnerPurchase)
    }

    /** Why nothing is bought from a price that isn't a partner's; null when it is for the merchants' route to say. */
    private suspend fun refusal(command: BuyCommand): RampError? {
        val isMerchants =
            !route.isOpenToBuy(command.userId, command.network) || orders.byQuote(command.quoteId) != null
        if (isMerchants) return null
        val owner = quotes.find(command.quoteId, clock.instant())?.userId
        return if (owner == null || owner == command.userId) RampError.QuoteExpired else RampError.QuoteNotFound
    }
}

/** R4 for a purchase through a payment partner; null when the person has no such purchase. */
class GetPartnerPurchase(private val route: PartnerRoute) {
    suspend operator fun invoke(userId: UserId, orderId: RampOrderId): PartnerPurchase? =
        route.topUps?.order(userId, orderId.value)?.let(::PartnerPurchase)
}

/** R6 for a purchase through a payment partner; null when the person has no such purchase. */
class CancelPartnerPurchase(private val route: PartnerRoute) {
    suspend operator fun invoke(userId: UserId, orderId: RampOrderId): Resource<PartnerPurchase>? {
        val topUps = route.topUps ?: return null
        topUps.order(userId, orderId.value) ?: return null
        return PartnerRoute.inBuyersWords(topUps.cancel(userId, orderId.value)).map(::PartnerPurchase)
    }
}

/** R11: has the M-Pesa prompt sent, or sent again. */
class PromptPartnerPurchase(private val route: PartnerRoute) {
    suspend operator fun invoke(userId: UserId, orderId: RampOrderId): Resource<PartnerPurchase> =
        route.ask { it.prompt(userId, orderId.value) }
}

/** R12: "I've paid". */
class ConfirmPartnerPurchase(private val route: PartnerRoute) {
    suspend operator fun invoke(userId: UserId, orderId: RampOrderId): Resource<PartnerPurchase> =
        route.ask { it.confirm(userId, orderId.value) }
}

/** R13: the M-Pesa code, for support to take to the partner. */
class GivePurchaseMpesaCode(private val route: PartnerRoute) {
    suspend operator fun invoke(
        userId: UserId,
        orderId: RampOrderId,
        code: String,
    ): Resource<PartnerPurchase> = route.ask { it.giveMpesaCode(userId, orderId.value, code) }
}

/** Nobody else's order, and no merchant's, is found: these are about a partner's only. */
private suspend fun PartnerRoute.ask(what: suspend (PartnerTopUps) -> Resource<TopUpView>): Resource<PartnerPurchase> {
    val topUps = topUps ?: return Resource.error(RampError.OrderNotFound)
    return PartnerRoute.inBuyersWords(what(topUps)).map(::PartnerPurchase)
}

/** Tells the person that their purchase through a partner moved, with the frame every order's move sends. */
class TellPartnerPurchaseMoved(private val frames: FrameSender) {
    suspend operator fun invoke(order: TopUpView) = frames.purchaseUpdated(order)
}

/** Asks the person once whether they paid, before the time to runs out. */
class AskWhetherPaid(private val frames: FrameSender) {
    suspend operator fun invoke(order: TopUpView) = frames.purchaseUpdated(order, isDidYouPay = true)
}
