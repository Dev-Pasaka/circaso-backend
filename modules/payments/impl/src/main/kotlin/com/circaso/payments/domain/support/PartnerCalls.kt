package com.circaso.payments.domain.support

import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerReply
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
    /** This caller sent the request, and this is how it ended. */
    data class Replied<T>(val reply: PartnerReply<T>) : PartnerCallResult<T>

    /** The request was made before, by anyone, and nothing was sent now. */
    data class AlreadyMade(val outcome: CallOutcome) : PartnerCallResult<Nothing>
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
    suspend fun <T : Any> once(key: PartnerCallKey, send: suspend () -> PartnerReply<T>): PartnerCallResult<T> {
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            val call = PartnerCall.claim(key, clock.instant().truncatedTo(ChronoUnit.MICROS))
            val made = transactor.run("partner-calls.claim") { claim(call) }
            if (made != null) {
                PartnerCallResult.AlreadyMade(made)
            } else {
                val reply = reply(call, send)
                record(call, reply)
                PartnerCallResult.Replied(reply)
            }
        }
    }

    /** Null when [call] is ours to send; otherwise how the one already made stands. */
    private suspend fun claim(call: PartnerCall): CallOutcome? {
        if (calls.claim(call)) return null
        // A confirmation that provably never left may go: without it, USDC the person already sent isn't paid out.
        if (call.key.kind == CallKind.CONFIRM_DEPOSIT && calls.reclaimUnsent(call)) return null
        return checkNotNull(calls.find(call.key.orderId, call.key.kind)) { "A claimed call has no row" }.outcome
    }

    /** An exception says nothing about whether the request arrived, so it is an unknown outcome like a timeout. */
    private suspend fun <T : Any> reply(call: PartnerCall, send: suspend () -> PartnerReply<T>): PartnerReply<T> =
        try {
            send()
        } catch (e: Exception) {
            alerts.stuck("call ${call.callId} ${call.key.kind}", e::class.simpleName.orEmpty())
            PartnerReply.Unknown
        }

    /**
     * The reply goes back to the caller even when it can't be written down: the row then still says `SENDING`, and
     * reconciliation reads the order back.
     */
    private suspend fun record(call: PartnerCall, reply: PartnerReply<Any>) {
        val settlement = settlementOf(reply)
        if (reply is PartnerReply.Refused) alerts.refused(call.key.partner, call.key.network, reply.reason)
        try {
            calls.settle(call.callId, settlement)
        } catch (e: Exception) {
            alerts.stuck("record of call ${call.callId} ${call.key.kind}", e::class.simpleName.orEmpty())
            return
        }
        metrics.call(call.key.partner, call.key.kind, settlement.outcome)
    }

    private fun settlementOf(reply: PartnerReply<Any>): CallSettlement {
        val now = clock.instant()
        return when (reply) {
            is PartnerReply.Accepted -> {
                CallSettlement(CallOutcome.ACCEPTED, null, (reply.value as? PartnerOrder)?.partnerOrderId, now)
            }

            is PartnerReply.Refused -> {
                CallSettlement(CallOutcome.REFUSED, reply.reason, null, now)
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
