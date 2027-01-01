package com.circaso.payments.domain.models

import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.payments.api.PaymentOrderId
import com.circaso.shared.Network
import com.circaso.shared.Uuid7
import java.time.Instant
import java.util.UUID

/** The requests to a partner that must never be sent twice. */
enum class CallKind {
    CREATE_ORDER,
    CONFIRM_DEPOSIT,
    CANCEL_ORDER,

    // A top-up's. Their own words, so that each order's requests are only ever read back as what they were.
    CREATE_TOP_UP,

    /** The one an order may make more of, each with its own number. */
    PROMPT_TOP_UP,
    CONFIRM_TOP_UP,
    CANCEL_TOP_UP,
    ;

    val isCreate: Boolean get() = this == CREATE_ORDER || this == CREATE_TOP_UP

    val isTopUp: Boolean
        get() = this == CREATE_TOP_UP || this == PROMPT_TOP_UP || this == CONFIRM_TOP_UP || this == CANCEL_TOP_UP

    /**
     * Whether one that provably never left may be sent after all. A cash-out's confirmation: without it, USDC the
     * person already sent isn't paid out. A top-up's, when the person asks again. A create never is.
     */
    val mayGoAgain: Boolean get() = this == CONFIRM_DEPOSIT || (isTopUp && !isCreate)
}

/** What became of such a request. */
enum class CallOutcome {
    /** Claimed, and perhaps sent: a server that stops here leaves the row like this, to be read back. */
    SENDING,
    ACCEPTED,
    REFUSED,

    /** It provably never left this server. */
    NOT_SENT,

    /**
     * It may have been carried out; only reading the order back can say. With a reason, the partner refused it: that
     * may mean the order has already moved on, so a refused confirmation or cancellation is checked, never final.
     */
    UNKNOWN,

    /** The partner has no order with our reference, asked long enough after. */
    ABSENT,

    /** Reading didn't settle it: a person must look. */
    NEEDS_STAFF,
    ;

    val isSettled: Boolean get() = this != SENDING && this != UNKNOWN
}

/**
 * Which request this is. One order makes at most one of each [kind] and [attempt], at one [partner]. [partnerOrderId] is the order
 * at the partner: unknown while creating it, needed for everything after, or the request could never be read back.
 */
data class PartnerCallKey(
    val orderId: PaymentOrderId,
    val kind: CallKind,
    val partner: String,
    val network: Network,
    val partnerOrderId: String?,
    /** Counts a top-up's prompts from 1; 0 for everything that happens once. */
    val attempt: Int = 0,
) {
    init {
        require(attempt == 0 || kind == CallKind.PROMPT_TOP_UP) { "$kind happens once" }
        require(kind.isCreate || partnerOrderId != null) { "$kind needs the partner's order id" }
    }
}

/** One row of `payments.partner_calls`: ids and codes, never a person, a payee or an amount. */
data class PartnerCall(
    val callId: UUID,
    val key: PartnerCallKey,
    val outcome: CallOutcome,
    /** Why the partner refused it. Kept when reading the order settles the call after all. */
    val reason: PartnerRefusal?,
    /** How often the partner said it has no order with our reference. */
    val lookups: Int,
    val claimedAt: Instant,
    /** Stays when an unsent confirmation is claimed again. */
    val firstClaimedAt: Instant,
    val settledAt: Instant?,
) {
    companion object {
        fun claim(key: PartnerCallKey, now: Instant): PartnerCall =
            PartnerCall(
                callId = Uuid7.generate(now),
                key = key,
                outcome = CallOutcome.SENDING,
                reason = null,
                lookups = 0,
                claimedAt = now,
                firstClaimedAt = now,
                settledAt = null,
            )
    }
}

/** How a call ended: what is written to its row, all at once. */
data class CallSettlement(
    val outcome: CallOutcome,
    /** Null leaves the row's own. */
    val reason: PartnerRefusal?,
    /** The partner's id for the order, when this is how we learned it; null leaves the row's own. */
    val partnerOrderId: String?,
    /** Null while [outcome] is still open. */
    val settledAt: Instant?,
)

/** What reading the order back says became of a call; [order] is null when the partner has none. */
class CallVerdict(val outcome: CallOutcome, val order: PartnerOrder?)

/** Where a page of calls continues: the time it is ordered by, and the last call's id. */
data class CallCursor(val at: Instant, val callId: UUID)
