package com.circaso.ramp.domain.usecases

import com.circaso.payments.api.CashOutAsk
import com.circaso.payments.api.CashOutConsent
import com.circaso.payments.api.CashOutOrder
import com.circaso.payments.api.CashOutQuoteOwner
import com.circaso.payments.api.CashOutStanding
import com.circaso.payments.api.CashOutStart
import com.circaso.ramp.api.RampOrderId
import com.circaso.ramp.domain.errors.RampError
import com.circaso.ramp.domain.models.Direction
import com.circaso.ramp.domain.models.PartnerQuote
import com.circaso.ramp.domain.models.PartnerSale
import com.circaso.ramp.domain.models.QuoteCommand
import com.circaso.ramp.domain.models.RampSettings
import com.circaso.ramp.domain.models.StartOffRampCommand
import com.circaso.ramp.domain.ports.FrameSender
import com.circaso.ramp.domain.repositories.OrderRepository
import com.circaso.ramp.domain.repositories.QuoteRepository
import com.circaso.ramp.domain.support.Gates
import com.circaso.ramp.domain.support.PartnerRoute
import com.circaso.shared.Asset
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.map
import java.time.Clock

/** R2 for a person who sells through a payment partner; null when a merchant's price is wanted. */
class QuotePartnerSale(private val route: PartnerRoute) {
    suspend operator fun invoke(command: QuoteCommand): Resource<PartnerQuote>? {
        if (command.direction != Direction.OFF_RAMP || !route.isOpenTo(command.userId, command.network)) return null
        val request =
            CashOutAsk(
                userId = command.userId,
                network = command.network,
                blockchain = command.blockchain,
                receive = command.fiatMinor?.let { FiatAmount(it, RampSettings.FIAT) },
                pay = command.assetMinor?.let { Money(it.toBigInteger(), Asset.USDC) },
                phone = command.phone,
            )
        return route.cashOut
            ?.quote(request)
            ?.let { PartnerRoute.inOurWords(it) }
            ?.map(::PartnerQuote)
    }
}

/**
 * R7 for a price a payment partner gave; null for a merchant's. Somebody who has since been moved to the partner route
 * can't start a merchant's sale from an older price, but the same request again still finds the sale it made. A price
 * of nobody's has expired and somebody else's isn't found, as [StartOffRamp] has it.
 */
class StartPartnerSale(
    private val route: PartnerRoute,
    private val orders: OrderRepository,
    private val quotes: QuoteRepository,
    private val clock: Clock,
) {
    /** [ipAddress] is the caller's, which the partner is told. */
    suspend operator fun invoke(command: StartOffRampCommand, ipAddress: String): Resource<PartnerSale>? {
        val cashOut = route.cashOut ?: return null
        when (cashOut.quoteOwner(command.userId, command.quoteId.value)) {
            CashOutQuoteOwner.THEY -> Unit
            CashOutQuoteOwner.SOMEBODY_ELSE -> return Resource.error(RampError.QuoteNotFound)
            CashOutQuoteOwner.NOBODY -> return refusal(command)?.let { Resource.error(it) }
        }
        val start =
            CashOutStart(command.userId, command.network, command.quoteId.value, command.phone, ipAddress)
        return PartnerRoute.inOurWords(cashOut.start(start)).map(::PartnerSale)
    }

    /** Why no sale is made from a price that isn't a partner's; null when it is for the merchants' route to say. */
    private suspend fun refusal(command: StartOffRampCommand): RampError? {
        val isMerchants =
            !route.isOpenTo(command.userId, command.network) || orders.byQuote(command.quoteId) != null
        if (isMerchants) return null
        val owner = quotes.find(command.quoteId, clock.instant())?.userId
        return if (owner == null || owner == command.userId) RampError.QuoteExpired else RampError.QuoteNotFound
    }
}

/** R4 for a sale through a payment partner; null when the person has no such sale. */
class GetPartnerSale(private val route: PartnerRoute) {
    suspend operator fun invoke(userId: UserId, orderId: RampOrderId): PartnerSale? =
        route.cashOut?.order(userId, orderId.value)?.let(::PartnerSale)
}

/** R6 for a sale through a payment partner; null when the person has no such sale. */
class CancelPartnerSale(private val route: PartnerRoute) {
    suspend operator fun invoke(userId: UserId, orderId: RampOrderId): Resource<PartnerSale>? {
        val cashOut = route.cashOut ?: return null
        cashOut.order(userId, orderId.value) ?: return null
        return PartnerRoute.inOurWords(cashOut.cancel(userId, orderId.value)).map(::PartnerSale)
    }
}

/** R10: the wording a person agrees to before their details go to the partner. */
class GetPartnerConsent(private val route: PartnerRoute) {
    suspend operator fun invoke(userId: UserId, network: Network): Resource<CashOutConsent> =
        route.cashOut?.consent(userId, network)?.let { PartnerRoute.inOurWords(it) }
            ?: Resource.error(RampError.OffRampUnavailable)
}

/** R10: records that the person agreed to the wording that was on their screen. */
class AgreeToPartner(private val route: PartnerRoute) {
    suspend operator fun invoke(
        userId: UserId,
        network: Network,
        version: String,
    ): Resource<CashOutConsent> =
        route.cashOut?.agree(userId, network, version)?.let { PartnerRoute.inOurWords(it) }
            ?: Resource.error(RampError.OffRampUnavailable)
}

/** What bars a person from trading on a network, for payments, which keeps neither the block list nor the checks. */
class GetCashOutStanding(private val gates: Gates) {
    suspend operator fun invoke(userId: UserId, network: Network): CashOutStanding =
        when (gates.refusal(userId, gates.settingsOf(network))) {
            null -> CashOutStanding.CLEAR
            RampError.KycRequired -> CashOutStanding.KYC_REQUIRED
            else -> CashOutStanding.BLOCKED
        }
}

/** Tells the person that their sale through a partner moved, with the frame every order's move sends. */
class TellPartnerSaleMoved(private val frames: FrameSender) {
    suspend operator fun invoke(order: CashOutOrder) = frames.saleUpdated(order)
}
