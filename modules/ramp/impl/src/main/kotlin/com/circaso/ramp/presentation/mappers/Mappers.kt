package com.circaso.ramp.presentation.mappers

import com.circaso.ramp.api.QuoteId
import com.circaso.ramp.api.RampOrderId
import com.circaso.ramp.domain.errors.RampError
import com.circaso.ramp.domain.models.BuyCommand
import com.circaso.ramp.domain.models.Direction
import com.circaso.ramp.domain.models.KycStanding
import com.circaso.ramp.domain.models.KycView
import com.circaso.ramp.domain.models.OrderState
import com.circaso.ramp.domain.models.OrderView
import com.circaso.ramp.domain.models.PageCursor
import com.circaso.ramp.domain.models.Quote
import com.circaso.ramp.domain.models.QuoteCommand
import com.circaso.ramp.domain.models.RampFeeBand
import com.circaso.ramp.domain.models.RampSettings
import com.circaso.ramp.domain.models.RampStatus
import com.circaso.ramp.domain.models.StartOffRampCommand
import com.circaso.ramp.domain.models.UserOrder
import com.circaso.ramp.domain.support.Amounts
import com.circaso.ramp.domain.support.SalePricing
import com.circaso.ramp.presentation.dto.DepositDto
import com.circaso.ramp.presentation.dto.FeeBandDto
import com.circaso.ramp.presentation.dto.KycResponse
import com.circaso.ramp.presentation.dto.KycSessionDto
import com.circaso.ramp.presentation.dto.LimitsDto
import com.circaso.ramp.presentation.dto.OffRampStatusDto
import com.circaso.ramp.presentation.dto.OnRampStatusDto
import com.circaso.ramp.presentation.dto.OrderResponse
import com.circaso.ramp.presentation.dto.OrdersResponse
import com.circaso.ramp.presentation.dto.QuoteRequest
import com.circaso.ramp.presentation.dto.QuoteResponse
import com.circaso.ramp.presentation.dto.RampStatusResponse
import com.circaso.ramp.presentation.dto.StartOffRampRequest
import com.circaso.ramp.presentation.dto.StartOnRampRequest
import com.circaso.ramp.presentation.dto.VerificationDto
import com.circaso.shared.FiatAmount
import com.circaso.shared.FieldError
import com.circaso.shared.Network
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.SharedError
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID

internal fun <T> malformed(field: String, problem: String): Resource<T> =
    Resource.error(SharedError.Malformed(listOf(FieldError(field, problem))))

fun orderIdOf(raw: String?): Resource<RampOrderId> =
    raw?.let(RampOrderId::parse)?.let { Resource.success(it) } ?: malformed("orderId", "not an id")

/** A page's cursor on the wire: `<time>~<id>` of its last row. Anything else starts from the top. */
fun cursorOf(raw: String?): PageCursor? {
    val (at, id) = raw?.split(CURSOR_SEPARATOR)?.takeIf { it.size == 2 } ?: return null
    return runCatching { PageCursor(Instant.parse(at), UUID.fromString(id)) }.getOrNull()
}

fun cursor(at: Instant, id: UUID): String = "$at$CURSOR_SEPARATOR$id"

private const val CURSOR_SEPARATOR = "~"

/** Shape checks for R2: a known direction, and exactly one side given as an amount above zero. */
fun QuoteRequest.toCommand(userId: UserId, network: Network): Resource<QuoteCommand> {
    val side = Direction.entries.firstOrNull { it.name == direction } ?: return malformed("direction", "unknown")
    if (blockchain.isBlank()) return malformed("blockchain", "required")
    if ((fiat == null) == (crypto == null)) return Resource.error(RampError.AmountInvalid)

    val fiatMinor = fiat?.let { Amounts.parse(it.amountMinor, it.amount, FiatAmount.MINOR_DIGITS) }
    val assetMinor = crypto?.let { Amounts.parse(it.amountMinor, it.amount, RampSettings.ASSET_DECIMALS) }
    if (fiatMinor == null && assetMinor == null) return Resource.error(RampError.AmountInvalid)
    // A number that isn't one is said by whoever needs it: a merchant's price never does.
    val payee = phone?.let(PhoneNumber::parse)
    return Resource.success(
        QuoteCommand(
            userId = userId,
            network = network,
            direction = side,
            blockchain = blockchain.trim().uppercase(),
            fiatMinor = fiatMinor,
            assetMinor = assetMinor,
            phone = payee,
            acceptsPartner = acceptsPartner,
        ),
    )
}

fun StartOffRampRequest.toCommand(userId: UserId, network: Network): Resource<StartOffRampCommand> {
    val quote = QuoteId.parse(quoteId) ?: return malformed("quoteId", "not an id")
    val number = PhoneNumber.parse(phone) ?: return malformed("phone", "not an E.164 number")
    return Resource.success(StartOffRampCommand(userId, network, quote, number))
}

fun StartOnRampRequest.toCommand(userId: UserId, network: Network): Resource<BuyCommand> {
    val quote = QuoteId.parse(quoteId) ?: return malformed("quoteId", "not an id")
    return Resource.success(BuyCommand(userId, network, quote, phone?.let(PhoneNumber::parse)))
}

fun Quote.toResponse(): QuoteResponse {
    val selling = direction == Direction.OFF_RAMP
    return QuoteResponse(
        quoteId = quoteId.toString(),
        direction = direction.name,
        network = network.name,
        blockchain = blockchain,
        pay = if (selling) Amounts.usdc(assetMinor) else Amounts.fiat(fiat),
        receive = if (selling) Amounts.fiat(fiat) else Amounts.usdc(assetMinor),
        rate = rate.stripTrailingZeros().toPlainString(),
        fee = Amounts.fiat(feeMinor),
        expiresAt = expiresAt.toString(),
        providerFee = Amounts.fiat(providerFeeMinor),
        worth = if (selling) Amounts.fiat(SalePricing.grossOf(assetMinor, rate)) else null,
    )
}

/**
 * An order for its user: the phone masked, the merchant by display name only. A sale is paid in USDC and received in
 * shillings; while it waits for the user's transfer it says where to send it.
 */
fun OrderView.toResponse(): OrderResponse {
    val selling = order.direction == Direction.OFF_RAMP
    val awaiting = order.state == OrderState.AWAITING_TRANSFER
    return OrderResponse(
        orderId = order.orderId.toString(),
        direction = order.direction.name,
        state = order.state.name,
        network = order.network.name,
        blockchain = order.blockchain,
        pay = if (selling) Amounts.usdc(order.assetMinor) else Amounts.fiat(order.fiat),
        receive = if (selling) Amounts.fiat(order.fiat) else Amounts.usdc(order.assetMinor),
        rate = order.rate.stripTrailingZeros().toPlainString(),
        fee = Amounts.fiat(order.feeMinor),
        maskedPhone = order.payerPhone.masked(),
        merchantName = merchantName,
        txHash = order.txHash,
        failureReason = order.failureReason,
        expiresAt = order.paymentDeadline.toString(),
        createdAt = order.createdAt.toString(),
        updatedAt = order.updatedAt.toString(),
        providerFee = Amounts.fiat(order.providerFeeMinor),
        deposit = depositAddress?.takeIf { awaiting }?.let { deposit(it) },
        receipt = order.mpesaReceipt.takeIf { selling && order.state == OrderState.COMPLETED },
    )
}

private fun OrderView.deposit(address: String): DepositDto {
    val amount = Amounts.usdc(order.assetMinor)
    return DepositDto(
        address = address,
        blockchain = order.blockchain,
        asset = amount.unit,
        amountMinor = amount.amountMinor,
        amount = amount.amount,
        expiresAt = order.paymentDeadline.toString(),
    )
}

/** A page of orders; `next` is the cursor for the page after it, null on the last one. */
fun List<UserOrder>.toResponse(limit: Int) =
    OrdersResponse(
        orders = map { it.toAnyResponse() },
        next = lastOrNull()?.takeIf { size >= limit }?.let { cursor(it.createdAt, it.id) },
    )

/** The state without the link: R1's `verification`, RM2's `kyc`. */
fun KycView.toDto() =
    VerificationDto(
        status = state.name,
        required = required,
        canStart = canStart,
        reason = reason?.code,
        retryAt = retryAt?.toString(),
        submitted = submitted,
    )

/** R0 and RM3: the state, and the open check's link when there is one. */
fun KycView.toResponse() =
    KycResponse(
        status = state.name,
        required = required,
        canStart = canStart,
        reason = reason?.code,
        retryAt = retryAt?.toString(),
        submitted = submitted,
        session = link?.let { KycSessionDto(it.token, it.url, it.expiresAt?.toString()) },
    )

fun RampStatus.toResponse() =
    RampStatusResponse(
        canTrade = canTrade(),
        network = network.name,
        kyc = kyc.name,
        accountActive = accountActive,
        blockchains = blockchains,
        merchantOnline = merchantOnline,
        openOrderId = openOrderId?.toString(),
        limits =
            LimitsDto(
                currency = limits.currency,
                minOrder = Amounts.fiat(limits.minOrderMinor),
                maxOrder = Amounts.fiat(limits.maxOrderMinor),
                daily = Amounts.fiat(limits.dailyMinor),
            ),
        feePercent = Amounts.percent(feeBps),
        feeBands = feeBands.map { it.toDto() },
        verification = verification.toDto(),
        blocked = blocked,
        offRampAvailable = canSell(),
        offRamp =
            OffRampStatusDto(
                open = offRamp.open,
                merchantOnline = offRamp.merchantOnline,
                canSell = canSell(),
                limits =
                    LimitsDto(
                        currency = offRamp.limits.currency,
                        minOrder = Amounts.fiat(offRamp.limits.minOrderMinor),
                        maxOrder = Amounts.fiat(offRamp.limits.maxOrderMinor),
                        daily = Amounts.fiat(offRamp.limits.dailyMinor),
                    ),
                feeBands = offRamp.feeBands.map { it.toDto() },
                route = if (offRamp.partner == null) MERCHANT else PARTNER,
                partner = offRamp.partner?.toDto(),
            ),
        onRamp =
            OnRampStatusDto(
                open = onRampOpen || topUps != null,
                canBuy = canBuy(),
                route = if (topUps == null) MERCHANT else PARTNER,
                partner = topUps?.toDto(),
                unsettledOrder = unsettledTopUp?.toUnsettled(),
            ),
    )

internal fun RampFeeBand.toDto() =
    FeeBandDto(Amounts.fiat(fromMinor), toMinor?.let { Amounts.fiat(it) }, Amounts.percent(feeBps))

private fun RampStatus.mayTrade(): Boolean = kyc != KycStanding.NONE && !blocked && accountActive && openOrderId == null

/** Buying from a merchant, which somebody on the partner's route never does. */
private fun RampStatus.canTrade(): Boolean = topUps == null && merchantOnline && mayTrade()

private fun RampStatus.canBuy(): Boolean = topUps?.let { it.limits != null && it.canBuy && mayTrade() } ?: canTrade()

private fun RampStatus.canSell(): Boolean =
    offRamp.open && offRamp.merchantOnline && mayTrade() &&
        offRamp.partner?.let { !it.isConsentRequired && it.isEmailConfirmed } != false
