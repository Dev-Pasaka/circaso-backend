package com.circaso.payments.domain.usecases

import com.circaso.identity.api.SignInEmail
import com.circaso.identity.api.SignInEmails
import com.circaso.integrations.api.NewPartnerOrder
import com.circaso.integrations.api.PartnerCustomer
import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PaymentPartners
import com.circaso.integrations.api.PayoutDestination
import com.circaso.payments.api.CashOutOrder
import com.circaso.payments.api.CashOutStart
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutPrice
import com.circaso.payments.domain.models.CashOutReason
import com.circaso.payments.domain.models.CashOutState
import com.circaso.payments.domain.models.ContractMatch
import com.circaso.payments.domain.models.MoveSource
import com.circaso.payments.domain.models.PartnerCallKey
import com.circaso.payments.domain.models.PartnerSide
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.models.PriceFees
import com.circaso.payments.domain.ports.OrderAlert
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.ports.Transactor
import com.circaso.payments.domain.repositories.CashOutRepository
import com.circaso.payments.domain.repositories.ConsentRepository
import com.circaso.payments.domain.repositories.PriceRepository
import com.circaso.payments.domain.repositories.SettingsRepository
import com.circaso.payments.domain.support.CashOutFlow
import com.circaso.payments.domain.support.CashOutGate
import com.circaso.payments.domain.support.CashOutRows
import com.circaso.payments.domain.support.CashOutViews
import com.circaso.payments.domain.support.CheckSchedule
import com.circaso.payments.domain.support.CreatedOrder
import com.circaso.payments.domain.support.PartnerCallResult
import com.circaso.payments.domain.support.PartnerCalls
import com.circaso.payments.domain.support.PartnerReads
import com.circaso.payments.domain.support.PartnerWord
import com.circaso.payments.domain.support.PartnerWordings
import com.circaso.payments.domain.support.PreparedCashOut
import com.circaso.payments.domain.support.RouteContracts
import com.circaso.payments.domain.support.isAboutAmount
import com.circaso.shared.Resource
import com.circaso.shared.getOrNull
import com.circaso.wallet.api.Wallets
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.temporal.ChronoUnit

/**
 * Makes a cash-out's order at the partner, from a price the person accepted. Our row comes first, with the price used
 * up, the person's one open place taken and one of staff's allowed orders spent, all in one transaction; only then is
 * the partner asked, once. Its answer is checked against the price before anybody sees an address. An answer that
 * fails a check, a refusal or no answer at all ends the order there: it is never asked again and never payable, and the
 * person takes a new price.
 */
class StartCashOut(
    private val gate: CashOutGate,
    private val rows: CashOutRows,
    private val partners: PaymentPartners,
    private val wordings: PartnerWordings,
    private val contracts: RouteContracts,
    private val reads: PartnerReads,
    private val emails: SignInEmails,
    private val wallets: Wallets,
    private val calls: PartnerCalls,
    private val flow: CashOutFlow,
    private val transactor: Transactor,
    private val views: CashOutViews,
    private val alerts: PaymentAlerts,
    private val clock: Clock,
) {
    suspend operator fun invoke(command: CashOutStart): Resource<CashOutOrder> {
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
    private fun again(command: CashOutStart, order: CashOut): Resource<CashOutOrder> =
        if (order.userId == command.userId) {
            Resource.success(views.of(order))
        } else {
            Resource.error(PaymentsError.QuoteNotFound)
        }

    private suspend fun prepare(command: CashOutStart): Resource<PreparedCashOut> {
        val settings =
            when (val entered = gate.enter(command.userId, command.network)) {
                is Resource.Error -> return entered
                is Resource.Success -> entered.data
            }
        val price = rows.prices.find(command.quoteId)
        if (price == null || price.userId != command.userId || price.network != command.network) {
            return Resource.error(PaymentsError.QuoteNotFound)
        }
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        if (!now.isBefore(price.expiresAt)) return Resource.error(PaymentsError.QuoteExpired)
        val partner = partnerOf(price, settings) ?: return Resource.error(PaymentsError.PartnerUnavailable)
        val operator =
            when (val found = gate.operatorFor(command.userId, command.phone)) {
                is Resource.Error -> return found
                is Resource.Success -> found.data
            }
        // The price was for a payee on that operator's network, and is handed back with its route.
        if (operator != price.ask.route.operator) return Resource.error(PaymentsError.PhoneUnsupported)
        if (!hasAgreed(price)) return Resource.error(PaymentsError.ConsentRequired)
        val email = emails.of(command.userId) ?: return Resource.error(PaymentsError.EmailUnconfirmed)
        if (rows.orders.openIdOf(command.userId) != null || gate.hasOtherOrder(command.userId)) {
            return Resource.error(PaymentsError.OrderInProgress)
        }
        val address =
            wallets.depositAddress(command.userId, price.ask.route.blockchain)
                ?: return Resource.error(PaymentsError.WalletRequired)
        val order =
            CashOut(
                orderId = PaymentOrderId.new(),
                quoteId = price.quoteId,
                userId = command.userId,
                network = price.network,
                partner = price.partner,
                state = CashOutState.CREATING,
                failureReason = null,
                holdsSlot = true,
                blockchain = price.ask.route.blockchain,
                tokenAddress = price.ask.route.tokenAddress,
                pay = price.quote.pay,
                receive = price.quote.receive,
                fees = PriceFees(price.quote.fees, price.quote.coinFees),
                destinationKind = price.ask.route.kind,
                maskedDestination = command.phone.masked(),
                userAddress = address,
                depositAddress = null,
                payBy = now.plus(PartnerWord.PAY_WINDOW),
                partnerSide = null,
                partnerOrderId = null,
                missing = null,
                funding = null,
                payoutReference = null,
                refundTxHash = null,
                createdAt = now,
                updatedAt = now,
            )
        return Resource.success(PreparedCashOut(order, price, partner, email))
    }

    /** The price's partner while staff still have it on, with its coin still ours. */
    private fun partnerOf(price: CashOutPrice, settings: PaymentSettings): PaymentPartner? =
        partners.named(price.partner)?.takeIf {
            price.partner in settings.offRampPartners &&
                it.isAvailable(price.network) &&
                contracts.match(price.network, price.ask.route) == ContractMatch.MATCHES
        }

    private suspend fun hasAgreed(price: CashOutPrice): Boolean {
        val wording = wordings.of(price.partner) ?: return false
        return rows.consents.find(price.userId, price.partner, wording.version) != null
    }

    /** All or nothing: an order that can't have its place or its allowance leaves no row and spends nothing. */
    private suspend fun write(order: CashOut): Resource<Unit> =
        transactor.attempt("orders.start") {
            when {
                !rows.orders.insert(order, CheckSchedule.next(order, order.createdAt)) -> {
                    Resource.error(PaymentsError.OrderInProgress)
                }

                !rows.settings.takeAllowance(order.network) -> {
                    Resource.error(PaymentsError.PartnerUnavailable)
                }

                else -> {
                    flow.begin(order)
                    Resource.success(Unit)
                }
            }
        }

    private suspend fun create(command: CashOutStart, prepared: PreparedCashOut): Resource<CashOutOrder> {
        val order = prepared.order
        val asked =
            NewPartnerOrder(
                reference = order.orderId.toString(),
                quote = prepared.price.quote,
                ask = prepared.price.ask,
                destination = PayoutDestination.MobileMoney(command.phone),
                customer =
                    PartnerCustomer(
                        email = prepared.email.value,
                        countryIso = prepared.price.ask.route.countryIso,
                        ipAddress = command.ipAddress,
                        walletAddress = order.userAddress,
                    ),
            )
        val key = PartnerCallKey(order.orderId, CallKind.CREATE_ORDER, order.partner, order.network, null)
        val result = calls.once(key) { prepared.partner.createOrder(order.network, asked) }
        return when (val reply = (result as? PartnerCallResult.Replied)?.reply) {
            is PartnerReply.Accepted -> {
                accepted(order, reply.value)
            }

            is PartnerReply.Refused -> {
                end(order, CashOutReason.NOT_STARTED, null)
                Resource.error(refusalOf(prepared.price, reply.reason))
            }

            // Perhaps made, perhaps not. Nobody was shown an address, so nothing can be paid into it either way.
            PartnerReply.NotSent, PartnerReply.Unknown, null -> {
                end(order, CashOutReason.NOT_STARTED, null)
                Resource.error(PaymentsError.PartnerUnavailable)
            }
        }
    }

    private suspend fun accepted(order: CashOut, answer: PartnerOrder): Resource<CashOutOrder> =
        when (val check = PartnerWord.created(order, answer, clock.instant())) {
            is CreatedOrder.Unusable -> {
                alerts.order(OrderAlert.ANSWER_REFUSED, order, check.detail)
                end(order, check.reason, answer.partnerOrderId)
                val isPrice = check.reason == CashOutReason.PRICE_CHANGED
                Resource.error(if (isPrice) PaymentsError.PriceChanged else PaymentsError.PartnerUnavailable)
            }

            is CreatedOrder.Payable -> {
                opened(order, answer, check)
            }
        }

    /** Only from `CREATING`: the sweep may have given the order up meanwhile, and then its address is never shown. */
    private suspend fun opened(
        order: CashOut,
        answer: PartnerOrder,
        check: CreatedOrder.Payable,
    ): Resource<CashOutOrder> {
        val after =
            flow.move(order.orderId, MoveSource.PARTNER) { current ->
                if (current.state != CashOutState.CREATING) return@move null
                current.copy(
                    state = CashOutState.AWAITING_TRANSFER,
                    depositAddress = answer.depositAddress,
                    payBy = check.payBy.truncatedTo(ChronoUnit.MICROS),
                    partnerOrderId = answer.partnerOrderId,
                    partnerSide = PartnerSide.of(answer),
                )
            }
        return if (after?.state == CashOutState.AWAITING_TRANSFER) {
            Resource.success(views.of(after))
        } else {
            Resource.error(PaymentsError.PartnerUnavailable)
        }
    }

    private suspend fun end(
        order: CashOut,
        reason: CashOutReason,
        partnerOrderId: String?,
    ) {
        flow.move(order.orderId, MoveSource.PARTNER) { current ->
            current
                .takeIf { it.state == CashOutState.CREATING }
                ?.ended(CashOutState.FAILED, reason)
                ?.copy(partnerOrderId = partnerOrderId)
        }
    }

    /** An amount the partner no longer takes is said with its limits as they are now. */
    private suspend fun refusalOf(price: CashOutPrice, reason: PartnerRefusal): PaymentsError {
        if (!reason.isAboutAmount()) return PaymentsError.PartnerUnavailable
        val partner = partners.named(price.partner) ?: return PaymentsError.PartnerUnavailable
        val limits = reads.limits(price.partner, partner, price.network, price.ask.route, isLive = true).getOrNull()
        return limits?.let { PaymentsError.LimitExceeded.of(it, price.ask.amount) } ?: PaymentsError.PartnerUnavailable
    }
}
