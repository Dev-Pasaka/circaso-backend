package com.circaso.payments.api

import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID

/**
 * Topping up through a payment partner (2027-01-01), for the ramp, which has the app's routes: the person pays
 * shillings from their own M-Pesa and the partner sends USDC to their own wallet. Circaso holds neither. Errors carry
 * [PaymentErrorCodes]. [PartnerCashOut.openOrderId] speaks for both directions.
 */
interface PartnerTopUps {
    /**
     * Whether the switch is open to [userId] on [network]. They then buy from a partner or not at all, never from a
     * merchant. Asks nobody.
     */
    suspend fun isOpenTo(userId: UserId, network: Network): Boolean

    /** What the person needs to know before they buy; null when [isOpenTo] is false. */
    suspend fun offer(userId: UserId, network: Network): TopUpOffer?

    /** A live price; `payments.partner_unavailable` when nobody can take it now. */
    suspend fun quote(request: TopUpPriceAsk): Resource<TopUpPriceView>

    suspend fun quoteOwner(userId: UserId, quoteId: UUID): CashOutQuoteOwner

    /**
     * Makes the order at the partner. The same quote again answers the same order and sends nothing. When the partner's
     * answer is lost the order comes back `CREATING`, and is found later or ended.
     */
    suspend fun start(request: TopUpStart): Resource<TopUpView>

    /** Null when there is none or it is somebody else's. */
    suspend fun order(userId: UserId, orderId: UUID): TopUpView?

    /**
     * The newest one that ended, or that a person here looks at, while a payment for it may still turn up; null when a
     * newer one is open or settled. For the app to ask about before another is paid for: it stops nobody.
     */
    suspend fun unsettled(userId: UserId, network: Network): TopUpView?

    /** Newest first. */
    suspend fun orders(
        userId: UserId,
        network: Network,
        limit: Int,
        after: CashOutCursor?,
    ): List<TopUpView>

    /** Has one more M-Pesa prompt sent, when [TopUpActionsView] says it may be. */
    suspend fun prompt(userId: UserId, orderId: UUID): Resource<TopUpView>

    /** "I've paid". Told to the partner once, and only ever from here. */
    suspend fun confirm(userId: UserId, orderId: UUID): Resource<TopUpView>

    suspend fun cancel(userId: UserId, orderId: UUID): Resource<TopUpView>

    /** Keeps the M-Pesa [code] the person typed, for support to take to the partner. */
    suspend fun giveMpesaCode(
        userId: UserId,
        orderId: UUID,
        code: String,
    ): Resource<TopUpView>
}

/** Told about a person's top-up after the change was saved (the ramp binds it, with its frames). */
interface TopUpListener {
    suspend fun orderMoved(order: TopUpView)

    /** A prompt went out, the person hasn't said that they paid, and the time to is nearly over. */
    suspend fun didYouPay(order: TopUpView)
}

/** [canBuy]: nothing known stands in the way; the partner's own identity check is asked apart. */
data class TopUpOffer(
    /** Null when staff have it on without a partner that can do it. */
    val partnerName: String?,
    val blockchains: List<String>,
    /** The partner's live ones; null while it can't take a top-up now. */
    val limits: TopUpLimitsView?,
    val canBuy: Boolean,
)

data class TopUpLimitsView(
    val payMin: FiatAmount,
    val payMax: FiatAmount,
    val payStep: FiatAmount?,
    val receiveMin: Money,
    val receiveMax: Money,
)

/** Exactly one of [pay] and [receive]: the side the person typed. */
data class TopUpPriceAsk(
    val userId: UserId,
    val network: Network,
    val blockchain: String,
    val pay: FiatAmount?,
    val receive: Money?,
)

data class TopUpPriceView(
    val quoteId: UUID,
    val network: Network,
    val blockchain: String,
    val partnerName: String,
    val pay: FiatAmount,
    val receive: Money,
    val fees: CashOutFees,
    /** The person's own number, which pays. */
    val maskedPayer: String,
    val expiresAt: Instant,
)

/** [ipAddress] is the caller's, which the partner is told. The payer is always the account's own number. */
class TopUpStart(
    val userId: UserId,
    val network: Network,
    val quoteId: UUID,
    val ipAddress: String,
) {
    override fun toString(): String = "TopUpStart($quoteId)"
}

/** What the person may do now. The times say from when, if nothing changes; null when it isn't a matter of time. */
data class TopUpActionsView(
    val sendPrompt: Boolean,
    val sendAgain: Boolean,
    val sendAgainAt: Instant?,
    val confirm: Boolean,
    val confirmAt: Instant?,
    val cancel: Boolean,
    val mpesaCode: Boolean,
    /** The partner says nobody was asked to pay, and nobody can be: cancelling is what is left. Never a short wait. */
    val noPrompt: Boolean,
)

/** A top-up as its person sees it. [charge] is `NONE`, `UNKNOWN`, `CHARGED` or `RETURNED`. */
data class TopUpView(
    val orderId: UUID,
    val userId: UserId,
    val network: Network,
    val blockchain: String,
    val state: String,
    val failureReason: String?,
    val charge: String,
    val partnerName: String,
    val pay: FiatAmount,
    val receive: Money,
    val fees: CashOutFees,
    val maskedPayer: String,
    val actions: TopUpActionsView,
    val expiresAt: Instant,
    /** The transaction that brought the USDC, once it is completed. */
    val txHash: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    override fun toString(): String = "TopUpView($orderId, $state)"
}
