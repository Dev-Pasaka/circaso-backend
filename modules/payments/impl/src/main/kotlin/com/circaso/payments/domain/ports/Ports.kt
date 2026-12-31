package com.circaso.payments.domain.ports

import com.circaso.integrations.api.PartnerOrder
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CallOutcome
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.shared.Network
import com.circaso.shared.Resource

/**
 * The domain's transaction boundary (architecture.md → Transactions). Inside a block there are repository calls
 * only: no Redis, no HTTP, no event publishing.
 */
interface Transactor {
    /** Runs [block] in one transaction; [operation] is a string literal naming it in the log line. */
    suspend fun <T> run(operation: String, block: suspend () -> T): T
}

/** Tells the people on call that something needs a person. Ids and codes only: never an amount, a person or a key. */
interface PaymentAlerts {
    /** The partner no longer accepts our keys. */
    fun credentialsRefused(partner: String, network: Network)

    /** The partner knows us but won't let us do this. */
    fun accessDenied(partner: String, network: Network)

    /** The partner's USDC contract isn't ours on [blockchain]; the route is closed. */
    fun contractMismatch(
        partner: String,
        network: Network,
        blockchain: String,
        match: String,
    )

    /** Nobody has been able to say what became of [call] for a long time. */
    fun unsettled(call: PartnerCall)

    /** Reading didn't settle [call]: a person must look at the order at the partner. */
    fun needsStaff(call: PartnerCall)

    /** The partner gave an order a status we don't know. */
    fun unrecognisedStatus(call: PartnerCall)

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
 * so nothing is lost when the server stops in between; the same call may therefore be told twice, and must be safe to.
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
