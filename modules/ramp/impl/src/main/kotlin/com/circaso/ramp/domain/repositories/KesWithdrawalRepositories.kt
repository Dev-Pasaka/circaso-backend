package com.circaso.ramp.domain.repositories

import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.domain.models.KesWithdrawal
import com.circaso.ramp.domain.models.KesWithdrawalState
import com.circaso.ramp.domain.models.PayoutNumber
import java.time.Instant
import java.util.UUID

/** `ramp.payout_numbers` (2026-12-30). An insert that meets a live row for the same number adds nothing. */
interface PayoutNumberRepository {
    /** False when the merchant already has that number live. */
    suspend fun insert(number: PayoutNumber): Boolean

    suspend fun find(numberId: UUID): PayoutNumber?

    /** The merchant's live numbers, newest first. */
    suspend fun live(merchantId: MerchantId): List<PayoutNumber>

    /** Marks a live number removed; true for the caller that removed it. */
    suspend fun remove(numberId: UUID, at: Instant): Boolean

    /** Freezes the merchant's live numbers still cooling off at [at] (a lock); how many. */
    suspend fun freezeCooling(merchantId: MerchantId, at: Instant): Int
}

/**
 * `ramp.kes_withdrawals` (2026-12-30). `kes_withdrawals_open_key` allows one open withdrawal per merchant and
 * `kes_withdrawals_idempotency_key` makes a repeated request the same row; a move is `WHERE state IN (…)`, so two
 * callers can't both record an outcome.
 */
interface KesWithdrawalRepository {
    /** False when the merchant has one open already, or one with the same idempotency key. */
    suspend fun insert(withdrawal: KesWithdrawal): Boolean

    suspend fun find(withdrawalId: UUID): KesWithdrawal?

    suspend fun byKey(merchantId: MerchantId, idempotencyKey: String): KesWithdrawal?

    /** The merchant's open withdrawal, if any. */
    suspend fun open(merchantId: MerchantId): KesWithdrawal?

    /** The merchant's latest withdrawals, newest first. */
    suspend fun recent(merchantId: MerchantId, limit: Int): List<KesWithdrawal>

    /** Replaces the row with [withdrawal] only while it is in one of [from]; true when it moved. */
    suspend fun move(withdrawal: KesWithdrawal, from: Set<KesWithdrawalState>): Boolean

    /** Open withdrawals untouched since [before], oldest first. */
    suspend fun stale(before: Instant, limit: Int): List<KesWithdrawal>

    /** What the merchant withdrew since [since], leaving out what never left (`NOT_SENT`, `FAILED`). */
    suspend fun totalSince(merchantId: MerchantId, since: Instant): Long
}
