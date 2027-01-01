package com.circaso.payments.domain.support

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.PaymentPartners
import com.circaso.integrations.api.TopUpOrder
import com.circaso.integrations.api.TopUpPartner
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CallOutcome
import com.circaso.payments.domain.models.MoveSource
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.domain.models.PartnerCallKey
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.models.TopUpReason
import com.circaso.payments.domain.models.TopUpState
import com.circaso.payments.domain.models.WalletDeposit
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.ports.TopUpAlert
import com.circaso.payments.domain.repositories.DepositTaken
import com.circaso.shared.Asset
import com.circaso.shared.Resource
import com.circaso.wallet.api.Wallets
import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/** [isRead]: the partner was asked just now and answered. [retryAt]: it asked not to be called again before then. */
class TopUpLook(val order: TopUp, val isRead: Boolean, val retryAt: Instant? = null)

/**
 * Takes a top-up as far as it can go now, whoever rang: the partner's webhook, the job, staff, or the person before
 * they do something. What happened is only ever read from the partner, and that the USDC came from our wallet. It sends
 * one kind of request by itself, the cancellation of an order that isn't what the person accepted, and that once.
 * Everything that asks for the person's money waits for the person.
 */
class TopUpDriver(
    private val flow: TopUpFlow,
    private val partners: PaymentPartners,
    private val calls: PartnerCalls,
    private val wallets: Wallets,
    private val alerts: PaymentAlerts,
    private val said: OrderAlerts,
    private val clock: Clock,
) {
    suspend fun advance(order: TopUp): TopUpLook {
        if (order.isOver) return TopUpLook(order, isRead = false)
        val partner = partners.named(order.partner)?.topUps ?: return TopUpLook(order, isRead = false)
        val look = if (order.partnerOrderId == null) unmade(order, partner) else made(order, partner)
        return TopUpLook(received(look.order), look.isRead, look.retryAt)
    }

    // ---- while nobody knows whether the partner made it ------------------------------------------------------------

    private suspend fun unmade(order: TopUp, partner: TopUpPartner): TopUpLook {
        val call = calls.of(order.orderId).firstOrNull { it.key.kind == CallKind.CREATE_TOP_UP }
        return when (call?.outcome) {
            null -> {
                val isOld = isPast(order.createdAt, PATIENCE_TO_START)
                TopUpLook(if (isOld) neverStarted(order) else order, isRead = false)
            }

            CallOutcome.NOT_SENT, CallOutcome.REFUSED -> {
                TopUpLook(neverStarted(order), isRead = false)
            }

            CallOutcome.SENDING -> {
                // Its sender may still be there, and is the one to hear whether the price was kept.
                if (isPast(call.claimedAt, SENDING_GRACE)) find(order, call, partner) else TopUpLook(order, false)
            }

            CallOutcome.UNKNOWN, CallOutcome.ACCEPTED, CallOutcome.ABSENT, CallOutcome.NEEDS_STAFF -> {
                find(order, call, partner)
            }
        }
    }

    /** The partner has nothing of it. */
    suspend fun neverStarted(order: TopUp): TopUp =
        flow.move(order.orderId, MoveSource.SWEEP) { current ->
            current.takeIf { it.state == TopUpState.CREATING }?.to(TopUpState.FAILED, TopUpReason.NOT_STARTED)
        } ?: order

    /** Our request may have arrived after the order was given up as never started; so it is looked for after all. */
    suspend fun mayBeMade(order: TopUp): TopUp =
        flow.move(order.orderId, MoveSource.PARTNER) { current ->
            current
                .takeIf { it.failureReason == TopUpReason.NOT_STARTED && it.partnerOrderId == null }
                ?.to(TopUpState.FAILED, TopUpReason.PARTNER_MISSING)
        } ?: order

    private suspend fun find(
        order: TopUp,
        call: PartnerCall,
        partner: TopUpPartner,
    ): TopUpLook {
        val reference = order.orderId.toString()
        val found =
            when (val answer = reading(order) { partner.orderByReference(order.network, reference) }) {
                is Resource.Error -> return failed(order, answer)
                is Resource.Success -> answer.data
            }
        if (found == null) return TopUpLook(notFound(order, call), isRead = true)
        // One without a reference may be anybody's, and taking it would tie this person to a stranger's order.
        if (found.reference != reference) {
            said.once(TopUpAlert.ANSWER_REFUSED, order, "foreign_order")
            return TopUpLook(order, isRead = true)
        }
        calls.close(call, CallOutcome.ACCEPTED, found.partnerOrderId)
        return TopUpLook(created(order, found), isRead = true)
    }

    /**
     * An early "none" may only mean that the partner hasn't caught up, so the person keeps waiting for a while. After
     * it the order ends, and is still looked for: one that turns up is cancelled, never paid.
     */
    private suspend fun notFound(order: TopUp, call: PartnerCall): TopUp {
        val answers = calls.notFound(call) ?: return order
        if (answers < MIN_ANSWERS || !isPast(call.claimedAt, PATIENCE)) return order
        calls.close(call, CallOutcome.ABSENT)
        return flow.move(order.orderId, MoveSource.PARTNER) { current ->
            current.takeIf { it.state == TopUpState.CREATING }?.to(TopUpState.FAILED, TopUpReason.PARTNER_MISSING)
        } ?: order
    }

    /**
     * The partner made an order: [answer] is its own answer to our request, or the order found again later. It is only
     * payable when everything about it is what the person accepted, and only while they are still waiting for it.
     */
    suspend fun created(order: TopUp, answer: TopUpOrder): TopUp {
        val problem = TopUpWord.problemOf(order, answer)
        problem?.let { said.once(TopUpAlert.ANSWER_REFUSED, order, it.detail) }
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val after =
            flow.move(order.orderId, MoveSource.PARTNER) { current ->
                if (current.partnerOrderId != null) return@move null
                val known =
                    current.copy(
                        partnerOrderId = answer.partnerOrderId,
                        expiresAt = answer.expiresAt?.truncatedTo(ChronoUnit.MICROS) ?: current.expiresAt,
                    )
                val judged =
                    when {
                        current.state != TopUpState.CREATING -> known
                        problem != null -> known.to(TopUpState.FAILED, problem.reason)
                        else -> known.to(TopUpState.AWAITING_PAYMENT)
                    }
                // It adds the prompts too: a partner may have sent one as it made the order, and that one is news.
                TopUpWord.applied(judged, answer, now) ?: judged
            } ?: order
        return letGo(after)
    }

    /** Nobody will pay an order that failed here, so the partner is told, once. */
    private suspend fun letGo(order: TopUp): TopUp {
        val isWaiting = order.partnerSide?.status == PartnerOrderStatus.AWAITING_DEPOSIT
        if (order.state != TopUpState.FAILED || !isWaiting) return order
        val partner = partners.named(order.partner)?.topUps ?: return order
        return cancel(order, partner).order
    }

    // ---- once it is there ------------------------------------------------------------------------------------------

    private suspend fun made(order: TopUp, partner: TopUpPartner): TopUpLook {
        val partnerOrderId = order.partnerOrderId ?: return TopUpLook(order, isRead = false)
        return when (val answer = reading(order) { partner.order(order.network, partnerOrderId) }) {
            is Resource.Error -> {
                failed(order, answer)
            }

            is Resource.Success -> {
                sayRefund(order, answer.data)
                val after = undone(apply(order, answer.data))
                settle(after, answer.data)
                TopUpLook(letGo(after), isRead = true)
            }
        }
    }

    private fun sayRefund(order: TopUp, fresh: TopUpOrder) {
        if (fresh.isRefundFailed) {
            said.once(TopUpAlert.REFUND_FAILED, order)
        } else {
            said.over(TopUpAlert.REFUND_FAILED, order.orderId)
        }
    }

    /** Takes [fresh], the partner's word of just now, as the truth about [order]. */
    suspend fun apply(order: TopUp, fresh: TopUpOrder): TopUp {
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        return flow.move(order.orderId, MoveSource.PARTNER) { TopUpWord.applied(it, fresh, now) } ?: order
    }

    /**
     * "I've paid" was noted and the partner never told, because the server stopped in between or the request didn't
     * leave. The partner still waits, so the person may say it again.
     */
    private suspend fun undone(order: TopUp): TopUp {
        val isWaiting = order.partnerSide?.status == PartnerOrderStatus.AWAITING_DEPOSIT
        if (order.state != TopUpState.CHECKING || !isWaiting) return order
        if (!isPast(order.stateSince, SENDING_GRACE)) return order
        val isTold =
            calls.of(order.orderId).any {
                it.key.kind == CallKind.CONFIRM_TOP_UP && it.outcome != CallOutcome.NOT_SENT
            }
        return if (isTold) order else takeBack(order)
    }

    /** Back to where "I've paid" can be said. Only for an order whose partner was never told, and only this time of it. */
    suspend fun takeBack(order: TopUp): TopUp =
        flow.move(order.orderId, MoveSource.SWEEP) { current ->
            current
                .takeIf { it.state == TopUpState.CHECKING && it.saidPaidAt == order.saidPaidAt }
                ?.to(TopUpState.AWAITING_PAYMENT)
                ?.copy(saidPaidAt = null)
        } ?: order

    /**
     * Ends the record of requests whose answer was lost, by what the order just [fresh]ly read shows. None is ever
     * sent again for it.
     */
    private suspend fun settle(order: TopUp, fresh: TopUpOrder) {
        for (call in calls.of(order.orderId)) {
            val isOpen = call.outcome == CallOutcome.UNKNOWN || call.outcome == CallOutcome.SENDING
            if (isOpen && isPast(call.claimedAt, SENDING_GRACE)) {
                verdictOn(call, fresh)?.let { calls.close(call, it, fresh.partnerOrderId) }
            }
        }
    }

    private fun verdictOn(call: PartnerCall, fresh: TopUpOrder): CallOutcome? {
        val hasMovedOn = fresh.status != PartnerOrderStatus.AWAITING_DEPOSIT
        val isOld = isPast(call.claimedAt, PATIENCE)
        return when (call.key.kind) {
            CallKind.CREATE_TOP_UP -> {
                CallOutcome.ACCEPTED
            }

            CallKind.PROMPT_TOP_UP -> {
                val hasArrived = hasMovedOn || (fresh.prompt?.attempts ?: 0) >= call.key.attempt
                when {
                    hasArrived -> CallOutcome.ACCEPTED
                    isOld -> CallOutcome.ABSENT
                    else -> null
                }
            }

            CallKind.CONFIRM_TOP_UP, CallKind.CANCEL_TOP_UP -> {
                when {
                    hasMovedOn -> CallOutcome.ACCEPTED
                    isOld -> CallOutcome.NEEDS_STAFF
                    else -> null
                }
            }

            CallKind.CREATE_ORDER, CallKind.CONFIRM_DEPOSIT, CallKind.CANCEL_ORDER -> {
                null
            }
        }
    }

    /** One cancellation an order, whoever asks for it. */
    suspend fun cancel(order: TopUp, partner: TopUpPartner): Asked =
        ask(order, CallKind.CANCEL_TOP_UP) { partner.cancel(order.network, it) }

    /** What came of asking the partner for something. */
    class Asked(
        val order: TopUp,
        /** Nothing left this server, so the person may try again. */
        val isNotSent: Boolean,
        val isAccepted: Boolean = false,
        /** It wasn't wanted any more by the time it would have gone. */
        val isHeldBack: Boolean = false,
    )

    /**
     * Sends the one request of this [kind] and [attempt] about [order], if nobody has, and takes what it answers. An
     * answer that is lost leaves the order as it is, for the next look to find out. [isWanted] is asked in the
     * transaction that claims it.
     */
    suspend fun ask(
        order: TopUp,
        kind: CallKind,
        attempt: Int = 0,
        isWanted: suspend () -> Boolean = { true },
        send: suspend (String) -> PartnerReply<TopUpOrder>,
    ): Asked {
        val partnerOrderId = order.partnerOrderId ?: return Asked(order, isNotSent = true)
        val key = PartnerCallKey(order.orderId, kind, order.partner, order.network, partnerOrderId, attempt)
        val result =
            calls.onceIf(key, isWanted) { send(partnerOrderId) }
                ?: return Asked(order, isNotSent = true, isHeldBack = true)
        return when (val reply = (result as? PartnerCallResult.Replied)?.reply) {
            is PartnerReply.Accepted -> Asked(apply(order, reply.value), isNotSent = false, isAccepted = true)
            PartnerReply.NotSent -> Asked(order, isNotSent = true)
            else -> Asked(order, isNotSent = false)
        }
    }

    // ---- the USDC in the person's wallet -----------------------------------------------------------------------------

    /**
     * The partner says it sent the USDC; our wallet must have it. Only the very transaction the partner names, with the
     * exact amount, counts: an unrelated payment of the same size is never taken for it. When it stays away a person
     * looks, and the order is finished all the same once it lands.
     */
    private suspend fun received(order: TopUp): TopUp {
        val isSent = order.partnerSide?.status == PartnerOrderStatus.COMPLETED && order.deposit == null
        if (!isSent || !mayBeMatched(order)) return order
        val came = order.payoutTxHash?.let { wallets.incoming(order.userId, order.blockchain, it) }.orEmpty()
        val exact = came.filter { it.amount.asset == Asset.USDC.symbol && it.amount.amountMinor == order.receiveMinor }
        if (exact.size == 1) {
            return settledBy(WalletDeposit(exact.single().id, exact.single().at.truncatedTo(ChronoUnit.MICROS)), order)
        }
        if (came.isNotEmpty()) return toReview(order, TopUpReason.PARTNER_MISMATCH)
        val isLate = order.state == TopUpState.COMPLETED && isPast(order.stateSince, TopUpSchedule.USDC_SEEN_WITHIN)
        return if (isLate) toReview(order, TopUpReason.USDC_NOT_SEEN) else order
    }

    /** One payment settles one order: a partner that names it for a second one hasn't paid that one. */
    private suspend fun settledBy(deposit: WalletDeposit, order: TopUp): TopUp =
        try {
            flow.move(order.orderId, MoveSource.WALLET) { current ->
                current
                    .takeIf { it.deposit == null && mayBeMatched(it) }
                    ?.to(TopUpState.COMPLETED)
                    ?.copy(deposit = deposit)
            } ?: order
        } catch (_: DepositTaken) {
            toReview(order, TopUpReason.PARTNER_MISMATCH)
        }

    private val TopUp.receiveMinor: String get() = receive.amountMinor.toString()

    private fun mayBeMatched(order: TopUp): Boolean =
        order.state == TopUpState.COMPLETED ||
            (order.state == TopUpState.REVIEW && order.failureReason == TopUpReason.USDC_NOT_SEEN)

    private suspend fun toReview(order: TopUp, reason: TopUpReason): TopUp =
        flow.move(order.orderId, MoveSource.WALLET) { current ->
            current.takeIf { it.deposit == null && mayBeMatched(it) }?.toReview(reason)
        } ?: order

    // ---- reading ---------------------------------------------------------------------------------------------------

    private suspend fun failed(order: TopUp, answer: Resource.Error): TopUpLook {
        val refusal = (answer.error as? IntegrationError.PartnerRefused)?.reason
        refusal?.let { alerts.refused(order.partner, order.network, it) }
        if (refusal == PartnerRefusal.NO_SUCH_ORDER) {
            val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
            val noted = flow.move(order.orderId, MoveSource.PARTNER) { TopUpWord.missing(it, now) } ?: order
            return TopUpLook(noted, isRead = false)
        }
        val wait = (answer.error as? IntegrationError.Unavailable)?.retryAfterSeconds
        val retryAt = wait?.let { clock.instant().plusSeconds(it.coerceIn(1, LONGEST_WAIT_SECONDS)) }
        return TopUpLook(order, isRead = false, retryAt)
    }

    /** An exception is a read that failed, like any other. */
    private suspend fun <T> reading(order: TopUp, read: suspend () -> Resource<T>): Resource<T> =
        try {
            read()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            alerts.stuck("reading top-up ${order.orderId}", e::class.simpleName.orEmpty())
            Resource.error(IntegrationError.Unavailable("payment partner"))
        }

    private fun isPast(since: Instant, time: Duration): Boolean = !clock.instant().isBefore(since.plus(time))

    companion object {
        /** An order nobody asked the partner for: its server stopped before it could. */
        val PATIENCE_TO_START: Duration = Duration.ofMinutes(2)

        /** A request may still be on its way this long: longer than any client waits for its answer. */
        val SENDING_GRACE: Duration = Duration.ofMinutes(2)
        val PATIENCE: Duration = Duration.ofMinutes(10)
        const val MIN_ANSWERS = 3
        private const val LONGEST_WAIT_SECONDS = 600L
    }
}
