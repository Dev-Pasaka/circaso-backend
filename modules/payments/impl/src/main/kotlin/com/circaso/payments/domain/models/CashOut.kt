package com.circaso.payments.domain.models

import com.circaso.integrations.api.PartnerCoinFee
import com.circaso.integrations.api.PartnerFee
import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerQuote
import com.circaso.integrations.api.PayoutAsk
import com.circaso.integrations.api.PayoutKind
import com.circaso.payments.api.PaymentOrderId
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.UserId
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Where a cash-out stands. The words are the ramp's, which the app already knows; [CREATING] is new. */
enum class CashOutState {
    /** Our row is written and the partner may have been asked. No address is known, so nothing can be sent. */
    CREATING,

    /** Every check on the partner's answer passed; it waits for the person's USDC. */
    AWAITING_TRANSFER,

    /** The wallet's own record proves the exact payment. */
    FUNDED,

    /** The partner has the USDC. */
    PAYING_OUT,
    COMPLETED,
    REFUNDING,
    REFUNDED,

    /** Nothing was sent in time, as far as we know: a late payment may still move it. */
    EXPIRED,

    /** Cancelled on our side only; as [EXPIRED]. */
    CANCELLED,

    /** It never became payable. */
    FAILED,

    /** Something doesn't add up after money may have moved: a person looks. */
    REVIEW,
    ;

    /** Nothing moves it any more, whatever a partner says later. */
    val isFinal: Boolean get() = this == COMPLETED || this == REFUNDED || this == FAILED

    /** Keeps its person from starting another. As on the merchant route, one with staff doesn't. */
    val isOpen: Boolean
        get() =
            when (this) {
                CREATING, AWAITING_TRANSFER, FUNDED, PAYING_OUT, REFUNDING -> true
                COMPLETED, REFUNDED, EXPIRED, CANCELLED, FAILED, REVIEW -> false
            }
}

/** Why an order ended or needs a person; [code] is what the app reads. */
enum class CashOutReason(val code: String) {
    PRICE_CHANGED("price_changed"),
    NOT_STARTED("not_started"),
    NEVER_FUNDED("never_funded"),
    CANCELLED("cancelled"),

    /** The USDC reached a partner that no longer waited for it. */
    SENT_AFTER_EXPIRY("sent_after_expiry"),

    /** A payment that names the order isn't the order's payment. */
    TRANSFER_MISMATCH("transfer_mismatch"),

    /** The partner was told of the deposit, or may have been, and still says it waits for it. */
    CONFIRM_UNRESOLVED("confirm_unresolved"),
    DEPOSIT_INVALID("deposit_invalid"),

    /** What the partner says of the order isn't what we agreed or know. */
    PARTNER_MISMATCH("partner_mismatch"),

    /** The person has paid, and the partner has been saying for a while that it has no such order. */
    PARTNER_MISSING("partner_missing"),
    ;

    companion object {
        fun of(code: String): CashOutReason? = entries.firstOrNull { it.code == code }
    }
}

/** The partner's fees, inside the price. */
data class PriceFees(val inFiat: List<PartnerFee>, val inCoin: List<PartnerCoinFee>)

/** A partner's price given to a person, whole, since the partner is handed it back to make the order. */
class CashOutPrice(
    val quoteId: UUID,
    val userId: UserId,
    val network: Network,
    val partner: String,
    val ask: PayoutAsk,
    val quote: PartnerQuote,
    /** Ours: a minute at most, and never after the partner's own. */
    val expiresAt: Instant,
    val createdAt: Instant,
) {
    override fun toString(): String = "CashOutPrice($quoteId)"
}

/** What the partner last said of the order, as read by us. */
data class PartnerSide(
    val orderId: String,
    val status: PartnerOrderStatus,
    /** Its own word, for staff. */
    val rawStatus: String,
    val updatedAt: Instant,
) {
    companion object {
        /** Its time to the microsecond, as the row keeps it, so that the same answer read again is the same. */
        fun of(order: PartnerOrder) =
            PartnerSide(
                orderId = order.partnerOrderId,
                status = order.status,
                rawStatus = order.rawStatus,
                updatedAt = order.updatedAt.truncatedTo(ChronoUnit.MICROS),
            )
    }
}

/** The partner says it has no such order: first at [since], and last at [lastAt], with nothing else in between. */
data class MissingAtPartner(val since: Instant, val lastAt: Instant) {
    fun hasLasted(time: Duration): Boolean = !lastAt.isBefore(since.plus(time))

    companion object {
        /** What an order's history has for it. The partner has no word of its own for an order it doesn't have. */
        const val STATUS = "no_such_order"
    }
}

/** The wallet's proof that the USDC left the person for the partner's address. */
data class Funding(val transferId: UUID, val txHash: String, val at: Instant)

/**
 * One cash-out (`payments.orders`). The payee is kept masked: nothing needs the full number once the partner has it.
 */
data class CashOut(
    val orderId: PaymentOrderId,
    val quoteId: UUID,
    val userId: UserId,
    val network: Network,
    val partner: String,
    val state: CashOutState,
    val failureReason: CashOutReason?,
    /** Whether it is the person's one open order. Given up once and never taken back, so a late payment can move it. */
    val holdsSlot: Boolean,
    val blockchain: String,
    val tokenAddress: String,
    val pay: Money,
    val receive: FiatAmount,
    val fees: PriceFees,
    val destinationKind: PayoutKind,
    val maskedDestination: String,
    /** The person's own wallet: where the USDC leaves from. */
    val userAddress: String,
    /** Null until every check on the partner's answer has passed. */
    val depositAddress: String?,
    /** The last moment a payment is prepared. Provisional while [CashOutState.CREATING]. */
    val payBy: Instant,
    /** What it last said of the order while it had it: kept when it is [missing]. */
    val partnerSide: PartnerSide?,
    /** Null when unknown. Its own order can be learned before, or without, its status. */
    val partnerOrderId: String?,
    /** Null when the partner has the order, as far as we know. Noted for a paid order only. */
    val missing: MissingAtPartner?,
    val funding: Funding?,
    val payoutReference: String?,
    val refundTxHash: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    override fun toString(): String = "CashOut($orderId, $state)"

    /** With staff, for [reason]. */
    fun toReview(reason: CashOutReason): CashOut = copy(state = CashOutState.REVIEW, failureReason = reason)

    /** Ended without a trade. */
    fun ended(state: CashOutState, reason: CashOutReason): CashOut = copy(state = state, failureReason = reason)
}

/** Who made an order move. */
enum class MoveSource { PERSON, PARTNER, WALLET, SWEEP }

/** One line of an order's history: ids and words only. */
data class CashOutEvent(
    val eventId: UUID,
    val orderId: PaymentOrderId,
    val from: CashOutState?,
    val to: CashOutState,
    val partnerStatus: String?,
    val reason: CashOutReason?,
    val source: MoveSource,
    val at: Instant,
)

data class CashOutPageCursor(val createdAt: Instant, val orderId: UUID)

/** That a person agreed to a partner's wording. */
data class Consent(
    val userId: UserId,
    val partner: String,
    val version: String,
    val agreedAt: Instant,
)

/** USDC people have sent that is neither paid out nor back. */
data class MoneyAtRisk(val orders: Int, val amount: Money)

/** A page of orders for staff, with what is out on that network. */
data class CashOutList(val orders: List<CashOut>, val atRisk: MoneyAtRisk)

/** An order, what happened to it, and the requests about it that are sent once. */
data class CashOutHistory(val order: CashOut, val events: List<CashOutEvent>, val calls: List<PartnerCall>)
