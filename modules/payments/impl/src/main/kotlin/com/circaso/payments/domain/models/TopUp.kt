package com.circaso.payments.domain.models

import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.TopUpAsk
import com.circaso.integrations.api.TopUpOrder
import com.circaso.integrations.api.TopUpPrompt
import com.circaso.integrations.api.TopUpQuote
import com.circaso.payments.api.PaymentOrderId
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.UserId
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Where a top-up stands. Only the partner's own word moves it past [CHECKING]: our wallet can't see shillings. */
enum class TopUpState {
    /** Our row is written and the partner may have been asked. */
    CREATING,

    /** The partner made it as agreed and waits for the M-Pesa payment. */
    AWAITING_PAYMENT,

    /** The person says they paid, or the partner is looking at the payment. */
    CHECKING,

    /** The partner has the shillings. */
    PAID,

    /** It has them and couldn't send the USDC; it may try again. */
    DELAYED,
    COMPLETED,
    REFUNDING,
    REFUNDED,

    /** Not paid in time, as far as the partner knows. It takes a late payment all the same, so this is watched on. */
    EXPIRED,

    /** As [EXPIRED], after a cancellation. */
    CANCELLED,

    /** It never became payable with our consent. Watched too, when the partner may have an order all the same. */
    FAILED,

    /** Something doesn't add up after money may have moved: a person looks. */
    REVIEW,
    ;

    /** Keeps its person from starting another order. */
    val isOpen: Boolean
        get() =
            when (this) {
                CREATING, AWAITING_PAYMENT, CHECKING, PAID, DELAYED, REFUNDING -> true
                COMPLETED, REFUNDED, EXPIRED, CANCELLED, FAILED, REVIEW -> false
            }

    /** It ended without the partner having seen a payment. */
    val isUnpaidEnd: Boolean get() = this == EXPIRED || this == CANCELLED || this == FAILED
}

/** Why a top-up ended or needs a person; [code] is what the app reads. */
enum class TopUpReason(val code: String) {
    PRICE_CHANGED("price_changed"),

    /** The partner provably has no order of it. */
    NOT_STARTED("not_started"),
    EXPIRED("expired"),
    CANCELLED("cancelled"),
    DEPOSIT_INVALID("deposit_invalid"),

    /** What the partner says of the order isn't what was agreed: another amount, coin, contract or wallet. */
    PARTNER_MISMATCH("partner_mismatch"),

    /** The partner has been saying for a while that it has no such order. */
    PARTNER_MISSING("partner_missing"),
    UNKNOWN_STATUS("unknown_status"),

    /** The partner says it sent the USDC, and the person's wallet hasn't received it. */
    USDC_NOT_SEEN("usdc_not_seen"),
    ;

    companion object {
        fun of(code: String): TopUpReason? = entries.firstOrNull { it.code == code }
    }
}

/** A partner's price given to a person, whole, since the partner is handed it back to make the order. */
class TopUpPrice(
    val quoteId: UUID,
    val userId: UserId,
    val network: Network,
    val partner: String,
    val ask: TopUpAsk,
    val quote: TopUpQuote,
    /** Ours: a minute at most, and never after the partner's own. */
    val expiresAt: Instant,
    val createdAt: Instant,
) {
    override fun toString(): String = "TopUpPrice($quoteId)"
}

/** Where the M-Pesa prompts stand, as the partner last said. Null: it doesn't say. */
data class PromptSeen(
    val attempts: Int?,
    val most: Int?,
    val isOpen: Boolean,
    val isExecuted: Boolean?,
    val nextAt: Instant?,
    val timeout: Duration?,
) {
    /**
     * Whether the partner's word shows that a prompt went to the phone, or may have, whoever asked for it. A time for
     * the next one without a count says that there may have been one, also once that time is past.
     */
    fun wentOut(now: Instant): Boolean =
        (attempts ?: 0) > 0 || isExecuted == true || (nextAt != null && (attempts == null || nextAt.isAfter(now)))

    /** The partner's own word that none went out. Its silence isn't that. */
    val saysNoneWent: Boolean get() = attempts == 0 && isExecuted != true

    companion object {
        fun of(prompt: TopUpPrompt) =
            PromptSeen(
                attempts = prompt.attempts,
                most = prompt.maxAttempts,
                isOpen = prompt.isAvailable,
                isExecuted = prompt.isExecuted,
                nextAt = prompt.nextAttemptAt?.truncatedTo(ChronoUnit.MICROS),
                timeout = prompt.timeout,
            )
    }
}

/** The incoming transfer in the person's wallet that is the partner's payout. */
data class WalletDeposit(val depositId: UUID, val at: Instant)

/**
 * One top-up (`payments.orders`, direction `TOP_UP`). The payer's number is kept masked: identity is asked for it when
 * it is needed.
 */
data class TopUp(
    val orderId: PaymentOrderId,
    val quoteId: UUID,
    val userId: UserId,
    val network: Network,
    val partner: String,
    val state: TopUpState,
    val failureReason: TopUpReason?,
    /** Whether it is the person's one open order. Given up once and never taken back, so a late payment can move it. */
    val holdsSlot: Boolean,
    val blockchain: String,
    val tokenAddress: String,
    val pay: FiatAmount,
    val receive: Money,
    val fees: PriceFees,
    val maskedPayer: String,
    /** The person's own wallet, as ours has it: where the USDC must go. */
    val walletAddress: String,
    /** The partner's deadline for the payment. Provisional while [TopUpState.CREATING]. */
    val expiresAt: Instant,
    val partnerSide: PartnerSide?,
    val partnerOrderId: String?,
    val missing: MissingAtPartner?,
    val prompt: PromptSeen?,
    val promptedAt: Instant?,
    /** When the partner last said, of an order waiting for its payment, that no prompt had gone out. */
    val noneWentAt: Instant?,
    val saidPaidAt: Instant?,
    val remindedAt: Instant?,
    val moneySeenAt: Instant?,
    val mpesaCode: String?,
    val payoutTxHash: String?,
    val deposit: WalletDeposit?,
    val stateSince: Instant,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    override fun toString(): String = "TopUp($orderId, $state)"

    /** Nothing is left to find out. A finished one isn't over before its USDC was seen in the person's wallet. */
    val isOver: Boolean
        get() = state == TopUpState.REFUNDED || (state == TopUpState.COMPLETED && deposit != null)

    /** The person told us they paid: by "I've paid", or by typing the code of the payment. */
    val isSaidPaid: Boolean get() = saidPaidAt != null || mpesaCode != null

    /** The partner may have an order of it, so it must still be looked at after it ended here. */
    val mayBeAtPartner: Boolean
        get() = partnerOrderId != null || failureReason == TopUpReason.PARTNER_MISSING

    fun toReview(reason: TopUpReason): TopUp = copy(state = TopUpState.REVIEW, failureReason = reason)

    fun to(state: TopUpState, reason: TopUpReason? = null): TopUp = copy(state = state, failureReason = reason)
}

/** What became of the person's shillings, as far as anybody knows. */
enum class TopUpCharge { NONE, UNKNOWN, CHARGED, RETURNED }

/** One line of a top-up's history: ids and words only. */
data class TopUpEvent(
    val eventId: UUID,
    val orderId: PaymentOrderId,
    val from: TopUpState?,
    val to: TopUpState,
    val partnerStatus: String?,
    val reason: TopUpReason?,
    val source: MoveSource,
    val at: Instant,
)

/** Shillings a partner has, or may have, for which neither USDC nor the shillings came back. */
data class ShillingsAtRisk(val orders: Int, val amount: FiatAmount)

data class TopUpList(val orders: List<TopUp>, val atRisk: ShillingsAtRisk)

data class TopUpHistory(val order: TopUp, val events: List<TopUpEvent>, val calls: List<PartnerCall>)

/** What a partner last said of a top-up, as [PartnerSide] has it. */
fun sideOf(order: TopUpOrder): PartnerSide =
    PartnerSide(
        orderId = order.partnerOrderId,
        status = order.status,
        rawStatus = order.rawStatus,
        updatedAt = order.updatedAt.truncatedTo(ChronoUnit.MICROS),
    )

/** What an order is only once the partner has the shillings. */
val MONEY_SEEN: Set<PartnerOrderStatus> =
    setOf(
        PartnerOrderStatus.PAYING_OUT,
        PartnerOrderStatus.PAYOUT_DELAYED,
        PartnerOrderStatus.COMPLETED,
        PartnerOrderStatus.REFUNDING,
        PartnerOrderStatus.REFUNDED,
    )
