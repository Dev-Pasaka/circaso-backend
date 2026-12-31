package com.circaso.integrations.impl.fonbnk

import com.circaso.integrations.api.MobileOperator
import com.circaso.integrations.api.PartnerFee
import com.circaso.integrations.api.PartnerLimits
import com.circaso.integrations.api.PartnerNeed
import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerQuote
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PayoutAmount
import com.circaso.integrations.api.PayoutAsk
import com.circaso.integrations.api.PayoutKind
import com.circaso.integrations.api.PayoutRoute
import com.circaso.shared.Asset
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.OffsetDateTime

// Between Fonbnk's words and ours. A function that answers null couldn't read what Fonbnk sent, and nothing is ever
// guessed in its place: money rests on these figures.

/** The one route we use, in Fonbnk's own words: USDC on Base in, M-Pesa in Kenya out. */
internal object Rail {
    const val CRYPTO = "crypto"
    const val FIAT = "fiat"
    const val USDC = "BASE_USDC"
    const val MOBILE_MONEY = "mobile_money"
    const val SHILLINGS = "KES"
    const val KENYA = "KE"
    const val MPESA = "ke_safaricom"
    const val BLOCKCHAIN = "BASE"

    /** Whether [route] is this one. Its coin's contract is for the caller to check against ours. */
    fun serves(route: PayoutRoute): Boolean = route == route(route.tokenAddress)

    fun route(tokenAddress: String): PayoutRoute =
        PayoutRoute(
            blockchain = BLOCKCHAIN,
            asset = Asset.USDC,
            tokenAddress = tokenAddress,
            kind = PayoutKind.MOBILE_MONEY,
            countryIso = KENYA,
            currency = SHILLINGS,
            operator = MobileOperator.SAFARICOM,
            carrier = MPESA,
        )

    /** Both sides for [ask], the amount on the side the person typed; null for an amount this route can't carry. */
    fun legs(ask: PayoutAsk): QuoteBody? {
        val paid = (ask.amount as? PayoutAmount.Pay)?.amount
        val received = (ask.amount as? PayoutAmount.Receive)?.amount
        if (paid != null && (paid.asset != Asset.USDC || paid.amountMinor.signum() <= 0)) return null
        if (received != null && (received.currency != SHILLINGS || received.amountMinor <= 0)) return null
        return QuoteBody(
            deposit = LegBody(CRYPTO, CRYPTO, USDC, amount = paid?.whole),
            payout =
                LegBody(
                    paymentChannel = MOBILE_MONEY,
                    currencyType = FIAT,
                    currencyCode = SHILLINGS,
                    countryIsoCode = KENYA,
                    carrierCode = MPESA,
                    amount = received?.let { BigDecimal.valueOf(it.amountMinor, FiatAmount.MINOR_DIGITS) },
                ),
        )
    }

    val limitsQuery: List<Pair<String, String>> =
        listOf(
            "depositPaymentChannel" to CRYPTO,
            "depositCurrencyType" to CRYPTO,
            "depositCurrencyCode" to USDC,
            "payoutPaymentChannel" to MOBILE_MONEY,
            "payoutCurrencyType" to FIAT,
            "payoutCurrencyCode" to SHILLINGS,
            "payoutCarrierCode" to MPESA,
            "payoutCountryIsoCode" to KENYA,
        )
}

/**
 * A USDC figure, or null when it doesn't fit six decimals exactly: a rounded one would be a wrong deposit. Only a limit,
 * which is never paid, gives a [rounding].
 */
internal fun usdcOrNull(value: BigDecimal, rounding: RoundingMode = RoundingMode.UNNECESSARY): Money? =
    runCatching { Money(value.setScale(Asset.USDC.decimals, rounding).unscaledValue(), Asset.USDC) }.getOrNull()

/** Shillings to the cent. What a person receives is rounded [RoundingMode.DOWN], so it is never promised too high. */
internal fun shillingsOrNull(value: BigDecimal, rounding: RoundingMode = RoundingMode.DOWN): FiatAmount? =
    runCatching {
        FiatAmount(value.setScale(FiatAmount.MINOR_DIGITS, rounding).unscaledValue().longValueExact(), Rail.SHILLINGS)
    }.getOrNull()

/** Fonbnk's times are ISO 8601 with an offset. */
internal fun instantOrNull(text: String?): Instant? =
    text?.let { runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull() }

internal fun <T> readOrNull(serializer: KSerializer<T>, text: String): T? =
    runCatching { fonbnkJson.decodeFromString(serializer, text) }.getOrNull()

// ---- Statuses and refusals -----------------------------------------------------------------------------------------

internal fun statusOf(word: String): PartnerOrderStatus =
    when (word) {
        "deposit_awaiting" -> PartnerOrderStatus.AWAITING_DEPOSIT
        "deposit_validating" -> PartnerOrderStatus.CHECKING_DEPOSIT
        "deposit_successful", "payout_pending" -> PartnerOrderStatus.PAYING_OUT
        "payout_failed" -> PartnerOrderStatus.PAYOUT_DELAYED
        "payout_successful" -> PartnerOrderStatus.COMPLETED
        "refund_initiated", "refund_pending", "refund_failed" -> PartnerOrderStatus.REFUNDING
        "refund_successful" -> PartnerOrderStatus.REFUNDED
        "deposit_expired" -> PartnerOrderStatus.EXPIRED
        "deposit_canceled" -> PartnerOrderStatus.CANCELLED
        "deposit_invalid" -> PartnerOrderStatus.DEPOSIT_INVALID
        else -> PartnerOrderStatus.UNRECOGNISED
    }

/** Why Fonbnk said no, by its code and never by its message. */
internal fun refusalOf(errorCode: String?): PartnerRefusal =
    when (errorCode) {
        "AMOUNT_BELOW_MINIMUM" -> {
            PartnerRefusal.BELOW_MINIMUM
        }

        "AMOUNT_ABOVE_MAXIMUM" -> {
            PartnerRefusal.ABOVE_MAXIMUM
        }

        "AMOUNT_STEP_INVALID" -> {
            PartnerRefusal.AMOUNT_STEP
        }

        "AMOUNT_NOT_COVERED", "ROUTE_NOT_AVAILABLE", "PAYMENT_CHANNEL_NOT_SUPPORTED", "CARRIER_NOT_SUPPORTED" -> {
            PartnerRefusal.ROUTE_UNAVAILABLE
        }

        "QUOTE_REQUIRED" -> {
            PartnerRefusal.ROUTE_CLOSED_TO_US
        }

        "ORDER_NOT_AVAILABLE" -> {
            PartnerRefusal.NO_SUCH_ORDER
        }

        else -> {
            PartnerRefusal.OTHER
        }
    }

// ---- Routes --------------------------------------------------------------------------------------------------------

/** The route as the currencies list has it, or the first thing that closes it (a word for the log). */
internal sealed interface RouteCheck {
    data class Open(val route: PayoutRoute) : RouteCheck

    data class Closed(val reason: String) : RouteCheck
}

/** Null when the list itself can't be read. */
internal fun routeOf(text: String): RouteCheck? {
    val currencies = readOrNull(ListSerializer(CurrencyReply.serializer()), text) ?: return null
    val coin = currencies.firstOrNull { it.currencyType == Rail.CRYPTO && it.currencyCode == Rail.USDC }
    if (coin?.paymentChannels.orEmpty().none { it.type == Rail.CRYPTO && it.isDepositAllowed }) {
        return RouteCheck.Closed("usdc_deposit")
    }
    val contract = coin?.currencyDetails?.contractAddress?.trim()
    if (contract.isNullOrEmpty()) return RouteCheck.Closed("usdc_contract")
    val hasPayout =
        currencies.any { currency ->
            isKenyan(currency) && currency.paymentChannels.any { it.type == Rail.MOBILE_MONEY && it.isPayoutAllowed }
        }
    if (!hasPayout) return RouteCheck.Closed("mobile_money_payout")
    if (Rail.MPESA !in carriersOf(text)) return RouteCheck.Closed("carrier")
    return RouteCheck.Open(Rail.route(contract))
}

private fun isKenyan(currency: CurrencyReply): Boolean =
    currency.currencyType == Rail.FIAT && currency.currencyCode == Rail.SHILLINGS &&
        (currency.currencyDetails?.countryIsoCode ?: Rail.KENYA) == Rail.KENYA

/** The codes of the operators shillings can go to: carriers written as plain codes, or as objects that hold one. */
private fun carriersOf(text: String): Set<String> {
    val plain = carriersOf(text, String.serializer())
    if (plain != null) return plain.toSet()
    val objects = carriersOf(text, CarrierReply.serializer()).orEmpty()
    return objects.flatMap { listOfNotNull(it.code, it.carrierCode, it.id) }.toSet()
}

private fun <C> carriersOf(text: String, carrier: KSerializer<C>): List<C>? =
    readOrNull(ListSerializer(CurrencyCarriers.serializer(carrier)), text)
        ?.filter { it.currencyType == Rail.FIAT && it.currencyCode == Rail.SHILLINGS }
        ?.flatMap { it.paymentChannels }
        ?.filter { it.type == Rail.MOBILE_MONEY }
        ?.flatMap { it.carriers.orEmpty() }

// ---- Limits --------------------------------------------------------------------------------------------------------

/**
 * The limits of a supported route. The bounds of both sides are rounded inwards, so an amount inside ours is inside
 * Fonbnk's too. That can leave a minimum above its maximum: see [isCrossed].
 */
internal fun limitsOf(reply: LimitsReply): PartnerLimits? {
    val pay = reply.deposit ?: return null
    val receive = reply.payout ?: return null
    val limits =
        PartnerLimits(
            payMin = pay.min?.let { usdcOrNull(it, RoundingMode.UP) } ?: return null,
            payMax = pay.max?.let { usdcOrNull(it, RoundingMode.DOWN) } ?: return null,
            receiveMin = receive.min?.let { shillingsOrNull(it, RoundingMode.UP) } ?: return null,
            receiveMax = receive.max?.let { shillingsOrNull(it) } ?: return null,
            receiveStep =
                when (val step = stepOf(receive)) {
                    null -> null
                    else -> shillingsOrNull(step, RoundingMode.UNNECESSARY) ?: return null
                },
        )
    val isPayRange = pay.min.signum() >= 0 && pay.max.signum() > 0
    val isReceiveRange = receive.min.signum() >= 0 && receive.max.signum() > 0
    return limits.takeIf { isPayRange && isReceiveRange }
}

/** Whether no amount at all fits on one of the sides, so there is nothing to offer. */
internal fun isCrossed(limits: PartnerLimits): Boolean =
    limits.payMin > limits.payMax || limits.payMax.isZero ||
        limits.receiveMin.amountMinor > limits.receiveMax.amountMinor || limits.receiveMax.amountMinor == 0L

/** What received amounts must be a multiple of: Fonbnk's step, or whole shillings where it takes no decimals. */
private fun stepOf(leg: LegLimits): BigDecimal? {
    val step = leg.step?.takeIf { it.signum() != 0 }
    return if (leg.supportsDecimals) step else step ?: BigDecimal.ONE
}

// ---- Quotes --------------------------------------------------------------------------------------------------------

/** The name of the first field Fonbnk requires that we have nothing to put in, or null when we can fill them all. */
internal fun unknownFieldOf(reply: QuoteReply): String? =
    askedFields(reply).firstOrNull { it.required && it.fieldName !in KNOWN_FIELDS }?.fieldName

/**
 * A quote's fee lines are those on the shilling side. One taken on the USDC side is inside [PartnerQuote.pay] but has
 * no line of its own: [PartnerFee] is an amount of ordinary money, and turning USDC into shillings here would be a
 * rate of our own making.
 */
internal fun quoteOf(reply: QuoteReply): PartnerQuote? {
    val pay = payOf(reply.deposit?.currencyCode, reply.deposit?.cashout) ?: return null
    val receive = receiveOf(reply.payout?.currencyCode, reply.payout?.cashout) ?: return null
    val needs = askedFields(reply).mapNotNull { KNOWN_FIELDS[it.fieldName] }.toSet()
    // A payout to a phone that asks for no phone is an answer we have misread.
    if (reply.quoteId.isBlank() || PartnerNeed.PAYEE_PHONE !in needs) return null
    return PartnerQuote(
        partnerQuoteId = reply.quoteId,
        expiresAt = instantOrNull(reply.quoteExpiresAt) ?: return null,
        pay = pay,
        receive = receive,
        fees =
            reply.payout?.cashout?.chargedFees.orEmpty().map { fee ->
                PartnerFee(fee.id, fee.amount?.let { shillingsOrNull(it, RoundingMode.UP) } ?: return null)
            },
        needs = needs,
    )
}

private fun askedFields(reply: QuoteReply): List<AskedField> =
    reply.deposit?.fieldsToCreateOrder.orEmpty() + reply.payout?.fieldsToCreateOrder.orEmpty()

private val KNOWN_FIELDS =
    mapOf(
        "phoneNumber" to PartnerNeed.PAYEE_PHONE,
        "blockchainWalletAddress" to PartnerNeed.REFUND_ADDRESS,
    )

private fun payOf(currencyCode: String?, cashout: Cashout?): Money? {
    if (currencyCode != null && currencyCode != Rail.USDC) return null
    return cashout?.amountBeforeFees?.takeIf { it.signum() > 0 }?.let(::usdcOrNull)
}

private fun receiveOf(currencyCode: String?, cashout: Cashout?): FiatAmount? {
    if (currencyCode != null && currencyCode != Rail.SHILLINGS) return null
    return cashout?.amountAfterFees?.takeIf { it.signum() > 0 }?.let { shillingsOrNull(it) }
}

// ---- Orders --------------------------------------------------------------------------------------------------------

/** What a create answers. Without a word on whether the quote was used it can't be trusted, so it isn't read. */
internal fun createdOrderOf(text: String): PartnerOrder? {
    val reply = readOrNull(CreateOrderReply.serializer(), text) ?: return null
    return orderOf(reply.order ?: return null, isQuoteHonoured = reply.quoteUsed ?: return null, receiptOf(text))
}

/** An order as every other call answers it, on its own or inside `order`: the docs show the first only. */
internal fun orderOf(text: String): PartnerOrder? {
    val order =
        readOrNull(OrderEnvelope.serializer(), text)?.order
            ?: readOrNull(OrderReply.serializer(), text)
            ?: return null
    return orderOf(order, isQuoteHonoured = null, receiptOf(text))
}

private fun orderOf(
    order: OrderReply,
    isQuoteHonoured: Boolean?,
    receipt: String?,
): PartnerOrder? {
    if (order.id.isBlank() || order.status.isBlank()) return null
    val instructions = order.deposit?.transferInstructions?.takeIf { it.type == MANUAL_TRANSFER }
    val address = instructions?.detail("recipientWalletAddress")
    // An address without an exact amount beside it is an invitation to send the wrong one.
    val depositAmount =
        address?.let {
            instructions.detail("amountToSend")?.let(::exactDecimalOrNull)?.let(::usdcOrNull) ?: return null
        }
    return PartnerOrder(
        partnerOrderId = order.id,
        reference = order.merchantOrderParams?.takeIf { it.isNotBlank() },
        status = statusOf(order.status),
        rawStatus = order.status.take(MAX_STATUS),
        isQuoteHonoured = isQuoteHonoured,
        pay = payOf(order.deposit?.currencyCode, order.deposit?.cashout) ?: return null,
        receive = receiveOf(order.payout?.currencyCode, order.payout?.cashout) ?: return null,
        depositAddress = address,
        depositAmount = depositAmount,
        expiresAt = instantOrNull(order.expiresAt),
        updatedAt = instantOrNull(order.updatedAt) ?: return null,
        depositTxHash = hashOf(order.deposit),
        payoutReference = receipt,
        refundTxHash = hashOf(order.refund),
    )
}

private fun TransferInstructions.detail(id: String): String? =
    transferDetails
        .firstOrNull { it.id == id }
        ?.value
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

private fun hashOf(leg: OrderLeg?): String? =
    leg
        ?.transaction
        ?.meta
        ?.transactionHash
        ?.takeIf { it.isNotBlank() }

/**
 * The payout's M-Pesa code, when that is what `paymentChannelAdditionalInfo` holds. The docs don't say what is in it,
 * so anything that isn't plainly a code (a phone number, a sentence, an object) is left out.
 */
private fun receiptOf(text: String): String? {
    val payout =
        readOrNull(ReceiptEnvelope.serializer(), text)?.order?.payout
            ?: readOrNull(ReceiptOrder.serializer(), text)?.payout
    val info =
        payout
            ?.transaction
            ?.meta
            ?.paymentChannelAdditionalInfo
            ?.trim()
    return info?.takeIf { it.matches(MPESA_CODE) && it.any(Char::isLetter) }
}

/** The deposit a person makes by sending USDC to an address: the only kind we can do. */
internal const val MANUAL_TRANSFER = "manual"
private const val MAX_STATUS = 64
private val MPESA_CODE = Regex("[A-Z0-9]{10}")
