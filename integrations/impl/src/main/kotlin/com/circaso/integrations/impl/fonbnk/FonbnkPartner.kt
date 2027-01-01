package com.circaso.integrations.impl.fonbnk

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.NewPartnerOrder
import com.circaso.integrations.api.PartnerLimits
import com.circaso.integrations.api.PartnerNeed
import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerQuote
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.PartnerVerification
import com.circaso.integrations.api.PartnerVerificationAsk
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PayoutAsk
import com.circaso.integrations.api.PayoutDestination
import com.circaso.integrations.api.PayoutRoute
import com.circaso.integrations.api.TopUpPartner
import com.circaso.shared.Network
import com.circaso.shared.OnceIn
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration

/**
 * Fonbnk (docs.fonbnk.com, server to server) as a [PaymentPartner]: a person's USDC on Base paid out to M-Pesa in
 * Kenya, the same way back ([FonbnkTopUps]), and nothing else it can do. It has no test network we use, so it is
 * there on [Network.MAINNET] only, and only when [client] exists, which it does when this server has both keys.
 *
 * Log lines name the operation, a status and Fonbnk's error code. Never a URL, a body or an exception's message, and
 * no failure carries a cause: a cause is logged by whoever handles the failure.
 */
internal class FonbnkPartner(private val client: FonbnkClient?, clock: Clock = Clock.systemUTC()) : PaymentPartner {
    private val log = LoggerFactory.getLogger(FonbnkPartner::class.java)

    /** What is missing is the project's, not the person's, and everybody who asks runs into it. */
    private val missingLinks = OnceIn(Duration.ofHours(1), clock)

    override fun isAvailable(network: Network): Boolean = on(network) != null

    override val topUps: TopUpPartner = FonbnkTopUps(::on)

    // ---- Reads -----------------------------------------------------------------------------------------------------

    override suspend fun payoutRoutes(network: Network): Resource<List<PayoutRoute>> {
        val fonbnk = on(network) ?: return FonbnkAnswers.notConfigured()
        return FonbnkAnswers.resource(fonbnk.read("currencies", "/api/v2/currencies"), "currencies") { text ->
            when (val check = routeOf(text)) {
                null -> {
                    null
                }

                is RouteCheck.Open -> {
                    Resource.success(listOf(check.route))
                }

                is RouteCheck.Closed -> {
                    log.warn("fonbnk route closed: missing={}", check.reason)
                    Resource.success(emptyList())
                }
            }
        }
    }

    override suspend fun limits(network: Network, route: PayoutRoute): Resource<PartnerLimits> {
        val fonbnk = on(network) ?: return FonbnkAnswers.notConfigured()
        if (!Rail.serves(route)) return FonbnkAnswers.refused(PartnerRefusal.ROUTE_UNAVAILABLE)
        val answer = fonbnk.read("order_limits", "/api/v2/order-limits", Rail.limitsQuery)
        return FonbnkAnswers.resource(answer, "order_limits") { text ->
            val reply = readOrNull(LimitsReply.serializer(), text)
            when {
                reply == null -> null
                !reply.supported -> FonbnkAnswers.unsupported(reply.unsupportedReason?.errorCode)
                else -> limitsOf(reply)?.let(::offered)
            }
        }
    }

    /** Limits that no amount fits are a closed route, not limits. */
    private fun offered(limits: PartnerLimits): Resource<PartnerLimits> {
        if (!isCrossed(limits)) return Resource.success(limits)
        log.warn("fonbnk route closed: limits=crossed")
        return FonbnkAnswers.refused(PartnerRefusal.ROUTE_UNAVAILABLE)
    }

    override suspend fun quote(network: Network, ask: PayoutAsk): Resource<PartnerQuote> {
        val fonbnk = on(network) ?: return FonbnkAnswers.notConfigured()
        if (!Rail.serves(ask.route)) return FonbnkAnswers.refused(PartnerRefusal.ROUTE_UNAVAILABLE)
        val legs =
            Rail.legs(ask) ?: return Resource.error(IntegrationError.Rejected("The partner can't price this amount."))
        val answer = fonbnk.price("quote", "/api/v2/quote", encode(QuoteBody.serializer(), legs))
        return FonbnkAnswers.resource(answer, "quote") { text ->
            readOrNull(QuoteReply.serializer(), text)?.let {
                priced(it, feesOf(text), ask.route.tokenAddress)
            }
        }
    }

    /** A quote we could not turn into an order is no price at all: the route is closed instead. */
    private fun priced(
        reply: QuoteReply,
        fees: FeeLines,
        tokenAddress: String,
    ): Resource<PartnerQuote>? {
        val currencies = checkCurrencies(reply, tokenAddress)
        if (currencies != CurrencyCheck.MATCHES) {
            log.warn("fonbnk quote not used: currencies={}", currencies)
            return null
        }
        val unknownField = unknownFieldOf(reply)
        val transferType = reply.deposit?.transferType
        if (unknownField != null || (transferType != null && transferType != MANUAL_TRANSFER)) {
            log.warn("fonbnk route closed: field={} transferType={}", fieldWord(unknownField), statusWord(transferType))
            return FonbnkAnswers.refused(closureOf(unknownField, transferType))
        }
        if (!fees.isComplete) {
            log.warn("fonbnk quote not used: it has a fee that can't be read")
            return null
        }
        return quoteOf(reply, fees)?.let { Resource.success(it) }
    }

    override suspend fun order(network: Network, partnerOrderId: String): Resource<PartnerOrder> {
        val fonbnk = on(network) ?: return FonbnkAnswers.notConfigured()
        val answer = fonbnk.read("order", ORDER_PATH, listOf("orderId" to partnerOrderId))
        return FonbnkAnswers.resource(answer, "order") { text ->
            orderNamed(partnerOrderId, text)?.let { Resource.success(it) }
        }
    }

    override suspend fun orderByReference(network: Network, reference: String): Resource<PartnerOrder?> {
        val fonbnk = on(network) ?: return FonbnkAnswers.notConfigured()
        val answer = fonbnk.read("order_by_reference", ORDER_PATH, listOf("orderParams" to reference))
        val found =
            FonbnkAnswers.resource(answer, "order_by_reference") { text ->
                orderIn(text)?.takeIf { it.reference == reference }?.let { Resource.success(it) }
            }
        val refusal = ((found as? Resource.Error)?.error as? IntegrationError.PartnerRefused)?.reason
        return if (refusal == PartnerRefusal.NO_SUCH_ORDER) Resource.success(null) else found
    }

    override suspend fun verification(network: Network, ask: PartnerVerificationAsk): Resource<PartnerVerification> {
        val fonbnk = on(network) ?: return FonbnkAnswers.notConfigured()
        val answer = fonbnk.read("user_kyc", FonbnkVerification.PATH, FonbnkVerification.queryOf(ask))
        return FonbnkAnswers.resource(answer, "user_kyc") { text ->
            val reply = readOrNull(KycReply.serializer(), text) ?: return@resource null
            FonbnkVerification
                .missingLink(reply)
                ?.takeIf { missingLinks.isFirst(it) }
                ?.let { log.error("fonbnk gave no usable page link: {}", it) }
            FonbnkVerification.read(reply)?.let { Resource.success(it) }
        }
    }

    // ---- Never sent twice ------------------------------------------------------------------------------------------

    override suspend fun createOrder(network: Network, order: NewPartnerOrder): PartnerReply<PartnerOrder> {
        val fonbnk = on(network) ?: return PartnerReply.NotSent
        val legs = Rail.legs(order.ask)
        if (legs == null || !Rail.serves(order.ask.route)) return PartnerReply.NotSent
        val phone =
            when (val destination = order.destination) {
                is PayoutDestination.MobileMoney -> destination.phone
            }
        if (!Rail.reaches(phone)) {
            log.warn("fonbnk order not sent: the payee isn't a mobile number of the route's country")
            return PartnerReply.NotSent
        }
        val body =
            CreateOrderBody(
                quoteId = order.quote.partnerQuoteId,
                userEmail = order.customer.email,
                userCountryIsoCode = order.customer.countryIso,
                userIp = order.customer.ipAddress,
                deposit = legs.deposit,
                payout = legs.payout,
                fieldsToCreateOrder = fieldsFor(order, phone),
                orderParams = order.reference,
            )
        val answer = fonbnk.order("create_order", ORDER_PATH, encode(CreateOrderBody.serializer(), body))
        return FonbnkAnswers.reply(answer, "create_order") { text ->
            createdOrderIn(text, order.ask.route.tokenAddress)
                ?.takeIf { it.reference == null || it.reference == order.reference }
        }
    }

    /** The refund address goes along only when the quote asked for it: Fonbnk may refuse a field it didn't name. */
    private fun fieldsFor(order: NewPartnerOrder, phone: PhoneNumber): OrderFields =
        OrderFields(
            phoneNumber = phone.e164.removePrefix("+"),
            blockchainWalletAddress =
                order.customer.walletAddress.takeIf { PartnerNeed.REFUND_ADDRESS in order.quote.needs },
        )

    override suspend fun confirmDeposit(
        network: Network,
        partnerOrderId: String,
        txHash: String,
    ): PartnerReply<PartnerOrder> {
        val fonbnk = on(network) ?: return PartnerReply.NotSent
        val body = ConfirmOrderBody(partnerOrderId, ConfirmFields(txHash))
        val answer =
            fonbnk.order("confirm_order", "$ORDER_PATH/confirm", encode(ConfirmOrderBody.serializer(), body))
        return FonbnkAnswers.reply(answer, "confirm_order") { text -> orderNamed(partnerOrderId, text) }
    }

    override suspend fun cancel(network: Network, partnerOrderId: String): PartnerReply<PartnerOrder> {
        val fonbnk = on(network) ?: return PartnerReply.NotSent
        val body = encode(CancelOrderBody.serializer(), CancelOrderBody(partnerOrderId))
        val answer = fonbnk.order("cancel_order", "$ORDER_PATH/cancel", body)
        return FonbnkAnswers.reply(answer, "cancel_order") { text -> orderNamed(partnerOrderId, text) }
    }

    // ---- Answers ---------------------------------------------------------------------------------------------------

    private fun orderNamed(partnerOrderId: String, text: String): PartnerOrder? =
        orderIn(text)?.takeIf { it.partnerOrderId == partnerOrderId }

    private fun orderIn(text: String): PartnerOrder? =
        orderReplyOf(text)?.let { checked(it, isQuoteHonoured = null, receiptOf(text), tokenAddress = null) }

    /**
     * What a create answers. Without a word on whether the quote was used it can't be trusted, so it isn't read. One
     * that doesn't name its coin is, without the address: USDC must not go where another coin may be expected.
     */
    private fun createdOrderIn(text: String, tokenAddress: String): PartnerOrder? {
        val reply = readOrNull(CreateOrderReply.serializer(), text)
        val order = reply?.order ?: return null
        val isQuoteHonoured = reply.quoteUsed ?: return null
        val answered = checked(order, isQuoteHonoured, receiptOf(text), tokenAddress) ?: return null
        val isOurCoin = checkCurrencies(order, tokenAddress) == CurrencyCheck.MATCHES
        val created = if (isOurCoin) answered else answered.withoutAddress()
        // The order exists, so it is still answered, but nobody can pay into it.
        if (created.depositAddress == null) {
            log.warn("fonbnk order created without a usable deposit address: order={}", idWord(order.id))
        }
        return created
    }

    /**
     * An order in other money than ours is not read. One that names no money is, with a warning: it has been made, and
     * must stay readable ([createdOrderIn] then holds back its address). [tokenAddress] is null where we have no
     * contract to compare with.
     */
    private fun checked(
        reply: OrderReply,
        isQuoteHonoured: Boolean?,
        receipt: String?,
        tokenAddress: String?,
    ): PartnerOrder? {
        val currencies = checkCurrencies(reply, tokenAddress)
        if (currencies != CurrencyCheck.MATCHES) {
            log.warn("fonbnk order's currencies not confirmed: order={} currencies={}", idWord(reply.id), currencies)
        }
        if (currencies == CurrencyCheck.DIFFERS) return null
        val order = orderOf(reply, isQuoteHonoured, receipt)
        if (order?.status == PartnerOrderStatus.UNRECOGNISED) {
            log.warn("fonbnk status not recognised: order={} status={}", idWord(reply.id), statusWord(reply.status))
        }
        return order
    }

    private fun on(network: Network): FonbnkClient? = client.takeIf { network == Network.MAINNET }

    companion object {
        /** Its name in staff's settings and in its webhook address. */
        const val NAME = "fonbnk"
    }
}
