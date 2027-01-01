package com.circaso.payments.domain.usecases

import com.circaso.identity.api.SignInEmails
import com.circaso.integrations.api.NewTopUpOrder
import com.circaso.integrations.api.PartnerCustomer
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.TopUpOrder
import com.circaso.integrations.api.TopUpPartner
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.api.TopUpStart
import com.circaso.payments.api.TopUpView
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.ContractMatch
import com.circaso.payments.domain.models.PartnerCallKey
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.models.PriceFees
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.models.TopUpPrice
import com.circaso.payments.domain.models.TopUpReason
import com.circaso.payments.domain.models.TopUpState
import com.circaso.payments.domain.ports.Transactor
import com.circaso.payments.domain.support.PartnerCallResult
import com.circaso.payments.domain.support.PartnerCalls
import com.circaso.payments.domain.support.PartnerReads
import com.circaso.payments.domain.support.RouteContracts
import com.circaso.payments.domain.support.TopUpChoice
import com.circaso.payments.domain.support.TopUpDriver
import com.circaso.payments.domain.support.TopUpFlow
import com.circaso.payments.domain.support.TopUpGate
import com.circaso.payments.domain.support.TopUpPayer
import com.circaso.payments.domain.support.TopUpPreparation
import com.circaso.payments.domain.support.TopUpRows
import com.circaso.payments.domain.support.TopUpSchedule
import com.circaso.payments.domain.support.TopUpViews
import com.circaso.payments.domain.support.isAboutAmount
import com.circaso.shared.Resource
import com.circaso.shared.getOrNull
import com.circaso.wallet.api.Wallets
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.Duration
import java.time.temporal.ChronoUnit

/**
 * Makes a top-up's order at the partner, from a price the person accepted. Our row comes first, with the price used
 * up, the person's one open place taken and one of staff's allowed orders spent, in one transaction; only then is the
 * partner asked, once. The USDC goes to the person's own wallet as ours has it, and the shillings come from the number
 * their account is verified with; neither is taken from the app.
 *
 * An answer that is lost leaves the order `CREATING`: the partner may have made it, so the person can't start another
 * while it is looked for, and they are never asked to pay one whose price and wallet weren't checked.
 */
class StartTopUp(
    private val gate: TopUpGate,
    private val choice: TopUpChoice,
    private val rows: TopUpRows,
    private val contracts: RouteContracts,
    private val reads: PartnerReads,
    private val emails: SignInEmails,
    private val wallets: Wallets,
    private val calls: PartnerCalls,
    private val flow: TopUpFlow,
    private val driver: TopUpDriver,
    private val transactor: Transactor,
    private val views: TopUpViews,
    private val clock: Clock,
) {
    suspend operator fun invoke(command: TopUpStart): Resource<TopUpView> {
        rows.orders.byQuote(command.quoteId)?.let { return again(command, it) }
        val prepared =
            when (val checked = prepare(command)) {
                is Resource.Error -> return checked
                is Resource.Success -> checked.data
            }
        // From here on it runs to its end: an app that hangs up must not leave an order half made.
        return withContext(NonCancellable) {
            when (val written = write(prepared.order)) {
                is Resource.Error -> rows.orders.byQuote(command.quoteId)?.let { again(command, it) } ?: written
                is Resource.Success -> create(command, prepared)
            }
        }
    }

    /** The same price again: the order it made, whatever the switches say now. */
    private suspend fun again(command: TopUpStart, order: TopUp): Resource<TopUpView> =
        if (order.userId == command.userId) {
            Resource.success(views.of(order))
        } else {
            Resource.error(PaymentsError.QuoteNotFound)
        }

    private suspend fun prepare(command: TopUpStart): Resource<TopUpPreparation> {
        val settings =
            when (val entered = gate.enter(command.userId, command.network)) {
                is Resource.Error -> return entered
                is Resource.Success -> entered.data
            }
        val price =
            when (val found = priceOf(command)) {
                is Resource.Error -> return found
                is Resource.Success -> found.data
            }
        val partner = partnerOf(price, settings) ?: return Resource.error(PaymentsError.PartnerUnavailable)
        val payer =
            when (val found = gate.payerOf(command.userId)) {
                is Resource.Error -> return found
                is Resource.Success -> found.data
            }
        // The price was for a payer on that operator's network, and is handed back with its route.
        if (payer.operator != price.ask.route.operator) return Resource.error(PaymentsError.PhoneUnsupported)
        val email = emails.of(command.userId) ?: return Resource.error(PaymentsError.EmailUnconfirmed)
        if (rows.cashOuts.openIdOf(command.userId) != null || gate.hasOtherOrder(command.userId)) {
            return Resource.error(PaymentsError.OrderInProgress)
        }
        val address =
            wallets.depositAddress(command.userId, price.ask.route.blockchain)
                ?: return Resource.error(PaymentsError.WalletRequired)
        val identity = gate.identity(command.userId, command.network, price.partner, price.quote)
        if (identity is Resource.Error) return identity
        // Asking took its time, and an order is never made on a price that ran out.
        if (!clock.instant().isBefore(price.expiresAt)) return Resource.error(PaymentsError.QuoteExpired)
        return Resource.success(TopUpPreparation(orderOf(price, payer, address), price, partner, payer, email))
    }

    private suspend fun priceOf(command: TopUpStart): Resource<TopUpPrice> {
        val price = rows.prices.find(command.quoteId)
        return when {
            price == null || price.userId != command.userId || price.network != command.network -> {
                Resource.error(PaymentsError.QuoteNotFound)
            }

            !clock.instant().isBefore(price.expiresAt) -> {
                Resource.error(PaymentsError.QuoteExpired)
            }

            else -> {
                Resource.success(price)
            }
        }
    }

    /** The price's partner while staff still have it on, with its coin still ours. */
    private fun partnerOf(price: TopUpPrice, settings: PaymentSettings): TopUpPartner? =
        choice.usable(price.partner, price.network)?.takeIf {
            price.partner in settings.onRampPartners &&
                contracts.match(price.network, price.ask.route) == ContractMatch.MATCHES
        }

    private fun orderOf(
        price: TopUpPrice,
        payer: TopUpPayer,
        address: String,
    ): TopUp {
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        return TopUp(
            orderId = PaymentOrderId.new(),
            quoteId = price.quoteId,
            userId = price.userId,
            network = price.network,
            partner = price.partner,
            state = TopUpState.CREATING,
            failureReason = null,
            holdsSlot = true,
            blockchain = price.ask.route.blockchain,
            tokenAddress = price.ask.route.tokenAddress,
            pay = price.quote.pay,
            receive = price.quote.receive,
            fees = PriceFees(price.quote.fees, price.quote.coinFees),
            maskedPayer = payer.phone.masked(),
            walletAddress = address,
            expiresAt = now.plus(PROVISIONAL_DEADLINE),
            partnerSide = null,
            partnerOrderId = null,
            missing = null,
            prompt = null,
            promptedAt = null,
            saidPaidAt = null,
            remindedAt = null,
            moneySeenAt = null,
            mpesaCode = null,
            payoutTxHash = null,
            deposit = null,
            stateSince = now,
            createdAt = now,
            updatedAt = now,
        )
    }

    /** All or nothing: an order that can't have its place or its allowance leaves no row and spends nothing. */
    private suspend fun write(order: TopUp): Resource<Unit> =
        transactor.attempt("top-ups.start") {
            when {
                !rows.orders.insert(order, TopUpSchedule.next(order, order.createdAt)) -> {
                    Resource.error(PaymentsError.OrderInProgress)
                }

                !rows.settings.takeOnRampAllowance(order.network) -> {
                    Resource.error(PaymentsError.PartnerUnavailable)
                }

                else -> {
                    flow.begin(order)
                    Resource.success(Unit)
                }
            }
        }

    private suspend fun create(command: TopUpStart, prepared: TopUpPreparation): Resource<TopUpView> {
        val order = prepared.order
        val asked =
            NewTopUpOrder(
                reference = order.orderId.toString(),
                quote = prepared.price.quote,
                ask = prepared.price.ask,
                payer = prepared.payer.phone,
                customer =
                    PartnerCustomer(
                        email = prepared.email.value,
                        countryIso = prepared.price.ask.route.countryIso,
                        ipAddress = command.ipAddress,
                        walletAddress = order.walletAddress,
                    ),
            )
        val key = PartnerCallKey(order.orderId, CallKind.CREATE_TOP_UP, order.partner, order.network, null)
        val result = calls.once(key) { prepared.partner.create(order.network, asked) }
        return when (val reply = (result as? PartnerCallResult.Replied)?.reply) {
            is PartnerReply.Accepted -> {
                answered(order, reply.value)
            }

            is PartnerReply.Refused -> {
                driver.neverStarted(order)
                Resource.error(refusalOf(prepared, reply.reason))
            }

            PartnerReply.NotSent -> {
                driver.neverStarted(order)
                Resource.error(PaymentsError.PartnerUnavailable)
            }

            PartnerReply.Unknown, null -> {
                Resource.success(views.of(driver.mayBeMade(order)))
            }
        }
    }

    private suspend fun answered(order: TopUp, answer: TopUpOrder): Resource<TopUpView> {
        val after = driver.created(order, answer)
        val isUntouched = after.state == TopUpState.FAILED && after.promptedAt == null
        return when {
            !isUntouched -> Resource.success(views.of(after))
            after.failureReason == TopUpReason.PRICE_CHANGED -> Resource.error(PaymentsError.PriceChanged)
            else -> Resource.error(PaymentsError.PartnerUnavailable)
        }
    }

    /** An amount the partner no longer takes is said with its limits as they are now. */
    private suspend fun refusalOf(prepared: TopUpPreparation, reason: PartnerRefusal): PaymentsError {
        if (!reason.isAboutAmount()) return PaymentsError.PartnerUnavailable
        val price = prepared.price
        val limits =
            reads
                .topUpLimits(price.partner, prepared.partner, price.network, price.ask.route, isLive = true)
                .getOrNull() ?: return PaymentsError.PartnerUnavailable
        return PaymentsError.TopUpLimitExceeded.of(limits, price.ask.amount)
    }

    private companion object {
        /** Until the partner gives its own. */
        val PROVISIONAL_DEADLINE: Duration = Duration.ofMinutes(30)
    }
}
