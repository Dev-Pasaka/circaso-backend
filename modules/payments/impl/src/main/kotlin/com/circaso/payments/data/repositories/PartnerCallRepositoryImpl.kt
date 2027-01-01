package com.circaso.payments.data.repositories

import com.circaso.infrastructure.api.Database
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.data.tables.PartnerCallsTable
import com.circaso.payments.domain.models.CallCursor
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CallOutcome
import com.circaso.payments.domain.models.CallSettlement
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.domain.models.PartnerCallKey
import com.circaso.payments.domain.repositories.PartnerCallRepository
import com.circaso.shared.Network
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.r2dbc.andWhere
import org.jetbrains.exposed.v1.r2dbc.insertIgnore
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.update
import org.jetbrains.exposed.v1.r2dbc.updateReturning
import java.time.Instant
import java.util.UUID

/**
 * `payments.partner_calls`. The unique `(order_id, kind, attempt)` settles who may send; every later write names the
 * open outcomes in its `WHERE`, so a late answer never overwrites how a call was settled.
 */
class PartnerCallRepositoryImpl(private val database: Database) : PartnerCallRepository {
    override suspend fun claim(call: PartnerCall): Boolean =
        database.tx("partner-calls.insert") {
            PartnerCallsTable
                .insertIgnore {
                    it[callId] = call.callId
                    it[orderId] = call.key.orderId.value
                    it[kind] = call.key.kind.name
                    it[attempt] = call.key.attempt
                    it[partner] = call.key.partner
                    it[network] = call.key.network.name
                    it[partnerOrderId] = call.key.partnerOrderId
                    it[outcome] = call.outcome.name
                    it[claimedAt] = call.claimedAt
                    it[firstClaimedAt] = call.firstClaimedAt
                }.insertedCount > 0
        }

    /** The row gets a new `call_id`, so nothing still holding the old one can write to the new attempt. */
    override suspend fun reclaimUnsent(call: PartnerCall): Boolean =
        database.tx("partner-calls.reclaim") {
            PartnerCallsTable.update({
                (PartnerCallsTable.orderId eq call.key.orderId.value) and
                    (PartnerCallsTable.kind eq call.key.kind.name) and
                    (PartnerCallsTable.attempt eq call.key.attempt) and
                    (PartnerCallsTable.partner eq call.key.partner) and
                    (PartnerCallsTable.network eq call.key.network.name) and
                    (PartnerCallsTable.partnerOrderId eq call.key.partnerOrderId) and
                    (PartnerCallsTable.outcome eq CallOutcome.NOT_SENT.name)
            }) {
                it[callId] = call.callId
                it[outcome] = call.outcome.name
                it[reason] = null
                it[lookups] = 0
                it[claimedAt] = call.claimedAt
                it[settledAt] = null
            } > 0
        }

    override suspend fun find(
        orderId: PaymentOrderId,
        kind: CallKind,
        attempt: Int,
    ): PartnerCall? =
        database.tx("partner-calls.find") {
            PartnerCallsTable
                .selectAll()
                .where {
                    (PartnerCallsTable.orderId eq orderId.value) and
                        (PartnerCallsTable.kind eq kind.name) and
                        (PartnerCallsTable.attempt eq attempt)
                }.map { it.toCall() }
                .singleOrNull()
        }

    override suspend fun ofOrder(orderId: PaymentOrderId): List<PartnerCall> =
        database.tx("partner-calls.of-order") {
            PartnerCallsTable
                .selectAll()
                .where { PartnerCallsTable.orderId eq orderId.value }
                .map { it[PartnerCallsTable.firstClaimedAt] to it.toCall() }
                .toList()
                // Two in one instant are in the order they can only be made in.
                .sortedWith(compareBy({ it.first }, { it.second.key.kind }, { it.second.key.attempt }))
                .map { it.second }
        }

    override suspend fun settle(callId: UUID, settlement: CallSettlement): Boolean =
        database.tx("partner-calls.settle") {
            PartnerCallsTable.update({ openCall(callId) }) {
                it[outcome] = settlement.outcome.name
                settlement.reason?.let { why -> it[reason] = why.name }
                it[settledAt] = settlement.settledAt
                settlement.partnerOrderId?.let { id -> it[partnerOrderId] = id }
            } > 0
        }

    override suspend fun countLookup(callId: UUID): Int? =
        database.tx("partner-calls.count-lookup") {
            PartnerCallsTable
                .updateReturning(where = { openCall(callId) }) { it[lookups] = lookups + 1 }
                .map { it[PartnerCallsTable.lookups] }
                .singleOrNull()
        }

    override suspend fun unsettled(
        sendingBefore: Instant,
        after: CallCursor?,
        limit: Int,
    ): List<PartnerCall> =
        database.tx("partner-calls.unsettled") {
            val rows =
                PartnerCallsTable
                    .selectAll()
                    .where {
                        (PartnerCallsTable.outcome inList OPEN) and
                            (PartnerCallsTable.kind inList CASH_OUTS) and
                            (
                                (PartnerCallsTable.outcome eq CallOutcome.UNKNOWN.name) or
                                    (PartnerCallsTable.claimedAt less sendingBefore)
                            )
                    }
            after?.let { cursor ->
                rows.andWhere {
                    (PartnerCallsTable.claimedAt greater cursor.at) or
                        (
                            (PartnerCallsTable.claimedAt eq cursor.at) and
                                (PartnerCallsTable.callId greater cursor.callId)
                        )
                }
            }
            rows
                .orderBy(PartnerCallsTable.claimedAt to SortOrder.ASC, PartnerCallsTable.callId to SortOrder.ASC)
                .limit(limit)
                .map { it.toCall() }
                .toList()
        }

    override suspend fun unsentConfirms(
        firstClaimedBefore: Instant,
        after: CallCursor?,
        limit: Int,
    ): List<PartnerCall> =
        database.tx("partner-calls.unsent-confirms") {
            val rows =
                PartnerCallsTable
                    .selectAll()
                    .where {
                        (PartnerCallsTable.kind eq CallKind.CONFIRM_DEPOSIT.name) and
                            (PartnerCallsTable.outcome eq CallOutcome.NOT_SENT.name) and
                            (PartnerCallsTable.firstClaimedAt less firstClaimedBefore)
                    }
            after?.let { cursor ->
                rows.andWhere {
                    (PartnerCallsTable.firstClaimedAt greater cursor.at) or
                        (
                            (PartnerCallsTable.firstClaimedAt eq cursor.at) and
                                (PartnerCallsTable.callId greater cursor.callId)
                        )
                }
            }
            rows
                .orderBy(PartnerCallsTable.firstClaimedAt to SortOrder.ASC, PartnerCallsTable.callId to SortOrder.ASC)
                .limit(limit)
                .map { it.toCall() }
                .toList()
        }

    private fun openCall(callId: UUID) =
        (PartnerCallsTable.callId eq callId) and (PartnerCallsTable.outcome inList OPEN)

    private fun ResultRow.toCall(): PartnerCall =
        PartnerCall(
            callId = this[PartnerCallsTable.callId],
            key =
                PartnerCallKey(
                    orderId = PaymentOrderId(this[PartnerCallsTable.orderId]),
                    kind = CallKind.valueOf(this[PartnerCallsTable.kind]),
                    partner = this[PartnerCallsTable.partner],
                    network = Network.valueOf(this[PartnerCallsTable.network]),
                    partnerOrderId = this[PartnerCallsTable.partnerOrderId],
                    attempt = this[PartnerCallsTable.attempt],
                ),
            outcome = CallOutcome.valueOf(this[PartnerCallsTable.outcome]),
            reason = this[PartnerCallsTable.reason]?.let(PartnerRefusal::valueOf),
            lookups = this[PartnerCallsTable.lookups],
            claimedAt = this[PartnerCallsTable.claimedAt],
            firstClaimedAt = this[PartnerCallsTable.firstClaimedAt],
            settledAt = this[PartnerCallsTable.settledAt],
        )

    private companion object {
        val OPEN = CallOutcome.entries.filterNot { it.isSettled }.map { it.name }

        /** A top-up's are settled by `payments.top-ups`, which reads its order anyway. */
        val CASH_OUTS = CallKind.entries.filterNot { it.isTopUp }.map { it.name }
    }
}
