package com.circaso.payments.domain.ports

import com.circaso.integrations.api.PartnerOrder
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CallOutcome
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.domain.models.PayoutWay
import com.circaso.payments.domain.models.TopUp
import com.circaso.shared.EventEnvelope
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId

/**
 * The domain's transaction boundary (architecture.md → Transactions). Inside a block there are repository calls
 * only: no Redis, no HTTP, no event publishing.
 */
interface Transactor {
    /** Runs [block] in one transaction; [operation] is a string literal naming it in the log line. */
    suspend fun <T> run(operation: String, block: suspend () -> T): T

    /** As [run], but an error returned by [block] undoes everything it wrote. */
    suspend fun <T> attempt(operation: String, block: suspend () -> Resource<T>): Resource<T>
}

/** Writes an event in the transaction that is open. */
interface PaymentsOutbox {
    suspend fun write(envelope: EventEnvelope)
}

/** What staff are told about one order. */
enum class OrderAlert {
    /** What the partner made isn't what was asked; nobody saw its address. */
    ANSWER_REFUSED,

    /** The order went to `REVIEW`. */
    NEEDS_REVIEW,

    /** USDC left long ago and the order still isn't over. */
    QUIET,

    /** The person has paid, and nobody has yet tried to tell the partner. */
    UNCONFIRMED,

    /** The person has paid, and the partner keeps saying that it has no such order. */
    MISSING_AT_PARTNER,

    /** The partner couldn't pay and may try again. */
    PAYOUT_DELAYED,
    UNRECOGNISED_STATUS,

    /** The person was barred after their USDC had left; the payout is let finish. */
    BARRED_PAYER,

    /** A payment names an order that ended before it could be paid. */
    PAID_WHEN_OVER,

    /** The partner says it sent the USDC back, without the transaction. */
    REFUND_WITHOUT_HASH,

    /** The payment isn't the order's, or the regular comparison found a difference. */
    DIFFERS,
}

/** What staff are told about one top-up. */
enum class TopUpAlert {
    /** What the partner made isn't what the person accepted, or isn't ours. Nobody was asked to pay it. */
    ANSWER_REFUSED,

    /** The order went to `REVIEW`. */
    NEEDS_REVIEW,

    /** The person says they paid, and the partner hasn't said what it found for a while. */
    CHECKING_LONG,

    /** The partner has the shillings and hasn't sent the USDC for a while. */
    PAYOUT_DELAYED,

    /** The partner couldn't give the shillings back. */
    REFUND_FAILED,

    /** The person says they paid, and the order ended unpaid at the partner. */
    SAID_PAID_THEN_ENDED,
    MISSING_AT_PARTNER,

    /** Long past its deadline, and the partner still waits. */
    QUIET,

    /** It waits for the payment, no prompt is known to have gone out, and none can be sent: nobody can pay it. */
    NO_PROMPT,
}

/** Tells the people on call that something needs a person. Ids and codes only: never an amount, a person or a key. */
interface PaymentAlerts {
    /** The partner no longer accepts our keys. */
    fun credentialsRefused(partner: String, network: Network)

    /** The partner knows us but won't let us do this. */
    fun accessDenied(partner: String, network: Network)

    /** The partner keeps a route closed to our account. Only the partner can open it. */
    fun routeClosedToUs(partner: String, network: Network)

    /** The partner's price asks the person for a code it sends them, so nobody can be served until it turns that off. */
    fun oneTimeCodeAsked(partner: String, network: Network)

    /** The partner's USDC contract isn't ours on [blockchain]; the route is closed. */
    fun contractMismatch(
        partner: String,
        network: Network,
        blockchain: String,
        match: String,
    )

    /** The partner lists several routes for one [way], so none is used: which one would pay is a guess. */
    fun ambiguousRoute(
        partner: String,
        network: Network,
        way: PayoutWay,
    )

    /** Nobody has been able to say what became of [call] for a long time. */
    fun unsettled(call: PartnerCall)

    /** Reading didn't settle [call]: a person must look at the order at the partner. */
    fun needsStaff(call: PartnerCall)

    /** A confirmation that still hasn't left this server; the USDC it is about may be at the partner already. */
    fun unsentConfirm(call: PartnerCall)

    /**
     * The end of [call]'s request wasn't seen or couldn't be recorded. The request is never sent again; its order is
     * read back.
     */
    fun outcomeLost(call: PartnerCall, reason: String)

    /** Asked for the order with our reference, the partner answered with one that doesn't carry it. */
    fun foreignOrder(call: PartnerCall)

    /** The partner gave an order a status we don't know. */
    fun unrecognisedStatus(call: PartnerCall)

    /** Something about [order]; [detail] is a code. */
    fun order(
        what: OrderAlert,
        order: CashOut,
        detail: String? = null,
    )

    fun topUp(
        what: TopUpAlert,
        order: TopUp,
        detail: String? = null,
    )

    /**
     * Nobody could say whether [userId] may top up through [partner], so they can't for now: [problem] is a code, of
     * the partner's, or for our own identity check.
     */
    fun verificationUnknown(
        partner: String,
        network: Network,
        userId: UserId,
        problem: String,
    )

    /** Something payments does by itself couldn't be done and will be tried again. */
    fun stuck(what: String, reason: String)

    /** A partner rang for an order that isn't ours. Not an alarm: only kept in the log. */
    fun unknownOrder(
        partner: String,
        network: Network,
        partnerOrderId: String,
    )
}

/** Payments' numbers for the dashboards. */
interface PaymentMetrics {
    fun call(
        partner: String,
        kind: CallKind,
        outcome: CallOutcome,
    )

    /** How many calls are still open, per partner; a partner left out has none. */
    fun unsettled(perPartner: Map<String, Int>)
}

/** The USDC contract on a chain, as custody's settings name it: the only token ever sent to a partner. */
interface UsdcContracts {
    /** Null when the chain isn't configured with a USDC contract. */
    fun contractOn(network: Network, blockchain: String): String?
}

/**
 * Told what became of a call whose outcome was unknown (the orders of E3). Told **before** the call's row is closed,
 * so nothing is lost when the server stops in between. The same call may therefore be told twice, and the two may
 * **differ**: `ABSENT`, a stop before the row is closed, then the order turns up and it is told again as `ACCEPTED`.
 * The last telling is the one that stands.
 */
interface PartnerCallOutcomes {
    /** [call] carries its final outcome; [order] is the partner's as just read, null when it has none (`ABSENT`). */
    suspend fun settled(call: PartnerCall, order: PartnerOrder?): Resource<Unit>
}

/** Told that a partner rang for an order (the orders of E3). What happened is read from the partner, never assumed. */
interface PartnerOrderBell {
    suspend fun rang(
        partner: String,
        network: Network,
        partnerOrderId: String,
        reference: String?,
    ): Resource<Unit>
}
