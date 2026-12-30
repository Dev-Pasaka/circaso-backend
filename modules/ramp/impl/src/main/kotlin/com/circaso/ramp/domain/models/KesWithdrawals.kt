package com.circaso.ramp.domain.models

import com.circaso.ramp.api.MerchantId
import com.circaso.shared.Network
import com.circaso.shared.PhoneNumber
import java.time.Instant
import java.util.UUID

/**
 * A merchant's saved M-Pesa number for withdrawing shillings from their FinoQ payment wallet (2026-12-30, RM22). Usable
 * from [usableAt], which is when it was saved: M-Pesa numbers have no cooling-off (decided 2026-12-30), unlike USDC
 * addresses; the PIN, the passkey step-up and the "number added" email with its lock link remain. Not by network: one
 * FinoQ account serves both. Removing keeps the row ([removedAt]).
 */
data class PayoutNumber(
    val numberId: UUID,
    val merchantId: MerchantId,
    val phone: PhoneNumber,
    val label: String,
    val createdAt: Instant,
    val usableAt: Instant,
    val removedAt: Instant? = null,
    /** Still cooling off when withdrawals were locked: never usable; remove it and add it again. */
    val frozenAt: Instant? = null,
) {
    fun isUsableAt(at: Instant): Boolean = removedAt == null && frozenAt == null && !usableAt.isAfter(at)
}

/**
 * `SENDING` (written before the payout is asked for) → `ACCEPTED` (the provider took it) | `UNKNOWN` (no clear answer:
 * looked up, never sent again) → `PAID` (the provider's lookup) | `FAILED` (the provider says it failed). `NOT_SENT`:
 * refused before anything left. `UNRESOLVED`: nothing settled it within the window; a later "paid" still moves it.
 */
enum class KesWithdrawalState {
    SENDING,
    ACCEPTED,
    UNKNOWN,
    PAID,
    FAILED,
    NOT_SENT,
    UNRESOLVED,
    ;

    val isOpen: Boolean get() = this == SENDING || this == ACCEPTED || this == UNKNOWN

    companion object {
        val OPEN: Set<KesWithdrawalState> = setOf(SENDING, ACCEPTED, UNKNOWN)
    }
}

/** Why a withdrawal didn't pay out, in the portal's words. */
enum class KesWithdrawalFailure {
    INSUFFICIENT_BALANCE,
    BELOW_COST,
    REFUSED,
    CREDENTIALS_REFUSED,
    PROVIDER_UNAVAILABLE,
    FAILED,
}

/**
 * One withdrawal of shillings from the merchant's FinoQ payment wallet to one of their saved numbers. Its amount and
 * fee are held at the provider (a `payout_holds` row of kind `WITHDRAWAL` keyed by [withdrawalId]) while it is open,
 * so a sale can't be promised the same shillings. The number is copied in as it was when the merchant asked.
 */
data class KesWithdrawal(
    val withdrawalId: UUID,
    val merchantId: MerchantId,
    val network: Network,
    val provider: String,
    val numberId: UUID,
    val phone: PhoneNumber,
    val label: String,
    val amountMinor: Long,
    val fee: PayoutFee?,
    val state: KesWithdrawalState,
    val failure: KesWithdrawalFailure? = null,
    val outcome: String? = null,
    val idempotencyKey: String?,
    val providerReference: String? = null,
    val secondaryReference: String? = null,
    val receipt: String? = null,
    val createdAt: Instant,
    val updatedAt: Instant,
    val closedAt: Instant? = null,
) {
    /** What it holds at the provider while open: the amount and the payout's published fee. */
    val holdMinor: Long get() = amountMinor + (fee?.feeMinor ?: 0)
}

/** RM22: a number to save and its label; the PIN (and a passkey, once they have one) confirms it. */
data class PayoutNumberCommand(
    val phone: String,
    val label: String,
    val pin: String,
    val passkey: PasskeyAssertion? = null,
) {
    override fun toString(): String = "PayoutNumberCommand(***, $label, ***)"
}

/** RM23: what the merchant asked for; the PIN (and a passkey, once they have one) confirms it. */
data class KesWithdrawCommand(
    val amountMinor: Long,
    val numberId: UUID,
    val pin: String,
    val idempotencyKey: String?,
    val passkey: PasskeyAssertion? = null,
) {
    override fun toString(): String = "KesWithdrawCommand($amountMinor, $numberId, ***)"
}

/** RM22's list: the live numbers, the delay a new one waits, and how many may be kept. */
data class PayoutNumberBook(
    val numbers: List<PayoutNumber>,
    val delayHours: Int,
    val max: Int,
    val now: Instant,
)

/** RM23's list: the latest withdrawals and the limits a new one must fit. */
data class KesWithdrawalPage(
    val withdrawals: List<KesWithdrawal>,
    val minMinor: Long,
    val maxMinor: Long,
    val dailyMaxMinor: Long,
    val usedTodayMinor: Long,
)
