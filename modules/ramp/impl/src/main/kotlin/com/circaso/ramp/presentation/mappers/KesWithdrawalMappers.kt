package com.circaso.ramp.presentation.mappers

import com.circaso.ramp.domain.models.KesWithdrawCommand
import com.circaso.ramp.domain.models.KesWithdrawal
import com.circaso.ramp.domain.models.KesWithdrawalPage
import com.circaso.ramp.domain.models.PayoutNumber
import com.circaso.ramp.domain.models.PayoutNumberBook
import com.circaso.ramp.domain.models.PayoutNumberCommand
import com.circaso.ramp.domain.support.Amounts
import com.circaso.ramp.presentation.dto.KesWithdrawRequest
import com.circaso.ramp.presentation.dto.KesWithdrawalDestinationDto
import com.circaso.ramp.presentation.dto.KesWithdrawalLimitsDto
import com.circaso.ramp.presentation.dto.KesWithdrawalResponse
import com.circaso.ramp.presentation.dto.KesWithdrawalsResponse
import com.circaso.ramp.presentation.dto.PayoutNumberRequest
import com.circaso.ramp.presentation.dto.PayoutNumberResponse
import com.circaso.ramp.presentation.dto.PayoutNumbersResponse
import com.circaso.shared.Resource
import java.time.Instant

private const val MAX_NUMBER_LABEL = 40
private const val MAX_PHONE = 32

/** RM22's shape: a label, something like a number (the use case parses it), and the PIN. */
fun PayoutNumberRequest.toCommand(): Resource<PayoutNumberCommand> {
    val name = label.trim()
    if (name.isEmpty() || name.length > MAX_NUMBER_LABEL) return malformed("label", "1 to $MAX_NUMBER_LABEL characters")
    val raw = phone.trim()
    if (raw.isEmpty() || raw.length > MAX_PHONE) return malformed("phone", "required")
    return when (val code = pinOf(pin)) {
        is Resource.Error -> code
        is Resource.Success -> Resource.success(PayoutNumberCommand(raw, name, code.data, passkey?.toAssertion()))
    }
}

/** RM23's shape: KES cents as digits, an id, the PIN. The range is the use case's. */
fun KesWithdrawRequest.toCommand(idempotencyKey: String?): Resource<KesWithdrawCommand> {
    val amount =
        amountMinor.trim().toLongOrNull()?.takeIf { it > 0 }
            ?: return malformed("amountMinor", "KES cents as digits")
    val number =
        when (val id = idOf(numberId, "numberId")) {
            is Resource.Error -> return id
            is Resource.Success -> id.data
        }
    return when (val code = pinOf(pin)) {
        is Resource.Error -> {
            code
        }

        is Resource.Success -> {
            Resource.success(KesWithdrawCommand(amount, number, code.data, idempotencyKey, passkey?.toAssertion()))
        }
    }
}

fun PayoutNumber.toResponse(now: Instant): PayoutNumberResponse =
    PayoutNumberResponse(
        numberId = numberId.toString(),
        label = label,
        maskedPhone = phone.masked(),
        createdAt = createdAt.toString(),
        usableAt = usableAt.toString(),
        usable = isUsableAt(now),
        frozen = frozenAt != null,
    )

fun PayoutNumberBook.toResponse(): PayoutNumbersResponse =
    PayoutNumbersResponse(numbers.map { it.toResponse(now) }, delayHours, max)

fun KesWithdrawal.toResponse(): KesWithdrawalResponse =
    KesWithdrawalResponse(
        withdrawalId = withdrawalId.toString(),
        state = state.name,
        failure = failure?.name,
        amount = Amounts.fiat(amountMinor),
        fee = fee?.let { Amounts.fiat(it.feeMinor) },
        destination = KesWithdrawalDestinationDto(numberId.toString(), label, phone.masked()),
        receipt = receipt,
        createdAt = createdAt.toString(),
        updatedAt = updatedAt.toString(),
        closedAt = closedAt?.toString(),
    )

fun KesWithdrawalPage.toResponse(): KesWithdrawalsResponse =
    KesWithdrawalsResponse(
        withdrawals = withdrawals.map { it.toResponse() },
        limits =
            KesWithdrawalLimitsDto(
                min = Amounts.fiat(minMinor),
                max = Amounts.fiat(maxMinor),
                dailyMax = Amounts.fiat(dailyMaxMinor),
                usedToday = Amounts.fiat(usedTodayMinor),
            ),
    )
