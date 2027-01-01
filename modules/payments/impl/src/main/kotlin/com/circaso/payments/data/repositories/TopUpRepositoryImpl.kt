package com.circaso.payments.data.repositories

import com.circaso.infrastructure.api.Database
import com.circaso.infrastructure.api.DatabaseException
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PayoutKind
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.data.support.FeeDocuments
import com.circaso.payments.data.tables.Directions
import com.circaso.payments.data.tables.OrderEventsTable
import com.circaso.payments.data.tables.OrdersTable
import com.circaso.payments.domain.models.CashOutPageCursor
import com.circaso.payments.domain.models.MissingAtPartner
import com.circaso.payments.domain.models.MoveSource
import com.circaso.payments.domain.models.PartnerSide
import com.circaso.payments.domain.models.PromptSeen
import com.circaso.payments.domain.models.ShillingsAtRisk
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.models.TopUpEvent
import com.circaso.payments.domain.models.TopUpReason
import com.circaso.payments.domain.models.TopUpState
import com.circaso.payments.domain.models.WalletDeposit
import com.circaso.payments.domain.repositories.DepositTaken
import com.circaso.payments.domain.repositories.TopUpRepository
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
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.r2dbc.andWhere
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.insertIgnore
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.update
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The top-ups of `payments.orders` and their history. They share the table with cash-outs, so that one open order a
 * person is one unique index, and every read here names the direction. After the insert only a locked row is written.
 */
class TopUpRepositoryImpl(private val database: Database) : TopUpRepository {
    override suspend fun insert(order: TopUp, nextCheckAt: Instant?): Boolean =
        database.tx("top-ups.insert") {
            OrdersTable
                .insertIgnore {
                    it[orderId] = order.orderId.value
                    it[direction] = Directions.TOP_UP
                    it[quoteId] = order.quoteId
                    it[userId] = order.userId.value
                    it[network] = order.network.name
                    it[partner] = order.partner
                    it[blockchain] = order.blockchain
                    it[tokenAddress] = order.tokenAddress
                    it[assetMinor] = order.receive.amountMinor.longValueExact()
                    it[fiatMinor] = order.pay.amountMinor
                    it[currency] = order.pay.currency
                    it[fees] = FeeDocuments.encode(order.fees)
                    it[destinationKind] = PayoutKind.MOBILE_MONEY.name
                    it[destinationMasked] = order.maskedPayer
                    it[userAddress] = order.walletAddress
                    it[createdAt] = order.createdAt
                    changing(it, order, nextCheckAt)
                }.insertedCount > 0
        }

    override suspend fun save(order: TopUp, nextCheckAt: Instant?) {
        try {
            database.tx("top-ups.save") {
                OrdersTable.update({ OrdersTable.orderId eq order.orderId.value }) { changing(it, order, nextCheckAt) }
            }
        } catch (e: DatabaseException) {
            val isTaken = e.isUniqueViolation && e.constraint == OrdersTable.WALLET_DEPOSIT_KEY
            throw if (isTaken) DepositTaken(order.orderId) else e
        }
    }

    private fun changing(
        row: UpdateBuilder<*>,
        order: TopUp,
        nextCheckAt: Instant?,
    ) {
        row[OrdersTable.state] = order.state.name
        row[OrdersTable.failureReason] = order.failureReason?.code
        row[OrdersTable.holdsSlot] = order.holdsSlot
        row[OrdersTable.payBy] = order.expiresAt
        row[OrdersTable.partnerOrderId] = order.partnerOrderId
        row[OrdersTable.partnerStatus] = order.partnerSide?.status?.name
        row[OrdersTable.partnerRawStatus] = order.partnerSide?.rawStatus
        row[OrdersTable.partnerUpdatedAt] = order.partnerSide?.updatedAt
        row[OrdersTable.partnerMissingSince] = order.missing?.since
        row[OrdersTable.partnerMissingAt] = order.missing?.lastAt
        row[OrdersTable.promptAttempts] = order.prompt?.attempts
        row[OrdersTable.promptMost] = order.prompt?.most
        row[OrdersTable.promptOpen] = order.prompt?.isOpen
        row[OrdersTable.promptExecuted] = order.prompt?.isExecuted
        row[OrdersTable.promptNextAt] = order.prompt?.nextAt
        row[OrdersTable.promptTimeoutMs] = order.prompt?.timeout?.toMillis()
        row[OrdersTable.promptedAt] = order.promptedAt
        row[OrdersTable.noneWentAt] = order.noneWentAt
        row[OrdersTable.saidPaidAt] = order.saidPaidAt
        row[OrdersTable.remindedAt] = order.remindedAt
        row[OrdersTable.moneySeenAt] = order.moneySeenAt
        row[OrdersTable.mpesaCode] = order.mpesaCode
        row[OrdersTable.payoutTxHash] = order.payoutTxHash
        row[OrdersTable.walletDepositId] = order.deposit?.depositId
        row[OrdersTable.walletDepositAt] = order.deposit?.at
        row[OrdersTable.stateSince] = order.stateSince
        row[OrdersTable.nextCheckAt] = nextCheckAt
        row[OrdersTable.updatedAt] = order.updatedAt
    }

    override suspend fun find(orderId: PaymentOrderId): TopUp? =
        database.tx("top-ups.find") { one { OrdersTable.orderId eq orderId.value } }

    override suspend fun lock(orderId: PaymentOrderId): TopUp? =
        database.tx("top-ups.lock") {
            OrdersTable
                .selectAll()
                .where { isTopUp and (OrdersTable.orderId eq orderId.value) }
                .forUpdate(ForUpdateOption.ForUpdate)
                .map { it.toTopUp() }
                .singleOrNull()
        }

    override suspend fun byQuote(quoteId: UUID): TopUp? =
        database.tx("top-ups.by-quote") { one { OrdersTable.quoteId eq quoteId } }

    override suspend fun byPartnerOrder(
        partner: String,
        network: Network,
        partnerOrderId: String,
    ): TopUp? =
        database.tx("top-ups.by-partner-order") {
            one {
                (OrdersTable.partner eq partner) and
                    (OrdersTable.network eq network.name) and
                    (OrdersTable.partnerOrderId eq partnerOrderId)
            }
        }

    private suspend fun one(condition: () -> Op<Boolean>): TopUp? =
        OrdersTable
            .selectAll()
            .where(isTopUp and condition())
            .map { it.toTopUp() }
            .singleOrNull()

    override suspend fun ofUser(
        userId: UserId,
        network: Network,
        limit: Int,
        after: CashOutPageCursor?,
    ): List<TopUp> =
        database.tx("top-ups.of-user") {
            newestFirst((OrdersTable.userId eq userId.value) and (OrdersTable.network eq network.name), limit, after)
        }

    override suspend fun page(
        network: Network,
        states: Set<TopUpState>,
        isSaidPaid: Boolean,
        limit: Int,
        after: CashOutPageCursor?,
    ): List<TopUp> =
        database.tx("top-ups.page") {
            val there = OrdersTable.network eq network.name
            val wanted = if (states.isEmpty()) there else there and (OrdersTable.state inList states.map { it.name })
            newestFirst(if (isSaidPaid) wanted and isUnsettled else wanted, limit, after)
        }

    private suspend fun newestFirst(
        wanted: Op<Boolean>,
        limit: Int,
        after: CashOutPageCursor?,
    ): List<TopUp> {
        val rows = OrdersTable.selectAll().where(isTopUp and wanted)
        after?.let { cursor ->
            rows.andWhere {
                (OrdersTable.createdAt less cursor.createdAt) or
                    ((OrdersTable.createdAt eq cursor.createdAt) and (OrdersTable.orderId less cursor.orderId))
            }
        }
        return rows
            .orderBy(OrdersTable.createdAt to SortOrder.DESC, OrdersTable.orderId to SortOrder.DESC)
            .limit(limit)
            .map { it.toTopUp() }
            .toList()
    }

    override suspend fun due(now: Instant, limit: Int): List<TopUp> =
        database.tx("top-ups.due") {
            OrdersTable
                .selectAll()
                .where { isTopUp and (OrdersTable.nextCheckAt lessEq now) }
                .orderBy(OrdersTable.nextCheckAt to SortOrder.ASC)
                .limit(limit)
                .map { it.toTopUp() }
                .toList()
        }

    override suspend fun scheduleCheck(
        orderId: PaymentOrderId,
        state: TopUpState,
        at: Instant?,
    ): Boolean =
        database.tx("top-ups.schedule-check") {
            OrdersTable.update({ (OrdersTable.orderId eq orderId.value) and (OrdersTable.state eq state.name) }) {
                it[nextCheckAt] = at
            } > 0
        }

    override suspend fun atRisk(network: Network): ShillingsAtRisk =
        database.tx("top-ups.at-risk") {
            val amounts =
                OrdersTable
                    .select(OrdersTable.fiatMinor)
                    .where {
                        isTopUp and (OrdersTable.network eq network.name) and
                            (OrdersTable.state inList WITH_THE_PARTNER)
                    }.map { it[OrdersTable.fiatMinor] }
                    .toList()
            ShillingsAtRisk(amounts.size, FiatAmount(amounts.sum(), SHILLINGS))
        }

    override suspend fun addEvent(event: TopUpEvent) {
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

    override suspend fun events(orderId: PaymentOrderId): List<TopUpEvent> =
        database.tx("order-events.of-order") {
            OrderEventsTable
                .selectAll()
                .where { OrderEventsTable.orderId eq orderId.value }
                .orderBy(OrderEventsTable.eventId to SortOrder.ASC)
                .map { it.toEvent() }
                .toList()
        }

    private fun ResultRow.toEvent() =
        TopUpEvent(
            eventId = this[OrderEventsTable.eventId],
            orderId = PaymentOrderId(this[OrderEventsTable.orderId]),
            from = this[OrderEventsTable.fromState]?.let(TopUpState::valueOf),
            to = TopUpState.valueOf(this[OrderEventsTable.toState]),
            partnerStatus = this[OrderEventsTable.partnerStatus],
            reason = this[OrderEventsTable.reason]?.let(TopUpReason::of),
            source = MoveSource.valueOf(this[OrderEventsTable.movedBy]),
            at = this[OrderEventsTable.at],
        )

    private fun ResultRow.toTopUp() =
        TopUp(
            orderId = PaymentOrderId(this[OrdersTable.orderId]),
            quoteId = this[OrdersTable.quoteId],
            userId = UserId(this[OrdersTable.userId]),
            network = Network.valueOf(this[OrdersTable.network]),
            partner = this[OrdersTable.partner],
            state = TopUpState.valueOf(this[OrdersTable.state]),
            failureReason = this[OrdersTable.failureReason]?.let(TopUpReason::of),
            holdsSlot = this[OrdersTable.holdsSlot],
            blockchain = this[OrdersTable.blockchain],
            tokenAddress = this[OrdersTable.tokenAddress],
            pay = FiatAmount(this[OrdersTable.fiatMinor], this[OrdersTable.currency]),
            receive = Money(this[OrdersTable.assetMinor], Asset.USDC),
            fees = FeeDocuments.decode(this[OrdersTable.fees]),
            maskedPayer = this[OrdersTable.destinationMasked],
            walletAddress = this[OrdersTable.userAddress],
            expiresAt = this[OrdersTable.payBy],
            partnerSide = partnerSide(),
            partnerOrderId = this[OrdersTable.partnerOrderId],
            missing = missing(),
            prompt = prompt(),
            promptedAt = this[OrdersTable.promptedAt],
            noneWentAt = this[OrdersTable.noneWentAt],
            saidPaidAt = this[OrdersTable.saidPaidAt],
            remindedAt = this[OrdersTable.remindedAt],
            moneySeenAt = this[OrdersTable.moneySeenAt],
            mpesaCode = this[OrdersTable.mpesaCode],
            payoutTxHash = this[OrdersTable.payoutTxHash],
            deposit = deposit(),
            stateSince = checkNotNull(this[OrdersTable.stateSince]) { "A top-up always has it" },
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

    private fun ResultRow.prompt(): PromptSeen? {
        return PromptSeen(
            attempts = this[OrdersTable.promptAttempts],
            most = this[OrdersTable.promptMost],
            isOpen = this[OrdersTable.promptOpen] ?: return null,
            isExecuted = this[OrdersTable.promptExecuted],
            nextAt = this[OrdersTable.promptNextAt],
            timeout = this[OrdersTable.promptTimeoutMs]?.let(Duration::ofMillis),
        )
    }

    private fun ResultRow.deposit(): WalletDeposit? {
        return WalletDeposit(
            depositId = this[OrdersTable.walletDepositId] ?: return null,
            at = this[OrdersTable.walletDepositAt] ?: return null,
        )
    }

    private companion object {
        val isTopUp: Op<Boolean> = OrdersTable.direction eq Directions.TOP_UP
        const val SHILLINGS = "KES"

        /** Written as `orders_said_paid_idx` has it, or PostgreSQL wouldn't use it. */
        val isUnsettled: Op<Boolean> =
            (OrdersTable.saidPaidAt.isNotNull() or OrdersTable.mpesaCode.isNotNull()) and
                (OrdersTable.state notInList listOf(TopUpState.COMPLETED.name, TopUpState.REFUNDED.name))
        val WITH_THE_PARTNER =
            listOf(TopUpState.PAID, TopUpState.DELAYED, TopUpState.REFUNDING, TopUpState.REVIEW).map { it.name }
    }
}
