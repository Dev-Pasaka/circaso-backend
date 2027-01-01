package com.circaso.payments.domain.support

import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.TopUpOrder
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CallOutcome
import com.circaso.payments.domain.models.CallSettlement
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.domain.models.PartnerCallKey
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.ports.PaymentMetrics
import com.circaso.payments.domain.ports.Transactor
import com.circaso.payments.domain.repositories.PartnerCallRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.temporal.ChronoUnit

/** What [PartnerCalls.once] did. */
sealed interface PartnerCallResult<out T> {
    /** This caller sent the request, and this is how it ended. Only a create is ever `Refused` here. */
    data class Replied<T>(val reply: PartnerReply<T>) : PartnerCallResult<T>

    /**
     * This caller sent a confirmation or a cancellation and the partner refused it. That is **not a final no**: the
     * order may have moved on already. It is being read back, and `PartnerCallOutcomes` hears how it ended.
     */
    data class BeingChecked(val reason: PartnerRefusal) : PartnerCallResult<Nothing>

    /**
     * The request was made before, by anyone, and nothing was sent now. [call] is its row as it stands: a caller that
     * stopped before saving what it was told recovers from it.
     */
    data class AlreadyMade(val call: PartnerCall) : PartnerCallResult<Nothing>
}

/**
 * The one way to a partner's requests that must never be sent twice (create, confirm, cancel). A unique row is
 * claimed and **committed before** anything is sent, so two callers, a retry or a restart can never both send. An
 * outcome nobody knows is only ever read back (`payments.reconcile-calls`), never sent again.
 */
class PartnerCalls(
    private val calls: PartnerCallRepository,
    private val transactor: Transactor,
    private val metrics: PaymentMetrics,
    private val alerts: PaymentAlerts,
    private val clock: Clock,
) {
    /**
     * Claims [key], runs [send] once and records how it ended. From the claim on it can't be cancelled: an app that
     * hangs up must not cut a request short whose answer decides where money goes. Never call it inside a transaction,
     * which would hold back the claim's commit.
     */
    suspend fun <T : Any> once(key: PartnerCallKey, send: suspend () -> PartnerReply<T>): PartnerCallResult<T> =
        checkNotNull(onceIf(key, { true }, send)) { "A call that is always wanted was held back" }

    /**
     * As [once], if [isWanted] still says so in the transaction of the claim: for a request that must not go once
     * something else has happened to its order. Null when it doesn't, and then nothing was claimed or sent.
     */
    suspend fun <T : Any> onceIf(
        key: PartnerCallKey,
        isWanted: suspend () -> Boolean,
        send: suspend () -> PartnerReply<T>,
    ): PartnerCallResult<T>? {
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            val call = PartnerCall.claim(key, clock.instant().truncatedTo(ChronoUnit.MICROS))
            var isHeldBack = false
            val made =
                transactor.run("partner-calls.claim") {
                    isHeldBack = !isWanted()
                    if (isHeldBack) null else claim(call)
                }
            when {
                isHeldBack -> null
                made != null -> PartnerCallResult.AlreadyMade(made)
                else -> sent(call, send)
            }
        }
    }

    private suspend fun <T : Any> sent(call: PartnerCall, send: suspend () -> PartnerReply<T>): PartnerCallResult<T> {
        val reply = reply(call, send)
        record(call, reply)
        return if (reply is PartnerReply.Refused && isRefusalChecked(call)) {
            PartnerCallResult.BeingChecked(reply.reason)
        } else {
            PartnerCallResult.Replied(reply)
        }
    }

    /** The request of this [kind] about an order, as its row stands; null when nobody has claimed it. */
    suspend fun made(orderId: PaymentOrderId, kind: CallKind): PartnerCall? = calls.find(orderId, kind)

    /** Every request about an order, as their rows stand. */
    suspend fun of(orderId: PaymentOrderId): List<PartnerCall> = calls.ofOrder(orderId)

    /** Closes a top-up's [call] with what reading its order showed; whether this was the one to. */
    suspend fun close(
        call: PartnerCall,
        outcome: CallOutcome,
        partnerOrderId: String? = null,
    ): Boolean {
        if (!calls.settle(
                call.callId,
                CallSettlement(outcome, call.reason, partnerOrderId, clock.instant()),
            )
        ) {
            return false
        }
        metrics.call(call.key.partner, call.key.kind, outcome)
        if (outcome == CallOutcome.NEEDS_STAFF) alerts.needsStaff(call)
        return true
    }

    /** Notes that the partner has no order of ours for [call]; how often it has said so, null once it is closed. */
    suspend fun notFound(call: PartnerCall): Int? = calls.countLookup(call.callId)

    private fun orderIdIn(answer: Any): String? =
        when (answer) {
            is PartnerOrder -> answer.partnerOrderId
            is TopUpOrder -> answer.partnerOrderId
            else -> null
        }

    /** Null when [call] is ours to send; otherwise the one already made. */
    private suspend fun claim(call: PartnerCall): PartnerCall? {
        if (calls.claim(call)) return null
        if (call.key.kind.mayGoAgain && calls.reclaimUnsent(call)) return null
        return checkNotNull(
            calls.find(call.key.orderId, call.key.kind, call.key.attempt),
        ) { "A claimed call has no row" }
    }

    /** An exception says nothing about whether the request arrived, so it is an unknown outcome like a timeout. */
    private suspend fun <T : Any> reply(call: PartnerCall, send: suspend () -> PartnerReply<T>): PartnerReply<T> =
        try {
            send()
        } catch (e: Exception) {
            alerts.outcomeLost(call, e::class.simpleName.orEmpty())
            PartnerReply.Unknown
        }

    /**
     * The reply goes back to the caller even when it can't be written down: the row then still says `SENDING`, and
     * reconciliation reads the order back.
     */
    private suspend fun record(call: PartnerCall, reply: PartnerReply<Any>) {
        val settlement = settlementOf(call, reply)
        if (reply is PartnerReply.Refused) alerts.refused(call.key.partner, call.key.network, reply.reason)
        try {
            calls.settle(call.callId, settlement)
        } catch (e: Exception) {
            alerts.outcomeLost(call, e::class.simpleName.orEmpty())
            return
        }
        metrics.call(call.key.partner, call.key.kind, settlement.outcome)
    }

    /**
     * A refused create made nothing, and that is the end of it. A refused confirmation or cancellation may only mean
     * that the order has moved on (a partner may not say which), so the order itself is asked.
     */
    private fun isRefusalChecked(call: PartnerCall): Boolean = !call.key.kind.isCreate

    private fun settlementOf(call: PartnerCall, reply: PartnerReply<Any>): CallSettlement {
        val now = clock.instant()
        return when (reply) {
            is PartnerReply.Accepted -> {
                CallSettlement(CallOutcome.ACCEPTED, null, orderIdIn(reply.value), now)
            }

            is PartnerReply.Refused -> {
                if (isRefusalChecked(call)) {
                    CallSettlement(CallOutcome.UNKNOWN, reply.reason, null, null)
                } else {
                    CallSettlement(CallOutcome.REFUSED, reply.reason, null, now)
                }
            }

            PartnerReply.NotSent -> {
                CallSettlement(CallOutcome.NOT_SENT, null, null, now)
            }

            PartnerReply.Unknown -> {
                CallSettlement(CallOutcome.UNKNOWN, null, null, null)
            }
        }
    }
}
