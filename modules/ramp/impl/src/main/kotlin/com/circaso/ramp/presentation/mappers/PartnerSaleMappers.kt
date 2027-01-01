package com.circaso.ramp.presentation.mappers

import com.circaso.payments.api.CashOutConsent
import com.circaso.payments.api.CashOutFees
import com.circaso.payments.api.CashOutLimits
import com.circaso.payments.api.CashOutOffer
import com.circaso.payments.api.CashOutOrder
import com.circaso.payments.api.CashOutQuote
import com.circaso.payments.api.PartnerKycPage
import com.circaso.payments.api.PartnerKycView
import com.circaso.payments.api.PartnerKycWording
import com.circaso.ramp.api.RampAmount
import com.circaso.ramp.domain.models.Direction
import com.circaso.ramp.domain.models.OrderView
import com.circaso.ramp.domain.models.PartnerPurchase
import com.circaso.ramp.domain.models.PartnerPurchaseQuote
import com.circaso.ramp.domain.models.PartnerQuote
import com.circaso.ramp.domain.models.PartnerSale
import com.circaso.ramp.domain.models.Quote
import com.circaso.ramp.domain.models.UserOrder
import com.circaso.ramp.domain.models.UserQuote
import com.circaso.ramp.domain.support.Amounts
import com.circaso.ramp.presentation.dto.ConsentResponse
import com.circaso.ramp.presentation.dto.ConsentStateDto
import com.circaso.ramp.presentation.dto.DepositDto
import com.circaso.ramp.presentation.dto.OrderResponse
import com.circaso.ramp.presentation.dto.PartnerDto
import com.circaso.ramp.presentation.dto.PartnerKycConsentDto
import com.circaso.ramp.presentation.dto.PartnerKycPageResponse
import com.circaso.ramp.presentation.dto.PartnerKycResponse
import com.circaso.ramp.presentation.dto.PartnerLimitsDto
import com.circaso.ramp.presentation.dto.QuoteResponse
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import java.math.BigDecimal
import java.math.RoundingMode

/** How a sale is paid, on R1's `offRamp`, a quote and an order. */
internal const val MERCHANT = "MERCHANT"
internal const val PARTNER = "PARTNER"

/** What the older `merchantName` says of a sale no merchant is in. */
internal const val NO_MERCHANT = "Circaso"
internal const val RATE_DECIMALS = 6

fun UserQuote.toAnyResponse(): QuoteResponse =
    when (this) {
        is Quote -> toResponse()
        is PartnerQuote -> quote.toResponse()
        is PartnerPurchaseQuote -> quote.toResponse()
    }

fun UserOrder.toAnyResponse(): OrderResponse =
    when (this) {
        is OrderView -> toResponse()
        is PartnerSale -> order.toResponse()
        is PartnerPurchase -> order.toResponse()
    }

/**
 * A partner's price in the ramp's shape. The rate is what the person really gets for each USDC, after every fee, so
 * the arithmetic adds up; the partner's fees are only listed beside it, and the merchants' two fees are nothing.
 */
private fun CashOutQuote.toResponse() =
    QuoteResponse(
        quoteId = quoteId.toString(),
        direction = Direction.OFF_RAMP.name,
        network = network.name,
        blockchain = blockchain,
        pay = usdc(pay),
        receive = Amounts.fiat(receive),
        rate = rate(pay, receive),
        fee = Amounts.fiat(0),
        expiresAt = expiresAt.toString(),
        providerFee = Amounts.fiat(0),
        worth = Amounts.fiat(receive),
        route = PARTNER,
        partnerName = partnerName,
        partnerFees = fees.toLines(),
    )

private fun CashOutOrder.toResponse() =
    OrderResponse(
        orderId = orderId.toString(),
        direction = Direction.OFF_RAMP.name,
        state = state,
        network = network.name,
        blockchain = blockchain,
        pay = usdc(pay),
        receive = Amounts.fiat(receive),
        rate = rate(pay, receive),
        fee = Amounts.fiat(0),
        maskedPhone = maskedDestination,
        merchantName = NO_MERCHANT,
        txHash = refundTxHash,
        failureReason = failureReason,
        expiresAt = payBy.toString(),
        createdAt = createdAt.toString(),
        updatedAt = updatedAt.toString(),
        providerFee = Amounts.fiat(0),
        deposit = depositAddress?.let { deposit(it) },
        receipt = receipt,
        route = PARTNER,
        partnerName = partnerName,
        partnerFees = fees.toLines(),
    )

private fun CashOutOrder.deposit(address: String): DepositDto {
    val amount = usdc(pay)
    return DepositDto(
        address = address,
        blockchain = blockchain,
        asset = amount.unit,
        amountMinor = amount.amountMinor,
        amount = amount.amount,
        expiresAt = payBy.toString(),
    )
}

/** Shillings for one USDC, rounded down for showing: never a promise of more than is paid. */
private fun rate(pay: Money, receive: FiatAmount): String =
    BigDecimal
        .valueOf(receive.amountMinor, FiatAmount.MINOR_DIGITS)
        .divide(pay.whole, RATE_DECIMALS, RoundingMode.DOWN)
        .stripTrailingZeros()
        .toPlainString()

internal fun CashOutFees.toLines(): List<RampAmount> = inFiat.map { Amounts.fiat(it) } + inCoin.map(::usdc)

internal fun usdc(amount: Money): RampAmount = Amounts.usdc(amount.amountMinor.longValueExact())

internal fun CashOutOffer.toDto() =
    PartnerDto(
        name = partnerName,
        blockchains = blockchains,
        limits = limits?.toDto(),
        consent = ConsentStateDto(isConsentRequired, consentVersion),
        emailConfirmed = isEmailConfirmed,
    )

private fun CashOutLimits.toDto() =
    PartnerLimitsDto(
        payMin = usdc(payMin),
        payMax = usdc(payMax),
        receiveMin = Amounts.fiat(receiveMin),
        receiveMax = Amounts.fiat(receiveMax),
        receiveStep = receiveStep?.let { Amounts.fiat(it) },
    )

fun CashOutConsent.toResponse() =
    ConsentResponse(
        partner = partnerName,
        version = version,
        required = agreedAt == null,
        agreedAt = agreedAt?.toString(),
        title = title,
        text = text,
        shares = shares.map { it.name },
    )

fun PartnerKycView.toResponse() =
    PartnerKycResponse(
        state = state.name,
        partner = partnerName,
        consent = consent?.toDto(),
    )

private fun PartnerKycWording.toDto() = PartnerKycConsentDto(version, title, text, shares.map { it.name })

fun PartnerKycPage.toResponse() = PartnerKycPageResponse(state.name, url)
