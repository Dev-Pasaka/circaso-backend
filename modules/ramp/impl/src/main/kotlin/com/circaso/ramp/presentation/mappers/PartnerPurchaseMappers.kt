package com.circaso.ramp.presentation.mappers

import com.circaso.payments.api.TopUpActionsView
import com.circaso.payments.api.TopUpLimitsView
import com.circaso.payments.api.TopUpOffer
import com.circaso.payments.api.TopUpPriceView
import com.circaso.payments.api.TopUpView
import com.circaso.ramp.domain.models.Direction
import com.circaso.ramp.domain.support.Amounts
import com.circaso.ramp.presentation.dto.OnRampLimitsDto
import com.circaso.ramp.presentation.dto.OnRampPartnerDto
import com.circaso.ramp.presentation.dto.OrderActionsDto
import com.circaso.ramp.presentation.dto.OrderResponse
import com.circaso.ramp.presentation.dto.QuoteResponse
import com.circaso.ramp.presentation.dto.UnsettledOrderDto
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import java.math.BigDecimal
import java.math.RoundingMode

/** As a sale's: the partner's fees are inside the price and only listed, and the merchants' two are nothing. */
internal fun TopUpPriceView.toResponse() =
    QuoteResponse(
        quoteId = quoteId.toString(),
        direction = Direction.ON_RAMP.name,
        network = network.name,
        blockchain = blockchain,
        pay = Amounts.fiat(pay),
        receive = usdc(receive),
        rate = cost(pay, receive),
        fee = Amounts.fiat(0),
        expiresAt = expiresAt.toString(),
        providerFee = Amounts.fiat(0),
        route = PARTNER,
        partnerName = partnerName,
        partnerFees = fees.toLines(),
        maskedPhone = maskedPayer,
    )

internal fun TopUpView.toUnsettled() =
    UnsettledOrderDto(orderId.toString(), state, charge, Amounts.fiat(pay), createdAt.toString())

internal fun TopUpView.toResponse() =
    OrderResponse(
        orderId = orderId.toString(),
        direction = Direction.ON_RAMP.name,
        state = state,
        network = network.name,
        blockchain = blockchain,
        pay = Amounts.fiat(pay),
        receive = usdc(receive),
        rate = cost(pay, receive),
        fee = Amounts.fiat(0),
        maskedPhone = maskedPayer,
        merchantName = NO_MERCHANT,
        txHash = txHash,
        failureReason = failureReason,
        expiresAt = expiresAt.toString(),
        createdAt = createdAt.toString(),
        updatedAt = updatedAt.toString(),
        providerFee = Amounts.fiat(0),
        route = PARTNER,
        partnerName = partnerName,
        partnerFees = fees.toLines(),
        actions = actions.toDto(),
        charge = charge,
    )

private fun TopUpActionsView.toDto() =
    OrderActionsDto(
        sendPrompt = sendPrompt,
        sendAgain = sendAgain,
        sendAgainAt = sendAgainAt?.toString(),
        confirm = confirm,
        confirmAt = confirmAt?.toString(),
        cancel = cancel,
        mpesaCode = mpesaCode,
        noPrompt = noPrompt,
    )

/** Null when staff have it on without a partner that can do it. */
internal fun TopUpOffer.toDto() = partnerName?.let { OnRampPartnerDto(it, blockchains, limits?.toDto()) }

private fun TopUpLimitsView.toDto() =
    OnRampLimitsDto(
        payMin = Amounts.fiat(payMin),
        payMax = Amounts.fiat(payMax),
        payStep = payStep?.let { Amounts.fiat(it) },
        receiveMin = usdc(receiveMin),
        receiveMax = usdc(receiveMax),
    )

/** What one USDC costs them after every fee, rounded up for showing: never cheaper than it is. */
private fun cost(pay: FiatAmount, receive: Money): String =
    BigDecimal
        .valueOf(pay.amountMinor, FiatAmount.MINOR_DIGITS)
        .divide(receive.whole, RATE_DECIMALS, RoundingMode.UP)
        .stripTrailingZeros()
        .toPlainString()
