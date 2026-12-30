package com.circaso.ramp.presentation.dto

import com.circaso.ramp.api.RampAmount
import kotlinx.serialization.Serializable

/**
 * RM22 request: a Kenyan M-Pesa number (`0712345678`, `0112345678`, `254712345678` or `+254712345678`), a label of 1
 * to 40 characters and the PIN; once you have a passkey, also `passkey` (step-up action `ADD_PAYOUT_NUMBER`).
 */
@Serializable
data class PayoutNumberRequest(
    val phone: String = "",
    val label: String = "",
    val pin: String = "",
    val passkey: PasskeyProofDto? = null,
) {
    override fun toString(): String = "PayoutNumberRequest(***, $label, ***)"
}

/**
 * One saved M-Pesa number. `usable` is whether it can be withdrawn to now (`usableAt` has passed); `frozen`: it was
 * still cooling off when withdrawals were locked, so it never will be (remove it and add it again). Only masked.
 */
@Serializable
data class PayoutNumberResponse(
    val numberId: String,
    val label: String,
    val maskedPhone: String,
    val createdAt: String,
    val usableAt: String,
    val usable: Boolean,
    val frozen: Boolean,
)

@Serializable
data class PayoutNumbersResponse(val numbers: List<PayoutNumberResponse>, val delayHours: Int, val max: Int)

/** RM23 request: KES cents as digits (whole shillings), a saved usable number, and the PIN. */
@Serializable
data class KesWithdrawRequest(
    val amountMinor: String = "",
    val numberId: String = "",
    val pin: String = "",
    val passkey: PasskeyProofDto? = null,
) {
    override fun toString(): String = "KesWithdrawRequest($amountMinor, $numberId, ***)"
}

@Serializable
data class KesWithdrawalDestinationDto(val numberId: String, val label: String, val maskedPhone: String)

/**
 * One M-Pesa withdrawal (RM23). `state`: `SENDING`, `ACCEPTED` (FinoQ took it), `UNKNOWN` (no clear answer yet: it is
 * being looked up, never sent again) are open; `PAID` (`receipt` is M-Pesa's), `FAILED` (FinoQ says it failed: nothing
 * left), `NOT_SENT` (refused before anything left) and `UNRESOLVED` (nothing confirmed it within 30 minutes: check
 * your M-Pesa messages; Circaso is told) are final. `failure`: `INSUFFICIENT_BALANCE`, `BELOW_COST`, `REFUSED`,
 * `CREDENTIALS_REFUSED`, `PROVIDER_UNAVAILABLE`, `FAILED`. `fee` is FinoQ's published payout fee, when known.
 */
@Serializable
data class KesWithdrawalResponse(
    val withdrawalId: String,
    val state: String,
    val failure: String?,
    val amount: RampAmount,
    val fee: RampAmount?,
    val destination: KesWithdrawalDestinationDto,
    val receipt: String?,
    val createdAt: String,
    val updatedAt: String,
    val closedAt: String?,
)

@Serializable
data class KesWithdrawalLimitsDto(
    val min: RampAmount,
    val max: RampAmount,
    val dailyMax: RampAmount,
    val usedToday: RampAmount,
)

@Serializable
data class KesWithdrawalsResponse(val withdrawals: List<KesWithdrawalResponse>, val limits: KesWithdrawalLimitsDto)
