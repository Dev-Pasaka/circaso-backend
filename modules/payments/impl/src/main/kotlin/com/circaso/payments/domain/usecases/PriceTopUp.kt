package com.circaso.payments.domain.usecases

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.TopUpAmount
import com.circaso.integrations.api.TopUpAsk
import com.circaso.integrations.api.TopUpLimits
import com.circaso.integrations.api.TopUpQuote
import com.circaso.payments.api.TopUpPriceAsk
import com.circaso.payments.api.TopUpPriceView
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.TopUpPrice
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.repositories.TopUpPriceRepository
import com.circaso.payments.domain.support.CashOutChains
import com.circaso.payments.domain.support.TopUpChoice
import com.circaso.payments.domain.support.TopUpGate
import com.circaso.payments.domain.support.TopUpPick
import com.circaso.payments.domain.support.TopUpViews
import com.circaso.payments.domain.support.isAboutAmount
import com.circaso.payments.domain.support.refused
import com.circaso.shared.Asset
import com.circaso.shared.Resource
import com.circaso.shared.Uuid7
import com.circaso.wallet.api.Wallets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * The partner's live price for a top-up. The partner is asked about an amount and a route, never about a person, until
 * there is a price; then whether it takes this person for these amounts, so that nobody is shown a price they can't
 * use. A price reserves nothing, asks for no money and holds a minute at most.
 */
class PriceTopUp(
    private val gate: TopUpGate,
    private val choice: TopUpChoice,
    private val prices: TopUpPriceRepository,
    private val wallets: Wallets,
    private val views: TopUpViews,
    private val alerts: PaymentAlerts,
    private val clock: Clock,
) {
    suspend operator fun invoke(request: TopUpPriceAsk): Resource<TopUpPriceView> {
        val settings =
            when (val entered = gate.enter(request.userId, request.network)) {
                is Resource.Error -> return entered
                is Resource.Success -> entered.data
            }
        if (request.blockchain != CashOutChains.of(request.network)) {
            return Resource.error(PaymentsError.ChainUnsupported)
        }
        val amount = amountOf(request) ?: return Resource.error(PaymentsError.AmountInvalid)
        val payer =
            when (val found = gate.payerOf(request.userId)) {
                is Resource.Error -> return found
                is Resource.Success -> found.data
            }
        wallets.depositAddress(request.userId, request.blockchain)
            ?: return Resource.error(PaymentsError.WalletRequired)
        if (settings.onRampOrdersAllowed <= 0) return Resource.error(PaymentsError.PartnerUnavailable)
        val pick =
            when (val found = choice.forTopUp(request.network, amount)) {
                is Resource.Error -> return found
                is Resource.Success -> found.data
            }
        return when (val price = price(request, pick, TopUpAsk(pick.route, amount))) {
            is Resource.Error -> price
            is Resource.Success -> Resource.success(views.of(price.data, payer.phone.masked()))
        }
    }

    /** Exactly one side, above zero; shillings are whole, which is all M-Pesa can carry. */
    private fun amountOf(request: TopUpPriceAsk): TopUpAmount? {
        val pay = request.pay
        val receive = request.receive
        return when {
            pay != null && receive == null -> {
                TopUpAmount.Pay(pay).takeIf { pay.amountMinor > 0 && pay.isWholeUnits }
            }

            receive != null && pay == null -> {
                TopUpAmount.Receive(receive).takeIf {
                    receive.amountMinor.signum() > 0 && receive.asset == Asset.USDC
                }
            }

            else -> {
                null
            }
        }
    }

    private suspend fun price(
        request: TopUpPriceAsk,
        pick: TopUpPick,
        ask: TopUpAsk,
    ): Resource<TopUpPrice> {
        val quote =
            when (val answer = pick.partner.quote(request.network, ask)) {
                is Resource.Error -> return refusal(request, pick, ask, answer)
                is Resource.Success -> answer.data
            }
        if (!isForWhatWasAsked(quote, ask)) {
            alerts.stuck("top-up price at ${pick.name}", "not_what_was_asked")
            return Resource.error(PaymentsError.PartnerUnavailable)
        }
        sideOutside(quote, pick.limits)?.let {
            return Resource.error(PaymentsError.TopUpLimitExceeded.of(pick.limits, it))
        }
        val identity = gate.identity(request.userId, request.network, pick.name, quote)
        if (identity is Resource.Error) return identity
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        // The checks took their time: a price that ran out meanwhile isn't worth showing.
        if (!quote.expiresAt.isAfter(now)) return Resource.error(PaymentsError.PartnerUnavailable)
        val price =
            TopUpPrice(
                quoteId = Uuid7.generate(now),
                userId = request.userId,
                network = request.network,
                partner = pick.name,
                ask = ask,
                quote = quote,
                expiresAt = minOf(now.plus(LIFETIME), quote.expiresAt.truncatedTo(ChronoUnit.MICROS)),
                createdAt = now,
            )
        prices.insert(price)
        return Resource.success(price)
    }

    /** The side of [quote] outside the partner's live limits; null when both are inside. */
    private fun sideOutside(quote: TopUpQuote, limits: TopUpLimits): TopUpAmount? =
        when {
            quote.pay.amountMinor !in limits.payMin.amountMinor..limits.payMax.amountMinor -> {
                TopUpAmount.Pay(quote.pay)
            }

            quote.receive !in limits.receiveMin..limits.receiveMax -> {
                TopUpAmount.Receive(quote.receive)
            }

            else -> {
                null
            }
        }

    /** The side the person typed is theirs to decide. Shillings must be whole, or M-Pesa would ask for another sum. */
    private fun isForWhatWasAsked(quote: TopUpQuote, ask: TopUpAsk): Boolean {
        val isTheirSide =
            when (val amount = ask.amount) {
                is TopUpAmount.Pay -> quote.pay == amount.amount
                is TopUpAmount.Receive -> quote.receive == amount.amount
            }
        return isTheirSide && quote.receive.asset == ask.route.asset && quote.receive.amountMinor.signum() > 0 &&
            quote.pay.currency == ask.route.currency && quote.pay.amountMinor > 0 && quote.pay.isWholeUnits &&
            quote.expiresAt.isAfter(Instant.now(clock))
    }

    private fun refusal(
        request: TopUpPriceAsk,
        pick: TopUpPick,
        ask: TopUpAsk,
        answer: Resource.Error,
    ): Resource.Error {
        val reason = (answer.error as? IntegrationError.PartnerRefused)?.reason
        reason?.let { alerts.refused(pick.name, request.network, it) }
        val isAmount = reason != null && reason.isAboutAmount()
        return Resource.Error(
            if (isAmount) {
                PaymentsError.TopUpLimitExceeded.of(pick.limits, ask.amount)
            } else {
                PaymentsError.PartnerUnavailable
            },
        )
    }

    private companion object {
        val LIFETIME: Duration = Duration.ofSeconds(60)
    }
}
