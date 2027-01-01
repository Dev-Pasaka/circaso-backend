package com.circaso.integrations.impl.fonbnk

import com.circaso.integrations.api.OneTimeCode
import com.circaso.integrations.api.PartnerCoinFee
import com.circaso.integrations.api.PartnerFee
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PayoutRoute
import com.circaso.integrations.api.TopUpAmount
import com.circaso.integrations.api.TopUpAsk
import com.circaso.integrations.api.TopUpLimits
import com.circaso.integrations.api.TopUpNeed
import com.circaso.integrations.api.TopUpOrder
import com.circaso.integrations.api.TopUpPrompt
import com.circaso.integrations.api.TopUpQuote
import com.circaso.shared.Asset
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import kotlinx.serialization.builtins.ListSerializer
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration

// Between Fonbnk's words and ours for a top-up: shillings in, USDC out. As in FonbnkMapping, nothing is ever guessed.

/** The one route for top-ups: [Rail] the other way round. */
internal object TopUpRail {
    /** Both sides for [ask], the amount on the side the person typed; null for an amount this route can't carry. */
    fun legs(ask: TopUpAsk): QuoteBody? {
        val paid = (ask.amount as? TopUpAmount.Pay)?.amount
        val received = (ask.amount as? TopUpAmount.Receive)?.amount
        if (paid != null && (paid.currency != Rail.SHILLINGS || paid.amountMinor <= 0)) return null
        if (received != null && (received.asset != Asset.USDC || received.amountMinor.signum() <= 0)) return null
        return QuoteBody(
            deposit =
                LegBody(
                    paymentChannel = Rail.MOBILE_MONEY,
                    currencyType = Rail.FIAT,
                    currencyCode = Rail.SHILLINGS,
                    countryIsoCode = Rail.KENYA,
                    carrierCode = Rail.MPESA,
                    amount = paid?.let { BigDecimal.valueOf(it.amountMinor, FiatAmount.MINOR_DIGITS) },
                ),
            payout = LegBody(Rail.CRYPTO, Rail.CRYPTO, Rail.USDC, amount = received?.whole),
        )
    }

    val limitsQuery: List<Pair<String, String>> =
        listOf(
            "depositPaymentChannel" to Rail.MOBILE_MONEY,
            "depositCurrencyType" to Rail.FIAT,
            "depositCurrencyCode" to Rail.SHILLINGS,
            "depositCarrierCode" to Rail.MPESA,
            "depositCountryIsoCode" to Rail.KENYA,
            "payoutPaymentChannel" to Rail.CRYPTO,
            "payoutCurrencyType" to Rail.CRYPTO,
            "payoutCurrencyCode" to Rail.USDC,
        )
}

/** The top-up route as the currencies list has it. Null when the list itself can't be read. */
internal fun topUpRouteOf(text: String): RouteCheck? {
    val currencies = readOrNull(ListSerializer(CurrencyReply.serializer()), text) ?: return null
    val coin = currencies.firstOrNull { it.currencyType == Rail.CRYPTO && it.currencyCode == Rail.USDC }
    if (coin?.paymentChannels.orEmpty().none { it.type == Rail.CRYPTO && it.isPayoutAllowed }) {
        return RouteCheck.Closed("usdc_payout")
    }
    val contract = coin?.currencyDetails?.contractAddress?.trim()
    if (contract.isNullOrEmpty()) return RouteCheck.Closed("usdc_contract")
    val hasDeposit =
        currencies.any { currency ->
            isKenyan(currency) && currency.paymentChannels.any { it.type == Rail.MOBILE_MONEY && it.isDepositAllowed }
        }
    if (!hasDeposit) return RouteCheck.Closed("mobile_money_deposit")
    if (Rail.MPESA !in carriersOf(text)) return RouteCheck.Closed("carrier")
    return RouteCheck.Open(Rail.route(contract))
}

/** What the list says of a one-time code. It includes offers that are switched off, so it is never decided by. */
internal fun oneTimeCodeOf(text: String): OneTimeCode {
    val ways =
        readOrNull(ListSerializer(CurrencyWays.serializer()), text)
            .orEmpty()
            .filter { it.currencyType == Rail.FIAT && it.currencyCode == Rail.SHILLINGS }
            .flatMap { it.paymentChannels }
            .filter { it.type == Rail.MOBILE_MONEY }
            .flatMap { it.transferTypes.orEmpty() }
    return when {
        ways.isEmpty() -> OneTimeCode.UNKNOWN
        ways.none(::isOneTimeCode) -> OneTimeCode.NOT_LISTED
        PROMPT_TRANSFER in ways -> OneTimeCode.POSSIBLE
        else -> OneTimeCode.REQUIRED
    }
}

/** Why a price can't be used: a code we'd have to ask the person for is named, since Fonbnk can turn it off for us. */
internal fun closureOf(unknownField: String?, transferType: String?): PartnerRefusal =
    if (listOfNotNull(unknownField, transferType).any(::isOneTimeCode)) {
        PartnerRefusal.ONE_TIME_CODE
    } else {
        PartnerRefusal.ROUTE_UNAVAILABLE
    }

private fun isOneTimeCode(word: String): Boolean = word.startsWith("otp", ignoreCase = true)

// ---- Limits --------------------------------------------------------------------------------------------------------

/** The limits of a supported route, rounded inwards as a cash-out's are. */
internal fun topUpLimitsOf(reply: LimitsReply): TopUpLimits? {
    val pay = reply.deposit ?: return null
    val receive = reply.payout ?: return null
    val limits =
        TopUpLimits(
            payMin = pay.min?.let { shillingsOrNull(it, RoundingMode.UP) } ?: return null,
            payMax = pay.max?.let { shillingsOrNull(it) } ?: return null,
            payStep =
                when (val step = stepOf(pay)) {
                    null -> null
                    else -> shillingsOrNull(step, RoundingMode.UNNECESSARY) ?: return null
                },
            receiveMin = receive.min?.let { usdcOrNull(it, RoundingMode.UP) } ?: return null,
            receiveMax = receive.max?.let { usdcOrNull(it, RoundingMode.DOWN) } ?: return null,
        )
    val isPayRange = pay.min.signum() >= 0 && pay.max.signum() > 0
    val isReceiveRange = receive.min.signum() >= 0 && receive.max.signum() > 0
    return limits.takeIf { isPayRange && isReceiveRange }
}

/** Whether no amount at all fits on one of the sides, so there is nothing to offer. */
internal fun isCrossed(limits: TopUpLimits): Boolean =
    limits.receiveMin > limits.receiveMax || limits.receiveMax.isZero ||
        limits.payMin.amountMinor > limits.payMax.amountMinor || limits.payMax.amountMinor == 0L

// ---- Quotes --------------------------------------------------------------------------------------------------------

private val TOP_UP_FIELDS =
    mapOf(
        "phoneNumber" to TopUpNeed.PAYER_PHONE,
        "carrierCode" to TopUpNeed.CARRIER,
        "blockchainWalletAddress" to TopUpNeed.WALLET_ADDRESS,
    )

private fun fieldsOf(reply: QuoteReply): List<AskedField> =
    reply.deposit?.fieldsToCreateOrder.orEmpty() + reply.payout?.fieldsToCreateOrder.orEmpty()

/** The name of the first field Fonbnk requires of a top-up that we have nothing to put in. */
internal fun unknownTopUpFieldOf(reply: QuoteReply): String? =
    fieldsOf(reply).firstOrNull { it.required && it.fieldName !in TOP_UP_FIELDS }?.fieldName

internal fun checkTopUpCurrencies(reply: QuoteReply, tokenAddress: String): CurrencyCheck =
    bothOf(
        coin = checkCoin(reply.payout?.currencyCode, reply.payout?.currencyDetails, tokenAddress),
        shillings = checkCodes(Rail.SHILLINGS, reply.deposit?.currencyCode, reply.deposit?.currencyDetails),
    )

/** The coin is what must be named; the shillings only mustn't be something else. */
private fun bothOf(coin: CurrencyCheck, shillings: CurrencyCheck): CurrencyCheck =
    if (shillings == CurrencyCheck.DIFFERS) shillings else coin

/** Null when a figure is missing or a fee can't be read: a person is shown all of a price or none of it. */
internal fun topUpQuoteOf(reply: QuoteReply, text: String): TopUpQuote? {
    val inFiat =
        readOrNull(DepositFees.serializer(), text)
            ?.deposit
            ?.cashout
            ?.chargedFees
            .orEmpty()
    val inCoin =
        readOrNull(PayoutFees.serializer(), text)
            ?.payout
            ?.cashout
            ?.chargedFees
            .orEmpty()
    val usd = readOrNull(TopUpUsd.serializer(), text)
    val needs = fieldsOf(reply).mapNotNull { TOP_UP_FIELDS[it.fieldName] }.toSet()
    // A top-up that asks for no phone or no wallet is an answer we have misread.
    if (reply.quoteId.isBlank() || TopUpNeed.PAYER_PHONE !in needs || TopUpNeed.WALLET_ADDRESS !in needs) return null
    return TopUpQuote(
        partnerQuoteId = reply.quoteId,
        expiresAt = instantOrNull(reply.quoteExpiresAt) ?: return null,
        pay = paidOf(reply.deposit?.cashout) ?: return null,
        receive = sentOf(reply.payout?.cashout) ?: return null,
        fees = inFiat.map { feeOf(it) ?: return null },
        coinFees = inCoin.map { coinFeeOf(it) ?: return null },
        needs = needs,
        depositUsd = usd?.deposit?.cashout?.amountBeforeFeesUsd,
        payoutUsd = usd?.payout?.cashout?.amountAfterFeesUsd,
    )
}

private fun feeOf(fee: ChargedFee): PartnerFee? =
    amountOf(fee)?.let { shillingsOrNull(it, RoundingMode.UP) }?.let { PartnerFee(fee.id, it) }

private fun coinFeeOf(fee: ChargedFee): PartnerCoinFee? =
    amountOf(fee)?.let { usdcOrNull(it, RoundingMode.UP) }?.let { PartnerCoinFee(fee.id, it) }

/** What leaves the person: exact, or not read. Rounding it either way would be another amount than the prompt's. */
private fun paidOf(cashout: Cashout?): FiatAmount? =
    cashout?.amountBeforeFees?.takeIf { it.signum() > 0 }?.let { shillingsOrNull(it, RoundingMode.UNNECESSARY) }

private fun sentOf(cashout: Cashout?): Money? =
    cashout?.amountAfterFees?.takeIf { it.signum() > 0 }?.let { usdcOrNull(it, RoundingMode.DOWN) }

// ---- Orders --------------------------------------------------------------------------------------------------------

/** A top-up as every call but the create answers it, on its own or inside `order`. */
internal fun topUpReplyOf(text: String): TopUpOrderReply? =
    readOrNull(TopUpOrderEnvelope.serializer(), text)?.order ?: readOrNull(TopUpOrderReply.serializer(), text)

/** Everything Fonbnk says of the order. Only an order without an id, a status or a time can't be read at all. */
internal fun topUpOf(reply: TopUpOrderReply, isQuoteHonoured: Boolean?): TopUpOrder? {
    if (reply.id.isBlank() || reply.status.isBlank()) return null
    val currencies =
        bothOf(
            coin = checkCodes(Rail.USDC, reply.payout?.currencyCode, reply.payout?.currencyDetails),
            shillings = checkCodes(Rail.SHILLINGS, reply.deposit?.currencyCode, reply.deposit?.currencyDetails),
        )
    val isOtherMoney = currencies == CurrencyCheck.DIFFERS
    val instructions = reply.deposit?.transferInstructions
    return TopUpOrder(
        partnerOrderId = reply.id,
        reference = reply.merchantOrderParams?.takeIf { it.isNotBlank() },
        status = statusOf(reply.status),
        rawStatus = reply.status.take(MAX_STATUS),
        isQuoteHonoured = isQuoteHonoured,
        pay = paidOf(reply.deposit?.cashout).takeUnless { isOtherMoney },
        receive = sentOf(reply.payout?.cashout).takeUnless { isOtherMoney },
        isOtherMoney = isOtherMoney,
        tokenAddress =
            reply.payout
                ?.currencyDetails
                ?.contractAddress
                .orNull(),
        walletAddress =
            reply.payout
                ?.providedFieldsToCreateOrder
                ?.blockchainWalletAddress
                .orNull(),
        promptAmount =
            instructions
                ?.transferDetails
                ?.firstOrNull { it.id == "amountToSend" }
                ?.value
                ?.let(::exactDecimalOrNull)
                ?.let { shillingsOrNull(it, RoundingMode.UNNECESSARY) },
        prompt = instructions?.let(::promptOf),
        expiresAt = instantOrNull(reply.expiresAt),
        updatedAt = instantOrNull(reply.updatedAt) ?: return null,
        payoutTxHash =
            reply.payout
                ?.transaction
                ?.meta
                ?.transactionHash
                .orNull(),
        isRefundFailed = reply.status == "refund_failed",
    )
}

private fun String?.orNull(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

/** Null for any other way to pay, a prompt behind a one-time code, and a confirm that asks for something. */
private fun promptOf(instructions: PromptInstructions): TopUpPrompt? {
    val isAsking =
        instructions.fieldsForIntermediateAction.any { it.required } ||
            instructions.fieldsToConfirmOrder.any { it.required }
    if (instructions.type != PROMPT_TRANSFER || isAsking) return null
    return TopUpPrompt(
        attempts = instructions.intermediateActionAttempts,
        maxAttempts = instructions.intermediateActionMaxAttempts,
        isAvailable = instructions.isIntermediateActionAvailable,
        isExecuted = instructions.intermediateActionExecuted,
        nextAttemptAt = instantOrNull(instructions.intermediateActionNextAttemptAvailableAt),
        timeout = instructions.intermediateActionTimeoutMs?.takeIf { it > 0 }?.let(Duration::ofMillis),
    )
}

/** The deposit a person makes by entering their PIN on a prompt: the only kind a top-up takes. */
internal const val PROMPT_TRANSFER = "stk_push"
