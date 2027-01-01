package com.circaso.ramp.data.cache

import com.circaso.infrastructure.api.Database
import com.circaso.infrastructure.api.RedisScope
import com.circaso.payments.api.CashOutOrder
import com.circaso.payments.api.PartnerKycState
import com.circaso.payments.api.TopUpView
import com.circaso.ramp.api.KycUpdatedFrame
import com.circaso.ramp.api.OrderUpdatedFrame
import com.circaso.ramp.api.PartnerKycUpdatedFrame
import com.circaso.ramp.api.RampFrames
import com.circaso.ramp.api.RampOrderId
import com.circaso.ramp.data.tables.RealtimeTable
import com.circaso.ramp.domain.models.Direction
import com.circaso.ramp.domain.models.KycView
import com.circaso.ramp.domain.models.Order
import com.circaso.ramp.domain.ports.FrameSender
import com.circaso.ramp.domain.ports.LoggedFrame
import com.circaso.ramp.domain.ports.RealtimeLog
import com.circaso.ramp.domain.support.Amounts
import com.circaso.shared.CircasoJson
import com.circaso.shared.Network
import com.circaso.shared.Realtime
import com.circaso.shared.RealtimeEnvelope
import com.circaso.shared.UserId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * The user gets `ramp/order.updated` and `ramp/kyc.updated` at their next `seq` (`rmp:seq:{userId}`), kept for 7 days
 * in `ramp.realtime`,
 * then the gateway delivers it (socket, or push where it words one). It works the same from the ops process, which
 * completes an order: the sequence and the kept frame are shared, and delivery crosses to the app's node over Redis,
 * as a staff reply to a ticket does. A failure is logged and dropped: the frame is a doorbell, and the phone reads
 * the order over HTTP.
 */
class RealtimeFramesImpl(
    private val redis: RedisScope,
    private val database: Database,
    private val realtime: Realtime,
    private val clock: Clock,
) : FrameSender,
    RealtimeLog {
    private val log = LoggerFactory.getLogger(RealtimeFramesImpl::class.java)

    override suspend fun orderUpdated(order: Order) =
        send(order.userId, order.state.name) { seq, at -> order.toEnvelope(seq, at) }

    override suspend fun saleUpdated(sale: CashOutOrder) =
        send(sale.userId, sale.state) { seq, at -> sale.toEnvelope(seq, at) }

    override suspend fun purchaseUpdated(purchase: TopUpView, isDidYouPay: Boolean) =
        send(purchase.userId, purchase.state) { seq, at -> purchase.toEnvelope(seq, at, isDidYouPay) }

    override suspend fun partnerKycUpdated(
        userId: UserId,
        network: Network,
        state: PartnerKycState,
    ) = send(userId, state.name) { seq, at ->
        RealtimeEnvelope.of(
            RampFrames.MODULE,
            RampFrames.PARTNER_KYC_UPDATED,
            seq,
            PartnerKycUpdatedFrame(network.name, state.name),
            PartnerKycUpdatedFrame.serializer(),
            at,
        )
    }

    private suspend fun send(
        userId: UserId,
        state: String,
        envelopeAt: (Long, Instant) -> RealtimeEnvelope,
    ) {
        try {
            val seq = redis.incrementRenewing("seq:$userId", SEQ_TTL)
            val sentAt = clock.instant()
            val envelope = envelopeAt(seq, sentAt)
            database.tx("realtime.keep") {
                RealtimeTable.insert {
                    it[RealtimeTable.userId] = userId.value
                    it[this.seq] = seq
                    it[frame] = CircasoJson.encodeToString(RealtimeEnvelope.serializer(), envelope)
                    it[this.sentAt] = sentAt
                }
            }
            realtime.deliver(userId, envelope)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("ramp frame not sent: state={} error={}", state, e.javaClass.simpleName)
        }
    }

    /**
     * `ramp/kyc.updated`: the user's verification on [network] as the app shows it. Never the check's link, the
     * provider's words or anything personal.
     */
    override suspend fun kycUpdated(
        userId: UserId,
        network: Network,
        view: KycView,
    ) {
        try {
            val seq = redis.incrementRenewing("seq:$userId", SEQ_TTL)
            val sentAt = clock.instant()
            val frame =
                KycUpdatedFrame(
                    network = network.name,
                    status = view.state.name,
                    required = view.required,
                    canStart = view.canStart,
                    reason = view.reason?.code,
                    retryAt = view.retryAt?.toString(),
                    submitted = view.submitted,
                )
            val envelope =
                RealtimeEnvelope.of(
                    RampFrames.MODULE,
                    RampFrames.KYC_UPDATED,
                    seq,
                    frame,
                    KycUpdatedFrame.serializer(),
                    sentAt,
                )
            database.tx("realtime.keep-kyc") {
                RealtimeTable.insert {
                    it[RealtimeTable.userId] = userId.value
                    it[this.seq] = seq
                    it[RealtimeTable.frame] = CircasoJson.encodeToString(RealtimeEnvelope.serializer(), envelope)
                    it[this.sentAt] = sentAt
                }
            }
            realtime.deliver(userId, envelope)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("ramp frame not sent: kyc={} error={}", view.state, e.javaClass.simpleName)
        }
    }

    override suspend fun since(
        userId: UserId,
        seq: Long,
        limit: Int,
    ): List<LoggedFrame> =
        database.tx("realtime.since") {
            RealtimeTable
                .selectAll()
                .where { (RealtimeTable.userId eq userId.value) and (RealtimeTable.seq greater seq) }
                .orderBy(RealtimeTable.seq to SortOrder.ASC)
                .limit(limit)
                .map { LoggedFrame(it[RealtimeTable.seq], it[RealtimeTable.frame]) }
                .toList()
        }

    override suspend fun latest(userId: UserId): Long? = redis.get("seq:$userId")?.toLongOrNull()

    private companion object {
        val SEQ_TTL: Duration = Duration.ofDays(8)
    }
}

/** The `order.updated` envelope for [this] order at [seq]. */
internal fun Order.toEnvelope(seq: Long, ts: Instant): RealtimeEnvelope =
    RealtimeEnvelope.of(
        RampFrames.MODULE,
        RampFrames.ORDER_UPDATED,
        seq,
        OrderUpdatedFrame(
            orderId = orderId,
            direction = direction.name,
            state = state.name,
            blockchain = blockchain,
            // A sale is paid in USDC and received in shillings; a purchase the other way round.
            pay = if (direction == Direction.OFF_RAMP) Amounts.usdc(assetMinor) else Amounts.fiat(fiat),
            receive = if (direction == Direction.OFF_RAMP) Amounts.fiat(fiat) else Amounts.usdc(assetMinor),
            failureReason = failureReason,
        ),
        OrderUpdatedFrame.serializer(),
        ts,
    )

/** The same for a sale through a payment partner, which has no merchant to name either. */
internal fun CashOutOrder.toEnvelope(seq: Long, ts: Instant): RealtimeEnvelope =
    RealtimeEnvelope.of(
        RampFrames.MODULE,
        RampFrames.ORDER_UPDATED,
        seq,
        OrderUpdatedFrame(
            orderId = RampOrderId(orderId),
            direction = Direction.OFF_RAMP.name,
            state = state,
            blockchain = blockchain,
            pay = Amounts.usdc(pay.amountMinor.longValueExact()),
            receive = Amounts.fiat(receive),
            failureReason = failureReason,
        ),
        OrderUpdatedFrame.serializer(),
        ts,
    )

/** And for a purchase through one. */
internal fun TopUpView.toEnvelope(
    seq: Long,
    ts: Instant,
    isDidYouPay: Boolean,
): RealtimeEnvelope =
    RealtimeEnvelope.of(
        RampFrames.MODULE,
        RampFrames.ORDER_UPDATED,
        seq,
        OrderUpdatedFrame(
            orderId = RampOrderId(orderId),
            direction = Direction.ON_RAMP.name,
            state = state,
            blockchain = blockchain,
            pay = Amounts.fiat(pay),
            receive = Amounts.usdc(receive.amountMinor.longValueExact()),
            failureReason = failureReason,
            route = OrderUpdatedFrame.PARTNER,
            reminder = OrderUpdatedFrame.DID_YOU_PAY.takeIf { isDidYouPay },
        ),
        OrderUpdatedFrame.serializer(),
        ts,
    )

/**
 * `ramp.purge-expired`: deletes expired quotes and portal sessions, and keeps the daily partitions of `realtime` and
 * `outbox` rolling.
 */
class RampExpiry(private val database: Database) {
    suspend fun run(): Int =
        EXPIRING.sumOf { database.purgeExpired(it) } +
            PARTITIONED.sumOf { database.maintainDailyPartitions(it, RETENTION).count }

    private companion object {
        val EXPIRING = listOf("quotes", "merchant_sessions")
        val PARTITIONED = listOf("realtime", "outbox")
        val RETENTION: Duration = Duration.ofDays(7)
    }
}
