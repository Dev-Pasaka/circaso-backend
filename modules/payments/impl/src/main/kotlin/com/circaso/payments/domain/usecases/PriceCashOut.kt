package com.circaso.payments.domain.usecases

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerLimits
import com.circaso.integrations.api.PartnerQuote
import com.circaso.integrations.api.PayoutAmount
import com.circaso.integrations.api.PayoutAsk
import com.circaso.payments.api.CashOutAsk
import com.circaso.payments.api.CashOutQuote
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.CashOutPrice
import com.circaso.payments.domain.models.PartnerPick
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.repositories.PriceRepository
import com.circaso.payments.domain.support.CashOutChains
import com.circaso.payments.domain.support.CashOutGate
import com.circaso.payments.domain.support.CashOutViews
import com.circaso.payments.domain.support.PartnerChoice
import com.circaso.payments.domain.support.isAboutAmount
import com.circaso.payments.domain.support.refused
import com.circaso.shared.Asset
import com.circaso.shared.Resource
import com.circaso.shared.Uuid7
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * The partner's live price for a cash-out, before anything is agreed or shared: it is asked about an amount and a
 * route, never about a person. The number is checked first, so that nobody is given a price for a payout that can't be
 * made. A price reserves nothing, and holds a minute at most.
 */
class PriceCashOut(
    private val gate: CashOutGate,
    private val choice: PartnerChoice,
    private val prices: PriceRepository,
    private val views: CashOutViews,
    private val alerts: PaymentAlerts,
    private val clock: Clock,
) {
    suspend operator fun invoke(request: CashOutAsk): Resource<CashOutQuote> {
        val settings =
            when (val entered = gate.enter(request.userId, request.network)) {
                is Resource.Error -> return entered
                is Resource.Success -> entered.data
            }
        if (request.blockchain != CashOutChains.of(request.network)) {
            return Resource.error(PaymentsError.ChainUnsupported)
        }
        val amount = amountOf(request) ?: return Resource.error(PaymentsError.AmountInvalid)
        val operator =
            when (val found = gate.operatorFor(request.userId, request.phone)) {
                is Resource.Error -> return found
                is Resource.Success -> found.data
            }
        if (settings.ordersAllowed <= 0) return Resource.error(PaymentsError.PartnerUnavailable)
        return when (
            val pick = choice.forPayout(request.network, CashOutChains.way(request.network, operator), amount)
        ) {
            is Resource.Error -> pick
            is Resource.Success -> price(request, pick.data, PayoutAsk(pick.data.route, amount))
        }
    }

    /** Exactly one side, above zero; shillings are whole, which is all M-Pesa can carry. */
    private fun amountOf(request: CashOutAsk): PayoutAmount? {
        val receive = request.receive
        val pay = request.pay
        return when {
            receive != null && pay == null -> {
                PayoutAmount.Receive(receive).takeIf { receive.amountMinor > 0 && receive.isWholeUnits }
            }

            pay != null && receive == null -> {
                PayoutAmount.Pay(pay).takeIf { pay.amountMinor.signum() > 0 && pay.asset == Asset.USDC }
            }

            else -> {
                null
            }
        }
    }

    private suspend fun price(
        request: CashOutAsk,
        pick: PartnerPick,
        ask: PayoutAsk,
    ): Resource<CashOutQuote> {
        val quote =
            when (val answer = pick.partner.quote(request.network, ask)) {
                is Resource.Error -> return refusal(request, pick, ask, answer)
                is Resource.Success -> answer.data
            }
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        if (!isForWhatWasAsked(quote, ask, now)) {
            alerts.stuck("price at ${pick.name}", "not_what_was_asked")
            return Resource.error(PaymentsError.PartnerUnavailable)
        }
        sideOutside(quote, pick.limits)?.let { return Resource.error(PaymentsError.LimitExceeded.of(pick.limits, it)) }
        val price =
            CashOutPrice(
                quoteId = Uuid7.generate(now),
                userId = request.userId,
                network = request.network,
                partner = pick.name,
                ask = ask,
                quote = quote,
                expiresAt = minOf(now.plus(LIFETIME), quote.expiresAt),
                createdAt = now,
            )
        prices.insert(price)
        return Resource.success(views.of(price))
    }

    /**
     * The side of [quote] that is outside the partner's live limits; null when both are inside. Only what was typed was
     * checked before asking, and the partner would refuse the order for the other. Their step is about typed amounts.
     */
    private fun sideOutside(quote: PartnerQuote, limits: PartnerLimits): PayoutAmount? =
        when {
            quote.pay !in limits.payMin..limits.payMax -> {
                PayoutAmount.Pay(quote.pay)
            }

            quote.receive.amountMinor !in limits.receiveMin.amountMinor..limits.receiveMax.amountMinor -> {
                PayoutAmount.Receive(quote.receive)
            }

            else -> {
                null
            }
        }

    /** The side the person typed is theirs to decide: a partner may only answer the other one. */
    private fun isForWhatWasAsked(
        quote: PartnerQuote,
        ask: PayoutAsk,
        now: Instant,
    ): Boolean {
        val isTheirSide =
            when (val amount = ask.amount) {
                is PayoutAmount.Receive -> quote.receive == amount.amount
                is PayoutAmount.Pay -> quote.pay == amount.amount
            }
        return isTheirSide && quote.pay.asset == ask.route.asset && quote.pay.amountMinor.signum() > 0 &&
            quote.receive.currency == ask.route.currency && quote.receive.amountMinor > 0 &&
            quote.expiresAt.isAfter(now)
    }

    private fun refusal(
        request: CashOutAsk,
        pick: PartnerPick,
        ask: PayoutAsk,
        answer: Resource.Error,
    ): Resource.Error {
        val reason = (answer.error as? IntegrationError.PartnerRefused)?.reason
        reason?.let { alerts.refused(pick.name, request.network, it) }
        val isAmount = reason != null && reason.isAboutAmount()
        return Resource.Error(
            if (isAmount) PaymentsError.LimitExceeded.of(pick.limits, ask.amount) else PaymentsError.PartnerUnavailable,
        )
    }

    private companion object {
        val LIFETIME: Duration = Duration.ofSeconds(60)
    }
}
