package com.circaso.integrations.impl.fonbnk

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.NewTopUpOrder
import com.circaso.integrations.api.OneTimeCode
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.PayoutRoute
import com.circaso.integrations.api.TopUpAsk
import com.circaso.integrations.api.TopUpLimits
import com.circaso.integrations.api.TopUpNeed
import com.circaso.integrations.api.TopUpOrder
import com.circaso.integrations.api.TopUpPartner
import com.circaso.integrations.api.TopUpQuote
import com.circaso.shared.Network
import com.circaso.shared.Resource
import org.slf4j.LoggerFactory

/**
 * Buying USDC on Base with M-Pesa through Fonbnk: [FonbnkPartner] the other way round, with its rules on what is
 * logged. Only a plain M-Pesa prompt is taken (`stk_push`); an offer that first wants a one-time code is no route.
 */
internal class FonbnkTopUps(private val on: (Network) -> FonbnkClient?) : TopUpPartner {
    private val log = LoggerFactory.getLogger(FonbnkPartner::class.java)

    // ---- Reads -----------------------------------------------------------------------------------------------------

    override suspend fun routes(network: Network): Resource<List<PayoutRoute>> {
        val fonbnk = on(network) ?: return FonbnkAnswers.notConfigured()
        return FonbnkAnswers.resource(fonbnk.read("currencies", "/api/v2/currencies"), "currencies") { text ->
            when (val check = topUpRouteOf(text)) {
                null -> {
                    null
                }

                is RouteCheck.Open -> {
                    Resource.success(listOf(check.route))
                }

                is RouteCheck.Closed -> {
                    log.warn("fonbnk top-up route closed: missing={}", check.reason)
                    Resource.success(emptyList())
                }
            }
        }
    }

    override suspend fun oneTimeCode(network: Network): Resource<OneTimeCode> {
        val fonbnk = on(network) ?: return FonbnkAnswers.notConfigured()
        return FonbnkAnswers.resource(fonbnk.read("currencies", "/api/v2/currencies"), "currencies") { text ->
            Resource.success(oneTimeCodeOf(text))
        }
    }

    override suspend fun limits(network: Network, route: PayoutRoute): Resource<TopUpLimits> {
        val fonbnk = on(network) ?: return FonbnkAnswers.notConfigured()
        if (!Rail.serves(route)) return closed()
        val answer = fonbnk.read("top_up_limits", "/api/v2/order-limits", TopUpRail.limitsQuery)
        return FonbnkAnswers.resource(answer, "top_up_limits") { text ->
            val reply = readOrNull(LimitsReply.serializer(), text)
            when {
                reply == null -> null
                !reply.supported -> FonbnkAnswers.unsupported(reply.unsupportedReason?.errorCode)
                else -> topUpLimitsOf(reply)?.let(::offered)
            }
        }
    }

    private fun offered(limits: TopUpLimits): Resource<TopUpLimits> {
        if (!isCrossed(limits)) return Resource.success(limits)
        log.warn("fonbnk top-up route closed: limits=crossed")
        return closed()
    }

    override suspend fun quote(network: Network, ask: TopUpAsk): Resource<TopUpQuote> {
        val fonbnk = on(network) ?: return FonbnkAnswers.notConfigured()
        if (!Rail.serves(ask.route)) return closed()
        val legs =
            TopUpRail.legs(ask)
                ?: return Resource.error(IntegrationError.Rejected("The partner can't price this amount."))
        val answer = fonbnk.price("top_up_quote", "/api/v2/quote", encode(QuoteBody.serializer(), legs))
        return FonbnkAnswers.resource(answer, "top_up_quote") { text ->
            readOrNull(QuoteReply.serializer(), text)?.let { priced(it, text, ask.route.tokenAddress) }
        }
    }

    /** A quote that couldn't become an order paid by a plain prompt is no price: the route is closed instead. */
    private fun priced(
        reply: QuoteReply,
        text: String,
        tokenAddress: String,
    ): Resource<TopUpQuote>? {
        val currencies = checkTopUpCurrencies(reply, tokenAddress)
        if (currencies != CurrencyCheck.MATCHES) {
            log.warn("fonbnk top-up quote not used: currencies={}", currencies)
            return null
        }
        val unknownField = unknownTopUpFieldOf(reply)
        val transferType = reply.deposit?.transferType
        if (unknownField != null || transferType != PROMPT_TRANSFER) {
            log.warn(
                "fonbnk top-up route closed: field={} transferType={}",
                fieldWord(unknownField),
                statusWord(transferType),
            )
            return FonbnkAnswers.refused(closureOf(unknownField, transferType))
        }
        return topUpQuoteOf(reply, text)?.let { Resource.success(it) }
    }

    override suspend fun order(network: Network, partnerOrderId: String): Resource<TopUpOrder> {
        val fonbnk = on(network) ?: return FonbnkAnswers.notConfigured()
        val answer = fonbnk.read("top_up", ORDER_PATH, listOf("orderId" to partnerOrderId))
        return FonbnkAnswers.resource(answer, "top_up") { text ->
            orderNamed(partnerOrderId, text)?.let { Resource.success(it) }
        }
    }

    override suspend fun orderByReference(network: Network, reference: String): Resource<TopUpOrder?> {
        val fonbnk = on(network) ?: return FonbnkAnswers.notConfigured()
        val answer = fonbnk.read("top_up_by_reference", ORDER_PATH, listOf("orderParams" to reference))
        val found =
            FonbnkAnswers.resource(answer, "top_up_by_reference") { text ->
                orderIn(text)?.takeIf { it.reference == reference }?.let { Resource.success(it) }
            }
        val refusal = ((found as? Resource.Error)?.error as? IntegrationError.PartnerRefused)?.reason
        return if (refusal == PartnerRefusal.NO_SUCH_ORDER) Resource.success(null) else found
    }

    // ---- Never sent twice ------------------------------------------------------------------------------------------

    override suspend fun create(network: Network, order: NewTopUpOrder): PartnerReply<TopUpOrder> {
        val fonbnk = on(network) ?: return PartnerReply.NotSent
        val legs = TopUpRail.legs(order.ask)
        if (legs == null || !Rail.serves(order.ask.route)) return PartnerReply.NotSent
        if (!Rail.reaches(order.payer)) {
            log.warn("fonbnk top-up not sent: the payer isn't a mobile number of the route's country")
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
                fieldsToCreateOrder =
                    OrderFields(
                        phoneNumber = order.payer.e164.removePrefix("+"),
                        blockchainWalletAddress = order.customer.walletAddress,
                        carrierCode = Rail.MPESA.takeIf { TopUpNeed.CARRIER in order.quote.needs },
                    ),
                orderParams = order.reference,
            )
        val answer = fonbnk.order("create_top_up", ORDER_PATH, encode(CreateOrderBody.serializer(), body))
        return FonbnkAnswers.reply(answer, "create_top_up") { text -> createdIn(text, order.reference) }
    }

    /** Without a word on whether the quote was used the answer can't be trusted, so it isn't read. */
    private fun createdIn(text: String, reference: String): TopUpOrder? {
        val reply = readOrNull(CreateTopUpReply.serializer(), text)
        val order = reply?.order ?: return null
        val isQuoteHonoured = reply.quoteUsed ?: return null
        return read(order, isQuoteHonoured)?.takeIf { it.reference == null || it.reference == reference }
    }

    override suspend fun prompt(network: Network, partnerOrderId: String): PartnerReply<TopUpOrder> =
        send(network, partnerOrderId, "prompt_top_up", "$ORDER_PATH/intermediate-action") {
            encode(PromptBody.serializer(), PromptBody(partnerOrderId))
        }

    override suspend fun confirm(network: Network, partnerOrderId: String): PartnerReply<TopUpOrder> =
        send(network, partnerOrderId, "confirm_top_up", "$ORDER_PATH/confirm") {
            encode(ConfirmTopUpBody.serializer(), ConfirmTopUpBody(partnerOrderId, NoFields()))
        }

    override suspend fun cancel(network: Network, partnerOrderId: String): PartnerReply<TopUpOrder> =
        send(network, partnerOrderId, "cancel_top_up", "$ORDER_PATH/cancel") {
            encode(CancelOrderBody.serializer(), CancelOrderBody(partnerOrderId))
        }

    private suspend fun send(
        network: Network,
        partnerOrderId: String,
        operation: String,
        path: String,
        body: () -> String,
    ): PartnerReply<TopUpOrder> {
        val fonbnk = on(network) ?: return PartnerReply.NotSent
        return FonbnkAnswers.reply(fonbnk.order(operation, path, body()), operation) { text ->
            orderNamed(partnerOrderId, text)
        }
    }

    // ---- Answers ---------------------------------------------------------------------------------------------------

    private fun orderNamed(partnerOrderId: String, text: String): TopUpOrder? =
        orderIn(text)?.takeIf { it.partnerOrderId == partnerOrderId }

    private fun orderIn(text: String): TopUpOrder? = topUpReplyOf(text)?.let { read(it, isQuoteHonoured = null) }

    private fun read(reply: TopUpOrderReply, isQuoteHonoured: Boolean?): TopUpOrder? {
        val order = topUpOf(reply, isQuoteHonoured) ?: return null
        if (order.isOtherMoney) log.warn("fonbnk top-up is in other money than ours: order={}", idWord(reply.id))
        if (order.status == PartnerOrderStatus.UNRECOGNISED) {
            log.warn("fonbnk status not recognised: order={} status={}", idWord(reply.id), statusWord(reply.status))
        }
        return order
    }

    private fun <T> closed(): Resource<T> = FonbnkAnswers.refused(PartnerRefusal.ROUTE_UNAVAILABLE)
}
