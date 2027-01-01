package com.circaso.payments.domain.usecases

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PaymentPartners
import com.circaso.payments.domain.models.CallCursor
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CallOutcome
import com.circaso.payments.domain.models.CallSettlement
import com.circaso.payments.domain.models.CallVerdict
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.domain.ports.PartnerCallOutcomes
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.ports.PaymentMetrics
import com.circaso.payments.domain.repositories.PartnerCallRepository
import com.circaso.payments.domain.support.refused
import com.circaso.shared.Resource
import com.circaso.shared.WalletNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * `payments.reconcile-calls`: finds out what became of the requests whose outcome nobody knows, by **reading** the
 * order back from the partner. It never sends anything. It runs whatever the settings say: switching payouts off
 * stops new ones, not the ones people are waiting for.
 *
 * | Request | Settled when | Given up as |
 * | --- | --- | --- |
 * | create | the partner has an order with our reference | `ABSENT`: none after [PATIENCE] and two answers |
 * | confirm | the order shows the deposit was taken up | `NEEDS_STAFF` after [PATIENCE] |
 * | cancel | the order is no longer waiting for a deposit | `NEEDS_STAFF` after [PATIENCE] |
 *
 * A confirmation or cancellation the partner refused is among them, with its reason: the refusal may only mean that
 * the order has moved on. The reason stays on the row however it ends.
 *
 * A read that fails changes nothing; it is asked again, and staff hear of it once at [ALERT_AFTER].
 */
class ReconcileCalls(
    private val calls: PartnerCallRepository,
    private val partners: PaymentPartners,
    private val alerts: PaymentAlerts,
    private val metrics: PaymentMetrics,
    private val clock: Clock,
    /** Null until E3's orders are here to be told; a call then stays open rather than closing unheard. */
    private val outcomes: () -> PartnerCallOutcomes?,
) {
    /** What staff were already told by this process, so a call that stays open isn't a line every run. */
    private val said = ConcurrentHashMap.newKeySet<String>()

    /** How many calls were settled. */
    suspend operator fun invoke(): Int {
        val waiting = mutableMapOf<String, Int>()
        val open = mutableSetOf<String>()
        var settled = 0
        var after: CallCursor? = null
        do {
            val page = calls.unsettled(clock.instant().minus(SENDING_GRACE), after, PAGE)
            for (call in page) {
                if (advance(call)) {
                    settled++
                } else {
                    waiting.merge(call.key.partner, 1, Int::plus)
                    open += call.callId.toString()
                    alertIfOld(call)
                }
            }
            after = page.lastOrNull()?.let { CallCursor(it.claimedAt, it.callId) }
        } while (page.size == PAGE)
        said.removeIf { it.substringAfter(':') !in open }
        metrics.unsettled(waiting)
        return settled
    }

    /** Whether [call] is settled now. One that fails in an unexpected way must not keep the others waiting. */
    private suspend fun advance(call: PartnerCall): Boolean =
        try {
            withContext(WalletNetwork(call.key.network)) {
                val verdict = partners.named(call.key.partner)?.let { verdict(call, it) }
                verdict != null && settle(call, verdict)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            alerts.stuck("reconciling call ${call.callId}", e::class.simpleName.orEmpty())
            false
        }

    private suspend fun verdict(call: PartnerCall, partner: PaymentPartner): CallVerdict? =
        when (call.key.kind) {
            CallKind.CREATE_ORDER -> created(call, partner)

            CallKind.CONFIRM_DEPOSIT -> movedOn(call, partner) { it in DEPOSIT_TAKEN_UP }

            CallKind.CANCEL_ORDER -> movedOn(call, partner) { it != PartnerOrderStatus.AWAITING_DEPOSIT }

            // Never listed here: `payments.top-ups` settles them with the order it reads.
            CallKind.CREATE_TOP_UP, CallKind.PROMPT_TOP_UP, CallKind.CONFIRM_TOP_UP, CallKind.CANCEL_TOP_UP -> null
        }

    private suspend fun created(call: PartnerCall, partner: PaymentPartner): CallVerdict? {
        val reference = call.key.orderId.toString()
        val order =
            when (val read = partner.orderByReference(call.key.network, reference)) {
                is Resource.Success -> read.data
                is Resource.Error -> return unread(call, read)
            }
        if (order == null) {
            val answers = calls.countLookup(call.callId) ?: return null
            // An early "none" may only mean the partner hasn't caught up. Closing it is safe: nobody was shown an
            // address, so an order that turns up later expires unpaid.
            return if (isPatienceOver(call) && answers >= MIN_ANSWERS) CallVerdict(CallOutcome.ABSENT, null) else null
        }
        // One without a reference may be anybody's, and taking it would tie our payout to a stranger's order.
        if (order.reference != reference) {
            sayOnce("reference", call) { alerts.foreignOrder(call) }
            return null
        }
        if (order.status == PartnerOrderStatus.UNRECOGNISED) alerts.unrecognisedStatus(call)
        return CallVerdict(CallOutcome.ACCEPTED, order)
    }

    private suspend fun movedOn(
        call: PartnerCall,
        partner: PaymentPartner,
        isDone: (PartnerOrderStatus) -> Boolean,
    ): CallVerdict? {
        val partnerOrderId = call.key.partnerOrderId ?: return null
        val order =
            when (val read = partner.order(call.key.network, partnerOrderId)) {
                is Resource.Success -> read.data
                is Resource.Error -> return unread(call, read)
            }
        val isRecognised = order.status != PartnerOrderStatus.UNRECOGNISED
        if (!isRecognised) sayOnce("status", call) { alerts.unrecognisedStatus(call) }
        return when {
            isRecognised && isDone(order.status) -> CallVerdict(CallOutcome.ACCEPTED, order)
            isPatienceOver(call) -> CallVerdict(CallOutcome.NEEDS_STAFF, order)
            else -> null
        }
    }

    /** Nothing is known, so nothing changes; but keys the partner refuses stop every read until someone acts. */
    private fun unread(call: PartnerCall, read: Resource.Error): CallVerdict? {
        val refusal = read.error as? IntegrationError.PartnerRefused ?: return null
        sayOnce("refused-${refusal.reason}", call) {
            alerts.refused(call.key.partner, call.key.network, refusal.reason)
        }
        return null
    }

    /** The orders are told first and the row is closed after: a stop in between tells them again, never not at all. */
    private suspend fun settle(call: PartnerCall, verdict: CallVerdict): Boolean {
        val settlement = CallSettlement(verdict.outcome, call.reason, verdict.order?.partnerOrderId, clock.instant())
        val closed =
            call.copy(
                key = call.key.copy(partnerOrderId = settlement.partnerOrderId ?: call.key.partnerOrderId),
                outcome = settlement.outcome,
                settledAt = settlement.settledAt,
            )
        val told = outcomes()?.settled(closed, verdict.order)
        if (told !is Resource.Success || !calls.settle(call.callId, settlement)) return false
        metrics.call(call.key.partner, call.key.kind, settlement.outcome)
        if (settlement.outcome == CallOutcome.NEEDS_STAFF) alerts.needsStaff(closed)
        return true
    }

    private fun alertIfOld(call: PartnerCall) {
        if (clock.instant().isBefore(call.claimedAt.plus(ALERT_AFTER))) return
        sayOnce("unsettled", call) { alerts.unsettled(call) }
    }

    private fun sayOnce(
        what: String,
        call: PartnerCall,
        say: () -> Unit,
    ) {
        if (said.add("$what:${call.callId}")) say()
    }

    private fun isPatienceOver(call: PartnerCall): Boolean = !clock.instant().isBefore(call.claimedAt.plus(PATIENCE))

    companion object {
        /** A request may still be on its way this long: longer than any client waits for its answer. */
        val SENDING_GRACE: Duration = Duration.ofMinutes(2)
        val PATIENCE: Duration = Duration.ofMinutes(10)
        val ALERT_AFTER: Duration = Duration.ofMinutes(30)
        const val MIN_ANSWERS = 2
        const val PAGE = 100

        /**
         * What an order is only once the partner has looked at its deposit. `EXPIRED` and `CANCELLED` are not here:
         * after a confirmation they mean USDC was sent to an order nobody will pay out, which a person must see.
         */
        private val DEPOSIT_TAKEN_UP =
            setOf(
                PartnerOrderStatus.CHECKING_DEPOSIT,
                PartnerOrderStatus.PAYING_OUT,
                PartnerOrderStatus.PAYOUT_DELAYED,
                PartnerOrderStatus.COMPLETED,
                PartnerOrderStatus.REFUNDING,
                PartnerOrderStatus.REFUNDED,
                PartnerOrderStatus.DEPOSIT_INVALID,
            )
    }
}
