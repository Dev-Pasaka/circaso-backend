package com.circaso.ramp.data.repositories

import com.circaso.infrastructure.api.Database
import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.data.tables.KesWithdrawalsTable
import com.circaso.ramp.data.tables.PayoutNumbersTable
import com.circaso.ramp.domain.models.KesWithdrawal
import com.circaso.ramp.domain.models.KesWithdrawalFailure
import com.circaso.ramp.domain.models.KesWithdrawalState
import com.circaso.ramp.domain.models.PayoutFee
import com.circaso.ramp.domain.models.PayoutNumber
import com.circaso.ramp.domain.repositories.KesWithdrawalRepository
import com.circaso.ramp.domain.repositories.PayoutNumberRepository
import com.circaso.shared.Network
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.r2dbc.insertIgnore
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.update
import java.time.Instant
import java.util.UUID

/** `ramp.payout_numbers` (V18). `payout_numbers_live_key`: an insert that meets a live row for the number adds nothing. */
class PayoutNumberRepositoryImpl(private val database: Database) : PayoutNumberRepository {
    override suspend fun insert(number: PayoutNumber): Boolean =
        database.tx("payout-numbers.insert") {
            PayoutNumbersTable
                .insertIgnore {
                    it[numberId] = number.numberId
                    it[merchantId] = number.merchantId.value
                    it[phone] = number.phone.e164
                    it[label] = number.label
                    it[createdAt] = number.createdAt
                    it[usableAt] = number.usableAt
                    it[removedAt] = number.removedAt
                    it[frozenAt] = number.frozenAt
                }.insertedCount > 0
        }

    override suspend fun find(numberId: UUID): PayoutNumber? =
        database.tx("payout-numbers.find") {
            PayoutNumbersTable
                .selectAll()
                .where { PayoutNumbersTable.numberId eq numberId }
                .map { it.toNumber() }
                .singleOrNull()
        }

    override suspend fun live(merchantId: MerchantId): List<PayoutNumber> =
        database.tx("payout-numbers.live") {
            PayoutNumbersTable
                .selectAll()
                .where { (PayoutNumbersTable.merchantId eq merchantId.value) and PayoutNumbersTable.removedAt.isNull() }
                .orderBy(PayoutNumbersTable.createdAt to SortOrder.DESC)
                .limit(MAX_LIVE)
                .map { it.toNumber() }
                .toList()
        }

    override suspend fun remove(numberId: UUID, at: Instant): Boolean =
        database.tx("payout-numbers.remove") {
            PayoutNumbersTable.update({
                (PayoutNumbersTable.numberId eq numberId) and PayoutNumbersTable.removedAt.isNull()
            }) { it[removedAt] = at } > 0
        }

    override suspend fun freezeCooling(merchantId: MerchantId, at: Instant): Int =
        database.tx("payout-numbers.freeze-cooling") {
            PayoutNumbersTable.update({
                (PayoutNumbersTable.merchantId eq merchantId.value) and
                    PayoutNumbersTable.removedAt.isNull() and
                    PayoutNumbersTable.frozenAt.isNull() and
                    (PayoutNumbersTable.usableAt greater at)
            }) { it[frozenAt] = at }
        }

    private fun ResultRow.toNumber() =
        PayoutNumber(
            numberId = this[PayoutNumbersTable.numberId],
            merchantId = MerchantId(this[PayoutNumbersTable.merchantId]),
            phone = payer(this[PayoutNumbersTable.phone]),
            label = this[PayoutNumbersTable.label],
            createdAt = this[PayoutNumbersTable.createdAt],
            usableAt = this[PayoutNumbersTable.usableAt],
            removedAt = this[PayoutNumbersTable.removedAt],
            frozenAt = this[PayoutNumbersTable.frozenAt],
        )

    private companion object {
        const val MAX_LIVE = 50
    }
}

/**
 * `ramp.kes_withdrawals` (V18). An insert that meets the merchant's open withdrawal or the same idempotency key adds
 * nothing; a move is `WHERE state IN (…)`, so the portal's read, the sweep and a callback can't both settle one.
 */
class KesWithdrawalRepositoryImpl(private val database: Database) : KesWithdrawalRepository {
    override suspend fun insert(withdrawal: KesWithdrawal): Boolean =
        database.tx("kes-withdrawals.insert") {
            KesWithdrawalsTable
                .insertIgnore {
                    it[withdrawalId] = withdrawal.withdrawalId
                    it[merchantId] = withdrawal.merchantId.value
                    it[network] = withdrawal.network.name
                    it[provider] = withdrawal.provider
                    it[numberId] = withdrawal.numberId
                    it[phone] = withdrawal.phone.e164
                    it[label] = withdrawal.label
                    it[amountMinor] = withdrawal.amountMinor
                    it[feeMinor] = withdrawal.fee?.feeMinor
                    it[feeSource] = withdrawal.fee?.source
                    it[idempotencyKey] = withdrawal.idempotencyKey
                    it[createdAt] = withdrawal.createdAt
                    it.write(withdrawal)
                }.insertedCount > 0
        }

    override suspend fun find(withdrawalId: UUID): KesWithdrawal? =
        database.tx("kes-withdrawals.find") { one { KesWithdrawalsTable.withdrawalId eq withdrawalId } }

    override suspend fun byKey(merchantId: MerchantId, idempotencyKey: String): KesWithdrawal? =
        database.tx("kes-withdrawals.by-key") {
            one {
                (KesWithdrawalsTable.merchantId eq merchantId.value) and
                    (KesWithdrawalsTable.idempotencyKey eq idempotencyKey)
            }
        }

    override suspend fun open(merchantId: MerchantId): KesWithdrawal? =
        database.tx("kes-withdrawals.open") {
            one {
                (KesWithdrawalsTable.merchantId eq merchantId.value) and
                    (KesWithdrawalsTable.state inList OPEN_STATES)
            }
        }

    override suspend fun recent(merchantId: MerchantId, limit: Int): List<KesWithdrawal> =
        database.tx("kes-withdrawals.recent") {
            KesWithdrawalsTable
                .selectAll()
                .where { KesWithdrawalsTable.merchantId eq merchantId.value }
                .orderBy(
                    KesWithdrawalsTable.createdAt to SortOrder.DESC,
                    KesWithdrawalsTable.withdrawalId to SortOrder.DESC,
                ).limit(limit)
                .map { it.toWithdrawal() }
                .toList()
        }

    override suspend fun move(withdrawal: KesWithdrawal, from: Set<KesWithdrawalState>): Boolean =
        database.tx("kes-withdrawals.move") {
            KesWithdrawalsTable.update({
                (KesWithdrawalsTable.withdrawalId eq withdrawal.withdrawalId) and
                    (KesWithdrawalsTable.state inList from.map { it.name })
            }) { it.write(withdrawal) } > 0
        }

    override suspend fun stale(before: Instant, limit: Int): List<KesWithdrawal> =
        database.tx("kes-withdrawals.stale") {
            KesWithdrawalsTable
                .selectAll()
                .where {
                    (KesWithdrawalsTable.state inList OPEN_STATES) and (KesWithdrawalsTable.updatedAt less before)
                }.orderBy(KesWithdrawalsTable.updatedAt to SortOrder.ASC)
                .limit(limit)
                .map { it.toWithdrawal() }
                .toList()
        }

    override suspend fun totalSince(merchantId: MerchantId, since: Instant): Long =
        database.tx("kes-withdrawals.total-since") {
            val total = KesWithdrawalsTable.amountMinor.sum()
            KesWithdrawalsTable
                .select(total)
                .where {
                    (KesWithdrawalsTable.merchantId eq merchantId.value) and
                        (KesWithdrawalsTable.state notInList NEVER_LEFT) and
                        (KesWithdrawalsTable.createdAt greaterEq since)
                }.single()[total] ?: 0
        }

    /** The first row [where] finds, inside the caller's named transaction. */
    private suspend fun one(where: () -> Op<Boolean>): KesWithdrawal? =
        KesWithdrawalsTable
            .selectAll()
            .where { where() }
            .limit(1)
            .map { it.toWithdrawal() }
            .singleOrNull()

    /** The columns a withdrawal's progress changes. */
    private fun UpdateBuilder<*>.write(withdrawal: KesWithdrawal) {
        this[KesWithdrawalsTable.state] = withdrawal.state.name
        this[KesWithdrawalsTable.failure] = withdrawal.failure?.name
        this[KesWithdrawalsTable.outcome] = withdrawal.outcome
        this[KesWithdrawalsTable.providerReference] = withdrawal.providerReference
        this[KesWithdrawalsTable.secondaryReference] = withdrawal.secondaryReference
        this[KesWithdrawalsTable.receipt] = withdrawal.receipt
        this[KesWithdrawalsTable.updatedAt] = withdrawal.updatedAt
        this[KesWithdrawalsTable.closedAt] = withdrawal.closedAt
    }

    private fun ResultRow.toWithdrawal() =
        KesWithdrawal(
            withdrawalId = this[KesWithdrawalsTable.withdrawalId],
            merchantId = MerchantId(this[KesWithdrawalsTable.merchantId]),
            network = Network.valueOf(this[KesWithdrawalsTable.network]),
            provider = this[KesWithdrawalsTable.provider],
            numberId = this[KesWithdrawalsTable.numberId],
            phone = payer(this[KesWithdrawalsTable.phone]),
            label = this[KesWithdrawalsTable.label],
            amountMinor = this[KesWithdrawalsTable.amountMinor],
            fee =
                this[KesWithdrawalsTable.feeMinor]?.let {
                    PayoutFee(it, this[KesWithdrawalsTable.feeSource] ?: PayoutFee.STAFF_TABLE)
                },
            state = KesWithdrawalState.valueOf(this[KesWithdrawalsTable.state]),
            failure = this[KesWithdrawalsTable.failure]?.let { KesWithdrawalFailure.valueOf(it) },
            outcome = this[KesWithdrawalsTable.outcome],
            idempotencyKey = this[KesWithdrawalsTable.idempotencyKey],
            providerReference = this[KesWithdrawalsTable.providerReference],
            secondaryReference = this[KesWithdrawalsTable.secondaryReference],
            receipt = this[KesWithdrawalsTable.receipt],
            createdAt = this[KesWithdrawalsTable.createdAt],
            updatedAt = this[KesWithdrawalsTable.updatedAt],
            closedAt = this[KesWithdrawalsTable.closedAt],
        )

    private companion object {
        val OPEN_STATES = KesWithdrawalState.OPEN.map { it.name }
        val NEVER_LEFT = listOf(KesWithdrawalState.NOT_SENT.name, KesWithdrawalState.FAILED.name)
    }
}
