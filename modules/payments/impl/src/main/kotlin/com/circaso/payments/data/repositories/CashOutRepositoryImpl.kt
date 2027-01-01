package com.circaso.payments.data.repositories

import com.circaso.infrastructure.api.Database
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PayoutKind
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.data.support.FeeDocuments
import com.circaso.payments.data.tables.Directions
import com.circaso.payments.data.tables.OrderEventsTable
import com.circaso.payments.data.tables.OrdersTable
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutEvent
import com.circaso.payments.domain.models.CashOutPageCursor
import com.circaso.payments.domain.models.CashOutReason
import com.circaso.payments.domain.models.CashOutState
import com.circaso.payments.domain.models.Funding
import com.circaso.payments.domain.models.MissingAtPartner
import com.circaso.payments.domain.models.MoneyAtRisk
import com.circaso.payments.domain.models.MoveSource
import com.circaso.payments.domain.models.PartnerSide
import com.circaso.payments.domain.repositories.CashOutRepository
import com.circaso.shared.Asset
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.UserId
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.r2dbc.andWhere
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.insertIgnore
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.update
import java.math.BigInteger
import java.time.Instant
import java.util.UUID

/**
 * The cash-outs of `payments.orders` and their history. Every read names the direction: a top-up is never one. The
 * unique quote, the unique open place and the unique transfer decide between two callers; everything after the insert
 * is written only to a row that is locked.
 */
class CashOutRepositoryImpl(private val database: Database) : CashOutRepository {
    override suspend fun insert(order: CashOut, nextCheckAt: Instant?): Boolean =
        database.tx("orders.insert") {
            OrdersTable
                .insertIgnore {
                    it[orderId] = order.orderId.value
                    it[quoteId] = order.quoteId
                    it[userId] = order.userId.value
                    it[network] = order.network.name
                    it[partner] = order.partner
                    it[blockchain] = order.blockchain
                    it[tokenAddress] = order.tokenAddress
                    it[assetMinor] = order.pay.amountMinor.longValueExact()
                    it[fiatMinor] = order.receive.amountMinor
                    it[currency] = order.receive.currency
                    it[fees] = FeeDocuments.encode(order.fees)
                    it[destinationKind] = order.destinationKind.name
                    it[destinationMasked] = order.maskedDestination
                    it[userAddress] = order.userAddress
                    it[createdAt] = order.createdAt
                    changing(it, order, nextCheckAt)
                }.insertedCount > 0
        }

    override suspend fun save(order: CashOut, nextCheckAt: Instant?) {
        database.tx("orders.save") {
            OrdersTable.update({ OrdersTable.orderId eq order.orderId.value }) { changing(it, order, nextCheckAt) }
        }
    }

    private fun changing(
        row: UpdateBuilder<*>,
        order: CashOut,
        nextCheckAt: Instant?,
    ) {
        row[OrdersTable.state] = order.state.name
        row[OrdersTable.failureReason] = order.failureReason?.code
        row[OrdersTable.holdsSlot] = order.holdsSlot
        row[OrdersTable.depositAddress] = order.depositAddress
        row[OrdersTable.payBy] = order.payBy
        row[OrdersTable.partnerOrderId] = order.partnerOrderId
        row[OrdersTable.partnerStatus] = order.partnerSide?.status?.name
        row[OrdersTable.partnerRawStatus] = order.partnerSide?.rawStatus
        row[OrdersTable.partnerUpdatedAt] = order.partnerSide?.updatedAt
        row[OrdersTable.partnerMissingSince] = order.missing?.since
        row[OrdersTable.partnerMissingAt] = order.missing?.lastAt
        row[OrdersTable.walletTransferId] = order.funding?.transferId
        row[OrdersTable.fundingTxHash] = order.funding?.txHash
        row[OrdersTable.fundedAt] = order.funding?.at
        row[OrdersTable.payoutReference] = order.payoutReference
        row[OrdersTable.refundTxHash] = order.refundTxHash
        row[OrdersTable.nextCheckAt] = nextCheckAt
        row[OrdersTable.updatedAt] = order.updatedAt
    }

    override suspend fun find(orderId: PaymentOrderId): CashOut? =
        database.tx("orders.find") { one { OrdersTable.orderId eq orderId.value } }

    override suspend fun lock(orderId: PaymentOrderId): CashOut? =
        database.tx("orders.lock") {
            OrdersTable
                .selectAll()
                .where { isCashOut and (OrdersTable.orderId eq orderId.value) }
                .forUpdate(ForUpdateOption.ForUpdate)
                .map { it.toCashOut() }
                .singleOrNull()
        }

    override suspend fun byQuote(quoteId: UUID): CashOut? =
        database.tx("orders.by-quote") { one { OrdersTable.quoteId eq quoteId } }

    override suspend fun byPartnerOrder(
        partner: String,
        network: Network,
        partnerOrderId: String,
    ): CashOut? =
        database.tx("orders.by-partner-order") {
            one {
                (OrdersTable.partner eq partner) and
                    (OrdersTable.network eq network.name) and
                    (OrdersTable.partnerOrderId eq partnerOrderId)
            }
        }

    override suspend fun openOf(userId: UserId): CashOut? =
        database.tx("orders.open-of") {
            one { (OrdersTable.userId eq userId.value) and (OrdersTable.holdsSlot eq true) }
        }

    override suspend fun openIdOf(userId: UserId): PaymentOrderId? =
        database.tx("orders.open-id-of") {
            OrdersTable
                .select(OrdersTable.orderId)
                .where { (OrdersTable.userId eq userId.value) and (OrdersTable.holdsSlot eq true) }
                .map { PaymentOrderId(it[OrdersTable.orderId]) }
                .singleOrNull()
        }

    private suspend fun one(condition: () -> Op<Boolean>): CashOut? =
        OrdersTable
            .selectAll()
            .where(isCashOut and condition())
            .map { it.toCashOut() }
            .singleOrNull()

    override suspend fun ofUser(
        userId: UserId,
        network: Network,
        limit: Int,
        after: CashOutPageCursor?,
    ): List<CashOut> =
        database.tx("orders.of-user") {
            newestFirst((OrdersTable.userId eq userId.value) and (OrdersTable.network eq network.name), limit, after)
        }

    override suspend fun page(
        network: Network,
        states: Set<CashOutState>,
        limit: Int,
        after: CashOutPageCursor?,
    ): List<CashOut> =
        database.tx("orders.page") {
            val there = OrdersTable.network eq network.name
            val wanted = if (states.isEmpty()) there else there and (OrdersTable.state inList states.map { it.name })
            newestFirst(wanted, limit, after)
        }

    private suspend fun newestFirst(
        wanted: Op<Boolean>,
        limit: Int,
        after: CashOutPageCursor?,
    ): List<CashOut> {
        val rows = OrdersTable.selectAll().where(isCashOut and wanted)
        after?.let { cursor ->
            rows.andWhere {
                (OrdersTable.createdAt less cursor.createdAt) or
                    ((OrdersTable.createdAt eq cursor.createdAt) and (OrdersTable.orderId less cursor.orderId))
            }
        }
        return rows
            .orderBy(OrdersTable.createdAt to SortOrder.DESC, OrdersTable.orderId to SortOrder.DESC)
            .limit(limit)
            .map { it.toCashOut() }
            .toList()
    }

    override suspend fun due(now: Instant, limit: Int): List<CashOut> =
        database.tx("orders.due") {
            OrdersTable
                .selectAll()
                .where { isCashOut and (OrdersTable.nextCheckAt lessEq now) }
                .orderBy(OrdersTable.nextCheckAt to SortOrder.ASC)
                .limit(limit)
                .map { it.toCashOut() }
                .toList()
        }

    override suspend fun scheduleCheck(
        orderId: PaymentOrderId,
        state: CashOutState,
        at: Instant?,
    ): Boolean =
        database.tx("orders.schedule-check") {
            OrdersTable.update({ (OrdersTable.orderId eq orderId.value) and (OrdersTable.state eq state.name) }) {
                it[nextCheckAt] = at
            } > 0
        }

    override suspend fun atRisk(network: Network): MoneyAtRisk =
        database.tx("orders.at-risk") {
            val amounts =
                OrdersTable
                    .select(OrdersTable.assetMinor)
                    .where {
                        isCashOut and (OrdersTable.network eq network.name) and
                            (
                                (OrdersTable.state eq CashOutState.REVIEW.name) or
                                    (OrdersTable.fundedAt.isNotNull() and (OrdersTable.state inList UNFINISHED))
                            )
                    }.map { BigInteger.valueOf(it[OrdersTable.assetMinor]) }
                    .toList()
            MoneyAtRisk(amounts.size, Money(amounts.fold(BigInteger.ZERO, BigInteger::add), Asset.USDC))
        }

    override suspend fun addEvent(event: CashOutEvent) {
        database.tx("order-events.insert") {
            OrderEventsTable.insert {
                it[eventId] = event.eventId
                it[orderId] = event.orderId.value
                it[fromState] = event.from?.name
                it[toState] = event.to.name
                it[partnerStatus] = event.partnerStatus
                it[reason] = event.reason?.code
                it[movedBy] = event.source.name
                it[at] = event.at
            }
        }
    }

    override suspend fun events(orderId: PaymentOrderId): List<CashOutEvent> =
        database.tx("order-events.of-order") {
            OrderEventsTable
                .selectAll()
                .where { OrderEventsTable.orderId eq orderId.value }
                .orderBy(OrderEventsTable.eventId to SortOrder.ASC)
                .map { it.toEvent() }
                .toList()
        }

    private fun ResultRow.toEvent() =
        CashOutEvent(
            eventId = this[OrderEventsTable.eventId],
            orderId = PaymentOrderId(this[OrderEventsTable.orderId]),
            from = this[OrderEventsTable.fromState]?.let(CashOutState::valueOf),
            to = CashOutState.valueOf(this[OrderEventsTable.toState]),
            partnerStatus = this[OrderEventsTable.partnerStatus],
            reason = this[OrderEventsTable.reason]?.let(CashOutReason::of),
            source = MoveSource.valueOf(this[OrderEventsTable.movedBy]),
            at = this[OrderEventsTable.at],
        )

    private fun ResultRow.toCashOut() =
        CashOut(
            orderId = PaymentOrderId(this[OrdersTable.orderId]),
            quoteId = this[OrdersTable.quoteId],
            userId = UserId(this[OrdersTable.userId]),
            network = Network.valueOf(this[OrdersTable.network]),
            partner = this[OrdersTable.partner],
            state = CashOutState.valueOf(this[OrdersTable.state]),
            failureReason = this[OrdersTable.failureReason]?.let(CashOutReason::of),
            holdsSlot = this[OrdersTable.holdsSlot],
            blockchain = this[OrdersTable.blockchain],
            tokenAddress = this[OrdersTable.tokenAddress],
            pay = Money(this[OrdersTable.assetMinor], Asset.USDC),
            receive = FiatAmount(this[OrdersTable.fiatMinor], this[OrdersTable.currency]),
            fees = FeeDocuments.decode(this[OrdersTable.fees]),
            destinationKind = PayoutKind.valueOf(this[OrdersTable.destinationKind]),
            maskedDestination = this[OrdersTable.destinationMasked],
            userAddress = this[OrdersTable.userAddress],
            depositAddress = this[OrdersTable.depositAddress],
            payBy = this[OrdersTable.payBy],
            partnerSide = partnerSide(),
            partnerOrderId = this[OrdersTable.partnerOrderId],
            missing = missing(),
            funding = funding(),
            payoutReference = this[OrdersTable.payoutReference],
            refundTxHash = this[OrdersTable.refundTxHash],
            createdAt = this[OrdersTable.createdAt],
            updatedAt = this[OrdersTable.updatedAt],
        )

    private fun ResultRow.partnerSide(): PartnerSide? {
        val status = this[OrdersTable.partnerStatus] ?: return null
        return PartnerSide(
            orderId = this[OrdersTable.partnerOrderId] ?: return null,
            status = PartnerOrderStatus.valueOf(status),
            rawStatus = this[OrdersTable.partnerRawStatus] ?: return null,
            updatedAt = this[OrdersTable.partnerUpdatedAt] ?: return null,
        )
    }

    private fun ResultRow.missing(): MissingAtPartner? {
        return MissingAtPartner(
            since = this[OrdersTable.partnerMissingSince] ?: return null,
            lastAt = this[OrdersTable.partnerMissingAt] ?: return null,
        )
    }

    private fun ResultRow.funding(): Funding? {
        return Funding(
            transferId = this[OrdersTable.walletTransferId] ?: return null,
            txHash = this[OrdersTable.fundingTxHash] ?: return null,
            at = this[OrdersTable.fundedAt] ?: return null,
        )
    }

    private companion object {
        val isCashOut: Op<Boolean> = OrdersTable.direction eq Directions.CASH_OUT
        val UNFINISHED = CashOutState.entries.filterNot { it.isFinal }.map { it.name }
    }
}
