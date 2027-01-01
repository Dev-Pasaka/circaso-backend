package com.circaso.wallet.api

import com.circaso.messaging.api.ChatId
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID

/** What other modules may ask the wallet. The assistant reads it later, for Asha's payment proposals (Phase B). */
interface Wallets {
    /** Whether [userId] has a wallet that is set up on at least one chain. */
    suspend fun hasWallet(userId: UserId): Boolean

    /** One transfer as another module may see it (chama links a group's payment to it); null when there is none. */
    suspend fun transfer(transferId: TransferId): TransferSummary?

    /**
     * The transfer that pays the cash-out order [orderId] (W4 `rampOrderId`), whose event may have been missed: the
     * one that isn't `FAILED`, of which there is at most one. An `EXPIRED` one is included, since it may yet land.
     */
    suspend fun transferForOrder(orderId: UUID): TransferSummary? = null

    /**
     * The payments that reached [userId]'s own wallet on [blockchain] in the transaction [txHash], confirmed on chain
     * (2027-01-01), for payments: a partner's payout is believed once it shows here. Usually one; empty until it lands.
     */
    suspend fun incoming(
        userId: UserId,
        blockchain: String,
        txHash: String,
    ): List<IncomingTransfer> = emptyList()

    /**
     * The group's own wallet (decision 2026-11-03, Spaces phase 2), for chama: a target and a payout need one. Null
     * when the group never set one up.
     */
    suspend fun groupWallet(chatId: ChatId): GroupWalletSummary?

    /**
     * The space's own wallet (Spaces phase 3), for spaces: a space goes live once it is `ACTIVE`. Null when the owner
     * never started one. [spaceId] is spaces' id (spaces' api depends on nothing, so it is a UUID here).
     */
    suspend fun spaceWallet(spaceId: UUID): SpaceWalletSummary? = null

    /**
     * Whether the space's wallet still holds money (read from Circle, as the deletion guard does), for spaces: a space
     * is deleted only once its wallet is empty. An error when Circle can't say; false when it has no wallet.
     */
    suspend fun spaceWalletHoldsMoney(spaceId: UUID): Resource<Boolean> = Resource.success(false)

    /**
     * The address [userId]'s own wallet is paid at on [blockchain], for share links (decision 2026-11-06: an address
     * page is built from the wallet's record, never from what a phone sent). Null when the wallet isn't on that chain.
     */
    suspend fun depositAddress(userId: UserId, blockchain: String): String? = null
}

/** One payment into a wallet; [id] is its row in the history. */
data class IncomingTransfer(val id: UUID, val amount: WalletAmount, val at: Instant)

/** A space's wallet as spaces needs it: `SETTING_UP` until its owner's PIN and Circle made it, then `ACTIVE`. */
data class SpaceWalletSummary(
    val walletId: WalletId,
    val spaceId: UUID,
    val status: String,
    val signerId: UserId,
    /** The chains it can be paid on now. */
    val blockchains: List<String> = emptyList(),
) {
    val isActive: Boolean get() = status == "ACTIVE"
}

/**
 * Asked by the wallet about a space's wallet (Spaces phase 3): who may see it, sign for it and pay it, and what a
 * membership costs. Spaces implements it and its Koin module binds it, as chama does [PayoutApprovals]; spaces' ids
 * are UUIDs here, since spaces' api can't be named by this one.
 */
interface SpaceWalletPolicy {
    /** What [userId] is to the space: its owner, an admin (sees the wallet), a member (may pay it) or nothing. */
    suspend fun access(spaceId: UUID, userId: UserId): SpaceAccess

    /** The spaces whose wallet [userId] may see without signing for it (they are an admin), for W16. */
    suspend fun administered(userId: UserId): List<UUID>

    /** The space's owner and admins: who hears that its wallet is ready. */
    suspend fun team(spaceId: UUID): Set<UserId>

    /** The space's name, for the push that money arrived in its wallet; null when there is no such space. */
    suspend fun name(spaceId: UUID): String? = null

    /** The membership payment [paymentId] made for [payer] (SP13), while it can still be paid; null otherwise. */
    suspend fun membershipCharge(paymentId: UUID, payer: UserId): MembershipCharge?
}

/**
 * [MEMBER] only while the space is live and the person is in it with a membership that hasn't ended, not banned;
 * [OWNER] and [ADMIN] whatever the space's state (its wallet is set up before it goes live).
 */
enum class SpaceAccess { OWNER, ADMIN, MEMBER, NONE }

/** What a membership payment must be: exactly this, into this space's wallet. Never logged. */
data class MembershipCharge(val paymentId: UUID, val spaceId: UUID, val amountMinor: Long) {
    override fun toString(): String = "MembershipCharge($paymentId)"
}

/**
 * Asked by the wallet about the off-ramp sale a payment says it funds (W17/W4 `rampOrderId`; decision 2026-11-24, Cash
 * Out carries no wallet fee). Ramp implements it for its merchants' sales and payments for its partners' orders
 * (2026-12-31); each binds its own in Koin under its own name and answers for its own orders only. The wallet never
 * names either, and without a binding every payment is priced as it always was.
 */
fun interface RampSaleDeposits {
    /**
     * The sale [orderId] while it still waits for its USDC (`AWAITING_TRANSFER`, no transfer known, before its
     * deadline), or null: unknown, a purchase, already funded, expired, cancelled or the chain's USDC unknown.
     */
    suspend fun awaiting(orderId: UUID): SaleDeposit?

    /**
     * Whether [orderId] is one of this module's orders that takes exactly what [awaiting] says or nothing: the wallet
     * then refuses any other payment naming it (`wallet.ramp_order_mismatch`) instead of pricing it. True whatever the
     * order's state, for good. A merchant's sale answers false, since the ramp can refund a wrong payment from the
     * merchant's float; what reaches a partner's address is out of Circaso's hands.
     */
    suspend fun mustMatch(orderId: UUID): Boolean = false

    /**
     * Who sells in [orderId], whatever its state and for good; null when it isn't one of this module's sales. The
     * wallet refuses a payment naming a sale that is nobody's or isn't the payer's (`wallet.ramp_order_mismatch`):
     * nothing would ever match that USDC to an order, and at a partner's address nobody could give it back.
     */
    suspend fun payerOf(orderId: UUID): UserId? = null
}

/**
 * What funds one sale: exactly [amountMinor] of the USDC contract [tokenAddress] on [blockchain], from [payer]'s own
 * wallet to the merchant's float at [address], before [fundBy]. Never logged whole.
 */
data class SaleDeposit(
    val orderId: UUID,
    val payer: UserId,
    val blockchain: String,
    val address: String,
    val tokenAddress: String,
    val amountMinor: Long,
    val fundBy: Instant,
) {
    override fun toString(): String = "SaleDeposit($orderId)"
}

/** A transfer's facts for another module: who sent what to whom, from which chat, and where it stands. */
data class TransferSummary(
    val transferId: TransferId,
    /** The wallet it left: a person's id, or a group wallet's id ([fromGroupId] says which group). */
    val senderId: UserId,
    val recipientId: UserId?,
    val destinationAddress: String,
    val amount: WalletAmount,
    /** `AWAITING_SIGNATURE`, `SUBMITTED`, `CONFIRMED`, `FAILED` or `EXPIRED`. */
    val state: String,
    val chatId: ChatId?,
    /** Set when it left a group wallet (added 2026-11-03). */
    val fromGroupId: ChatId? = null,
    /** Set when it paid a group wallet. */
    val toGroupId: ChatId? = null,
    /** The person who signed it: the sender for a personal wallet, the group wallet's owner for a group's. */
    val signerId: UserId? = null,
    /** The approved payout request it pays, for a group wallet (W4 `payoutRequestId`). */
    val payoutRequestId: UUID? = null,
    /** The chain it moves on (added 2026-11-06, for receipts). */
    val blockchain: String? = null,
    /** The on-chain hash once Circle reports one. */
    val txHash: String? = null,
    val createdAt: Instant? = null,
    /** When its state last changed: for a `CONFIRMED` or `FAILED` transfer, when it settled. */
    val updatedAt: Instant? = null,
    /** The ramp order it funds (W4 `rampOrderId`, added 2026-11-23); opaque to the wallet. */
    val rampOrderId: UUID? = null,
    /** The contract of the coin that moves (added 2026-12-31): a symbol alone doesn't prove which coin it is. */
    val tokenAddress: String? = null,
)

/**
 * A group's wallet as chama needs it. [status] is `SETTING_UP` until the owner has set its PIN and Circle has made it,
 * then `ACTIVE`. [signerId] is the one person who can send from it (option A, decision 2026-11-03): whoever set the
 * PIN, after the admins approve.
 */
data class GroupWalletSummary(
    val walletId: WalletId,
    val chatId: ChatId,
    val status: String,
    val signerId: UserId,
) {
    val isActive: Boolean get() = status == "ACTIVE"
}

/**
 * Asked by the wallet before it prepares a payment from a group wallet (W4): money leaves a group wallet only for a
 * payout request the group's admins approved (option A). Chama implements it and its Koin module binds it, as
 * identity's `DeletionGuard` is implemented by wallet; the wallet's api can't name chama's request id type (chama's
 * api depends on this one), so it is a UUID.
 */
interface PayoutApprovals {
    /** The request [requestId] in [chatId] when it is `APPROVED` and not yet paid; null otherwise. */
    suspend fun approved(chatId: ChatId, requestId: UUID): ApprovedPayout?
}

/** What the admins approved: pay exactly this to exactly this payee. Never logged. */
data class ApprovedPayout(
    val requestId: UUID,
    val chatId: ChatId,
    val payeeUserId: UserId?,
    val payeeAddress: String?,
    /** USDC minor units. */
    val amountMinor: Long,
) {
    override fun toString(): String = "ApprovedPayout($requestId)"
}
