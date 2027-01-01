package com.circaso.integrations.impl.fonbnk

import com.circaso.integrations.api.MobileOperator
import com.circaso.integrations.api.PartnerCoinFee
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
import com.circaso.shared.PhoneNumber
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

    /** A Kenyan mobile number: `+254` and nine digits that start with 7 or 1. */
    private val KENYAN_MOBILE = Regex("\\+254[17][0-9]{8}")

    /** Whether [route] is this one. Its coin's contract is for the caller to check against ours. */
    fun serves(route: PayoutRoute): Boolean = route == route(route.tokenAddress)

    /** Whether [phone] can be paid on this route. A typo that is another country's number is caught before it is paid. */
    fun reaches(phone: PhoneNumber): Boolean = phone.e164.matches(KENYAN_MOBILE)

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
 * A USDC figure, or null when it doesn't fit six decimals exactly: a rounded one would be a wrong deposit. Only a
 * figure that is never paid, a limit or a fee line, gives a [rounding].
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

internal fun <T> encode(serializer: KSerializer<T>, body: T): String = fonbnkJson.encodeToString(serializer, body)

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

internal fun isKenyan(currency: CurrencyReply): Boolean =
    currency.currencyType == Rail.FIAT && currency.currencyCode == Rail.SHILLINGS &&
        (currency.currencyDetails?.countryIsoCode ?: Rail.KENYA) == Rail.KENYA

/** The codes of the operators shillings can go to: carriers written as plain codes, or as objects that hold one. */
internal fun carriersOf(text: String): Set<String> {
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
internal fun stepOf(leg: LegLimits): BigDecimal? {
    val step = leg.step?.takeIf { it.signum() != 0 }
    return if (leg.supportsDecimals) step else step ?: BigDecimal.ONE
}

// ---- Quotes --------------------------------------------------------------------------------------------------------

/** The name of the first field Fonbnk requires that we have nothing to put in, or null when we can fill them all. */
internal fun unknownFieldOf(reply: QuoteReply): String? =
    askedFields(reply).firstOrNull { it.required && it.fieldName !in KNOWN_FIELDS }?.fieldName

/** A quote's fee lines, each side's in its own money. [isComplete] is false when one was there and couldn't be read. */
internal class FeeLines(val coin: List<PartnerCoinFee>, val shillings: List<PartnerFee>, val isComplete: Boolean)

/**
 * The fees as Fonbnk lists them. They are inside the quote's amounts already and are only shown, so they round up and
 * nothing is added or converted. A person is shown all of them or no price: see [FeeLines.isComplete].
 */
internal fun feesOf(text: String): FeeLines {
    val paid =
        readOrNull(DepositFees.serializer(), text)?.let {
            it.deposit
                ?.cashout
                ?.chargedFees
                .orEmpty()
        }
    val received =
        readOrNull(PayoutFees.serializer(), text)?.let {
            it.payout
                ?.cashout
                ?.chargedFees
                .orEmpty()
        }
    val coin =
        paid.orEmpty().mapNotNull { fee ->
            amountOf(fee)?.let { usdcOrNull(it, RoundingMode.UP) }?.let { PartnerCoinFee(fee.id, it) }
        }
    val shillings =
        received.orEmpty().mapNotNull { fee ->
            amountOf(fee)?.let { shillingsOrNull(it, RoundingMode.UP) }?.let { PartnerFee(fee.id, it) }
        }
    return FeeLines(coin, shillings, isComplete = coin.size == paid?.size && shillings.size == received?.size)
}

/** Null for a fee without a name or a figure, and for one below zero. */
internal fun amountOf(fee: ChargedFee): BigDecimal? =
    fee.amount?.let(::exactDecimalOrNull)?.takeIf { it.signum() >= 0 && fee.id.isNotBlank() }

internal fun quoteOf(reply: QuoteReply, fees: FeeLines): PartnerQuote? {
    val pay = payOf(reply.deposit?.cashout) ?: return null
    val receive = receiveOf(reply.payout?.cashout) ?: return null
    val needs = askedFields(reply).mapNotNull { KNOWN_FIELDS[it.fieldName] }.toSet()
    // A payout to a phone that asks for no phone is an answer we have misread.
    if (reply.quoteId.isBlank() || PartnerNeed.PAYEE_PHONE !in needs) return null
    return PartnerQuote(
        partnerQuoteId = reply.quoteId,
        expiresAt = instantOrNull(reply.quoteExpiresAt) ?: return null,
        pay = pay,
        receive = receive,
        fees = fees.shillings,
        needs = needs,
        coinFees = fees.coin,
    )
}

private fun askedFields(reply: QuoteReply): List<AskedField> =
    reply.deposit?.fieldsToCreateOrder.orEmpty() + reply.payout?.fieldsToCreateOrder.orEmpty()

private val KNOWN_FIELDS =
    mapOf(
        "phoneNumber" to PartnerNeed.PAYEE_PHONE,
        "blockchainWalletAddress" to PartnerNeed.REFUND_ADDRESS,
    )

private fun payOf(cashout: Cashout?): Money? =
    cashout?.amountBeforeFees?.takeIf { it.signum() > 0 }?.let { usdcOrNull(it) }

private fun receiveOf(cashout: Cashout?): FiatAmount? =
    cashout?.amountAfterFees?.takeIf { it.signum() > 0 }?.let { shillingsOrNull(it) }

// ---- Which money ---------------------------------------------------------------------------------------------------

/** What an answer says its figures are in, set beside what they must be in. */
internal enum class CurrencyCheck {
    MATCHES,

    /** It names other money than ours: none of its figures mean what we would take them for. */
    DIFFERS,

    /** It names none that we could compare. */
    UNNAMED,
}

/** [tokenAddress] is the coin's contract, or null where the caller has none to compare with (an order read later). */
internal fun checkCurrencies(reply: QuoteReply, tokenAddress: String): CurrencyCheck =
    checkCurrencies(
        deposit = checkCoin(reply.deposit?.currencyCode, reply.deposit?.currencyDetails, tokenAddress),
        payout = checkCodes(Rail.SHILLINGS, reply.payout?.currencyCode, reply.payout?.currencyDetails),
    )

internal fun checkCurrencies(order: OrderReply, tokenAddress: String?): CurrencyCheck =
    checkCurrencies(
        deposit = checkCoin(order.deposit?.currencyCode, order.deposit?.currencyDetails, tokenAddress),
        payout = checkCodes(Rail.SHILLINGS, order.payout?.currencyCode, order.payout?.currencyDetails),
    )

/** The coin is what must be named; the shillings only mustn't be something else. */
private fun checkCurrencies(deposit: CurrencyCheck, payout: CurrencyCheck): CurrencyCheck =
    if (payout == CurrencyCheck.DIFFERS) payout else deposit

internal fun checkCoin(
    code: String?,
    details: CurrencyDetails?,
    tokenAddress: String?,
): CurrencyCheck {
    val codes = checkCodes(Rail.USDC, code, details)
    val contract = details?.contractAddress?.trim()?.takeIf { it.isNotEmpty() }
    if (contract == null || tokenAddress == null || codes == CurrencyCheck.DIFFERS) return codes
    return if (contract.equals(tokenAddress, ignoreCase = true)) CurrencyCheck.MATCHES else CurrencyCheck.DIFFERS
}

internal fun checkCodes(
    ours: String,
    code: String?,
    details: CurrencyDetails?,
): CurrencyCheck {
    val named = listOfNotNull(code, details?.currencyCode).filter { it.isNotBlank() }
    return when {
        named.isEmpty() -> CurrencyCheck.UNNAMED
        named.all { it == ours } -> CurrencyCheck.MATCHES
        else -> CurrencyCheck.DIFFERS
    }
}

// ---- Orders --------------------------------------------------------------------------------------------------------

/** An order as every call but the create answers it, on its own or inside `order`: the docs show the first only. */
internal fun orderReplyOf(text: String): OrderReply? =
    readOrNull(OrderEnvelope.serializer(), text)?.order ?: readOrNull(OrderReply.serializer(), text)

/**
 * UNKNOWN until a live read: whether an order that ended (a refund, say) still carries the amounts it was made with. If
 * Fonbnk zeroes or drops them, that order can't be read here, and is `Unavailable` rather than an order of nothing.
 */
internal fun orderOf(
    order: OrderReply,
    isQuoteHonoured: Boolean?,
    receipt: String?,
): PartnerOrder? {
    if (order.id.isBlank() || order.status.isBlank()) return null
    val instructions = order.deposit?.transferInstructions?.takeIf { it.type == MANUAL_TRANSFER }
    val address = instructions?.detail("recipientWalletAddress")?.takeIf { it.matches(EVM_ADDRESS) }
    // An address without an exact amount beside it is an invitation to send the wrong one.
    val depositAmount =
        address?.let {
            instructions.detail("amountToSend")?.let(::exactDecimalOrNull)?.let { usdcOrNull(it) } ?: return null
        }
    return PartnerOrder(
        partnerOrderId = order.id,
        reference = order.merchantOrderParams?.takeIf { it.isNotBlank() },
        status = statusOf(order.status),
        rawStatus = order.status.take(MAX_STATUS),
        isQuoteHonoured = isQuoteHonoured,
        pay = payOf(order.deposit?.cashout) ?: return null,
        receive = receiveOf(order.payout?.cashout) ?: return null,
        depositAddress = address,
        depositAmount = depositAmount,
        expiresAt = instantOrNull(order.expiresAt),
        updatedAt = instantOrNull(order.updatedAt) ?: return null,
        depositTxHash = hashOf(order.deposit),
        payoutReference = receipt,
        refundTxHash = hashOf(order.refund),
    )
}

/** The same order, which nobody can pay into. */
internal fun PartnerOrder.withoutAddress() =
    PartnerOrder(
        partnerOrderId = partnerOrderId,
        reference = reference,
        status = status,
        rawStatus = rawStatus,
        isQuoteHonoured = isQuoteHonoured,
        pay = pay,
        receive = receive,
        depositAddress = null,
        depositAmount = depositAmount,
        expiresAt = expiresAt,
        updatedAt = updatedAt,
        depositTxHash = depositTxHash,
        payoutReference = payoutReference,
        refundTxHash = refundTxHash,
    )

private fun TransferInstructions.detail(id: String): String? =
    transferDetails
        .firstOrNull { it.id == id }
        ?.value
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

internal fun hashOf(leg: OrderLeg?): String? =
    leg
        ?.transaction
        ?.meta
        ?.transactionHash
        ?.takeIf { it.isNotBlank() }

/**
 * The payout's M-Pesa code, when that is what `paymentChannelAdditionalInfo` holds. The docs don't say what is in it,
 * so anything that isn't plainly a code (a phone number, a sentence, an object) is left out.
 */
internal fun receiptOf(text: String): String? {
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
internal const val ORDER_PATH = "/api/v2/order"
internal const val MAX_STATUS = 64
internal val EVM_ADDRESS = Regex("0x[0-9a-fA-F]{40}")
private val MPESA_CODE = Regex("[A-Z0-9]{10}")

/** Why a price can't be used. A code we'd have to ask the person for is named, since Fonbnk can turn it off for us. */
internal fun closureOf(unknownField: String?, transferType: String?): PartnerRefusal =
    if (listOfNotNull(unknownField, transferType).any(::isOneTimeCode)) {
        PartnerRefusal.ONE_TIME_CODE
    } else {
        PartnerRefusal.ROUTE_UNAVAILABLE
    }

/** `otpCode` asked as a field, or `otp_stk_push` as the way to pay. */
internal fun isOneTimeCode(word: String): Boolean = word.startsWith("otp", ignoreCase = true)
