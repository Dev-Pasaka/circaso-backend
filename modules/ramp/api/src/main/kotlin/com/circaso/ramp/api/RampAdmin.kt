package com.circaso.ramp.api

import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID

// The ramp's staff contract (decision 2026-11-22), for the ops module behind the ops gateway only: partner approval,
// each network's ramp settings (which live in the database, not the environment), who may trade while the ramp is in
// PREVIEW, and the orders waiting for a person. Nothing here ever carries a merchant's credential or a payer's number.

/** A merchant's float wallet on one network. */
data class OpsMerchantWallet(val network: Network, val blockchain: String, val address: String)

/**
 * A subject's identity verification in one provider environment ([environment]: `SANDBOX` or `LIVE`; a network's
 * settings name the one it trusts). [status]: `PENDING`, `IN_REVIEW`, `VERIFIED`, `DECLINED` or `EXPIRED`; someone who
 * never started has none. [reason] is the ramp's own code (`document`, `identity_in_use`, `blocked`,
 * `identity_unconfirmed`, `identity_changed`, …).
 * [hasIdentity] says an identity key is held (a live approval); the key itself, like the document, never leaves the ramp.
 */
data class OpsRampVerification(
    val environment: String,
    val status: String,
    val reason: String?,
    val provider: String,
    val attempts: Int,
    val hasIdentity: Boolean,
    val startedAt: Instant?,
    val verifiedAt: Instant?,
    val updatedAt: Instant,
    /**
     * The verification is held from the person the account was verified as, so [RampAdmin.keepVerifiedUser] (or the
     * merchant's) settles it and a reset is refused.
     */
    val canKeepOwner: Boolean,
    /**
     * Somebody was verified on this account, so its reset takes two ADMINs: [RampAdmin.resetUserVerification] refuses,
     * and [RampAdmin.resetVerifiedUser] does it once the ops module has both. False while [canKeepOwner], which
     * neither resets.
     */
    val resetNeedsApproval: Boolean,
    /** Checks the provider decided, out of the five an account gets; after those only a reset gives it more. */
    val finishedChecks: Int = 0,
)

/**
 * An account of ours a held person was matched with. [type] is `USER` or `MERCHANT`, [id] its id; [isRecovery] says it
 * was in a check to recover that account. [verifiedAt] is when it was verified, null when it isn't. [isBlocked]:
 * barred, or a merchant refused as a barred person. [isSuspended]: a merchant staff suspended, which doesn't stop a clearing.
 */
data class OpsOtherAccount(
    val type: String,
    val id: UUID,
    val isRecovery: Boolean,
    val verifiedAt: Instant?,
    val isBlocked: Boolean,
    val isSuspended: Boolean,
)

/**
 * One thing that holds a verified person back from a payment partner. [kind]: `DUPLICATE`, `OTHER_IDENTITY`,
 * `BLOCKLIST`, `ATTACK`, `ATTACK_SIGN`, `AGE`, `SCREENING`, `SUSPICIOUS` or `UNKNOWN`. [check], where it was seen:
 * `DOCUMENT`, `SELFIE`, `FACE_MATCH`, `DEVICE` or `SCREENING`. [other] is null where nobody of ours is behind it.
 * [isHidden]: the provider may mean somebody it doesn't name.
 */
data class OpsHoldCause(
    val kind: String,
    val check: String,
    val isClearable: Boolean,
    val isHidden: Boolean,
    val other: OpsOtherAccount?,
)

/** Who last cleared this approval, and when. It may not cover what holds the person now. */
data class OpsPersonClearance(val by: String, val at: Instant)

/**
 * Why a verified person can't be named to a payment partner, as their identity provider says now. [problem] is
 * `seen_elsewhere`, `suspect` or null. [version] names these very causes of this very approval, for
 * [RampAdmin.clearPersonHold]; [obstacle] is the error that would answer now, null when it can be cleared.
 */
data class OpsPersonHold(
    val userId: UserId,
    val isHeld: Boolean,
    val problem: String?,
    val version: String,
    val approvedAt: Instant?,
    val readAt: Instant,
    val causes: List<OpsHoldCause>,
    val obstacle: String?,
    val clearance: OpsPersonClearance?,
)

/** A user barred from the ramp. [reason]: `OPS`, `REVERSAL`, or `IDENTITY` (they verified as a barred identity). */
data class OpsRampBlock(
    val blockId: UUID,
    val userId: UserId,
    val reason: String,
    val note: String,
    val createdBy: String,
    val createdAt: Instant,
)

/** Where a page of blocks continues: after the block made at [at] with [blockId]. */
data class OpsRampBlockCursor(val at: Instant, val blockId: UUID)

/** A user's ramp verification in each environment they have one, and their block when they are barred. */
data class OpsRampUserVerification(
    val userId: UserId,
    val verifications: List<OpsRampVerification>,
    val block: OpsRampBlock?,
)

/**
 * A partner merchant as staff see it. [state] is `NEW`, `APPLIED`, `APPROVED` or `SUSPENDED`. [paymentsConnected] says
 * whether the merchant has stored a payment account; what it is stays sealed. [verifications] is their identity
 * verification in each provider environment they have one. [merchantType], [orderLimitMinor] and the two `offers`
 * are what the merchant engine reads (decision 2026-11-23).
 */
data class OpsMerchant(
    val merchantId: MerchantId,
    val email: String,
    val displayName: String,
    val contactPhone: String,
    val state: String,
    val onlineUntil: Instant?,
    val paymentsConnected: Boolean,
    val wallets: List<OpsMerchantWallet>,
    val approvedBy: String?,
    val approvedAt: Instant?,
    val createdAt: Instant,
    val verifications: List<OpsRampVerification> = emptyList(),
    /** `INDIVIDUAL` or `BUSINESS`, set by staff: it decides the order limit the merchant starts with. */
    val merchantType: String = "INDIVIDUAL",
    /** Staff's own limit for this merchant, KES minor units; null: their type's default from the engine settings. */
    val orderLimitMinor: Long? = null,
    /** The merchant's own switches on the portal: which directions they take orders in. */
    val offersOnRamp: Boolean = true,
    val offersOffRamp: Boolean = false,
    /** Online until the merchant stops it: [onlineUntil] is then null (decision 2026-11-23). */
    val onlineOpenEnded: Boolean = false,
    /** Why the merchant's last session ended (`STOPPED`, `RESTART`, ...); null while online or when not known. */
    val offlineReason: String? = null,
) {
    override fun toString(): String = "OpsMerchant($merchantId, $state)"
}

/**
 * One network's ramp settings. [state] is `OFF`, `PREVIEW` or `ON`. Amounts are KES minor units. [version] rises on
 * each change: sent back with an update, a change made meanwhile is refused instead of overwritten (null: save over
 * whatever is there). [walletSetId], [updatedBy], [updatedAt] and [collectionsProviders] are read-only.
 */
data class OpsRampSettings(
    val network: Network,
    val state: String,
    val chains: List<String>,
    val orderMinMinor: Long,
    val orderMaxMinor: Long,
    val dailyLimitMinor: Long,
    val promptsPerHour: Int,
    val feeBps: Int,
    val merchantShareBps: Int,
    val feeSettleHourUtc: Int,
    val quoteSeconds: Int,
    val paymentWindowSeconds: Int,
    val kycRequired: Boolean,
    val callbackBaseUrl: String,
    /** Which collections provider sends this network's M-Pesa prompts: one of [collectionsProviders]. */
    val collectionsProvider: String,
    /**
     * The least a merchant's prepaid service balance at the provider must hold for them to go online, in KES minor
     * units; 0 switches the check off. Always set on a read; null on an update leaves it as it is.
     */
    val providerFeeFloorMinor: Long? = null,
    val version: Long? = null,
    val walletSetId: String? = null,
    val updatedBy: String? = null,
    val updatedAt: Instant? = null,
    /** Read-only: the providers this server offers, to choose [collectionsProvider] from. */
    val collectionsProviders: List<String> = emptyList(),
    // The identity settings. Always set on a read; null on an update leaves that one as it is.
    /** Who runs the identity checks: one of [kycProviders]. */
    val kycProvider: String? = null,
    /** `SANDBOX` or `LIVE`: which side of the provider this network's checks run in, and whose approvals it trusts. */
    val kycEnvironment: String? = null,
    /** The provider's workflow for a user; empty: users can't be verified on this network yet. */
    val kycWorkflowUser: String? = null,
    /** The provider's workflow for a merchant; empty: merchants can't be verified on this network yet. */
    val kycWorkflowMerchant: String? = null,
    /** The provider's workflow for an account-recovery check (live only); empty: none can be started. */
    val kycWorkflowRecovery: String? = null,
    /** The merchant portal's origin: where the provider's hosted page sends a merchant back to. */
    val merchantPortalUrl: String? = null,
    /** How many checks one person may start in a day (1 to 20). */
    val kycAttemptsPerDay: Int? = null,
    /** Hours a started check may stay unfinished before it is marked expired (1 to 672). */
    val kycPendingHours: Int? = null,
    /** Read-only: the KYC providers this server offers, to choose [kycProvider] from. */
    val kycProviders: List<String> = emptyList(),
    // Selling (2026-11-23). Always set on a read; null on an update leaves that one as it is.
    /** Selling's own switch: `OFF`, `PREVIEW` (the same list as buying's) or `ON`. */
    val offRampState: String? = null,
    /** Selling's limits on what the user receives, KES minor units. */
    val offRampMinMinor: Long? = null,
    val offRampMaxMinor: Long? = null,
    val offRampDailyLimitMinor: Long? = null,
    /** How long a sale waits for the user's USDC (60 to 3600 seconds). */
    val transferWindowSeconds: Int? = null,
    /** How long a sale whose payout provably didn't go out is retried with its merchant before a refund (60 to 86400). */
    val payoutWindowSeconds: Int? = null,
    /** Staff's payout fee table, used only when the provider's own published table can't be read; empty: none. */
    val payoutFeeBands: List<OpsPayoutFeeBand>? = null,
    /**
     * Staff's collection fee table (2026-11-24): PayHero's charge for one M-Pesa prompt, used only when PayHero's own
     * published table can't be read; empty: none, and purchases aren't quoted then. Null on an update: unchanged.
     */
    val collectionFeeBands: List<OpsPayoutFeeBand>? = null,
    /** Below this payout balance a merchant's portal flags `payout_balance_low`, KES minor units; 0: never. */
    val payoutBalanceLowMinor: Long? = null,
    /** Hours before a merchant's new withdrawal address can be used (0 to 720); null on an update: unchanged. */
    val withdrawDestinationDelayHours: Int? = null,
    /** The smallest float withdrawal, USDC minor units. */
    val withdrawMinMinor: Long? = null,
    /** The most a merchant may withdraw in a Nairobi day, USDC minor units; 0: no cap. */
    val withdrawDailyMaxMinor: Long? = null,
    /** Days an open-ended trading session survives server restarts without the PIN (1 to 90); null: unchanged. */
    val onlineSessionMaxDays: Int? = null,
    /**
     * Buying's fee bands by the order's KES amount (2026-11-24): the band what the user pays falls in sets [feeBps]
     * for the whole amount. Always set on a read (one band when the fee is flat); null on an update keeps them, unless
     * [feeBps] changed, which then sets both directions to one band at it (what an older admin meant).
     */
    val onRampFeeBands: List<OpsRampFeeBand>? = null,
    /** Selling's own bands, by the KES value of the USDC sold (what its fee is charged on); as [onRampFeeBands]. */
    val offRampFeeBands: List<OpsRampFeeBand>? = null,
)

/**
 * One band of a ramp fee: an order of at least [fromMinor] and below [toMinor] (null: no end) KES minor units pays
 * [feeBps] of its whole amount. From 0 upward, no gaps or overlaps, the last open-ended, each 0 to 500 bps.
 */
data class OpsRampFeeBand(val fromMinor: Long, val toMinor: Long?, val feeBps: Int)

/**
 * One band of a staff fee table (payouts, or collections since 2026-11-24): an amount up to [upToMinor] (inclusive)
 * costs [feeMinor]. KES minor units.
 */
data class OpsPayoutFeeBand(val upToMinor: Long, val feeMinor: Long)

/**
 * The providers' own fee tables for one network (2026-11-24), as this server holds them, beside staff's fallback
 * tables: [collection] is the collections provider's prompt fee (buying), [payout] the payout fee (selling). A table
 * is null when the provider publishes none or it can't be read now.
 */
data class OpsProviderFeeTables(
    val network: Network,
    val provider: String,
    val collection: OpsProviderFeeTable?,
    val payout: OpsProviderFeeTable?,
    val collectionFallback: List<OpsPayoutFeeBand>,
    val payoutFallback: List<OpsPayoutFeeBand>,
)

/**
 * One provider table: bands of whole shillings, both ends included, in KES minor units. A payout band's fee slides
 * from [OpsProviderFeeTableBand.feeFromMinor] at its first amount to [OpsProviderFeeTableBand.feeToMinor] at its
 * last; a collection band's two are equal. [source] is `LIVE` (fetched for this read) or `CACHED`, [asOf] when it was
 * fetched from the provider.
 */
data class OpsProviderFeeTable(val bands: List<OpsProviderFeeTableBand>, val source: String, val asOf: Instant)

data class OpsProviderFeeTableBand(
    val fromMinor: Long,
    val toMinor: Long,
    val feeFromMinor: Long,
    val feeToMinor: Long,
)

data class OpsRampSettingsChange(val before: OpsRampSettings, val after: OpsRampSettings)

/** Someone who may trade on [network] while its ramp is in `PREVIEW`. */
data class OpsRampPreviewAccess(
    val userId: UserId,
    val network: Network,
    val grantedBy: String?,
    val at: Instant,
)

/** An order as staff see it: no payer number, no receipt. Amounts are minor units. */
data class OpsRampOrder(
    val orderId: RampOrderId,
    val network: Network,
    val userId: UserId,
    val merchantId: MerchantId,
    val merchantName: String,
    val state: String,
    val blockchain: String,
    val fiatCurrency: String,
    val fiatAmountMinor: Long,
    val assetAmountMinor: Long,
    val feeMinor: Long,
    val failureReason: String?,
    val custodyTxId: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    /** `ON_RAMP` or `OFF_RAMP` (a sale). */
    val direction: String = "ON_RAMP",
    /**
     * The M-Pesa provider's fee the customer paid (2026-11-24): PayHero's prompt fee inside [fiatAmountMinor] when
     * buying, the payout fee on top when selling. A sale: what the merchant's wallet received; the payouts.
     */
    val providerFeeMinor: Long = 0,
    val fundedMinor: Long? = null,
    val payoutAttempts: Int = 0,
    /** A sale's latest payout: `SENDING`, `ACCEPTED`, `UNKNOWN`, `NOT_SENT:…`, `FAILED:…` or `PAID`. */
    val payoutOutcome: String? = null,
    /** Whether an M-Pesa receipt is on the order (it itself never leaves the ramp here). */
    val hasReceipt: Boolean = false,
    /** The rate (KES per USDC) and how it was made; see [OpsRampMerchantOrder.rateSource]. */
    val rate: String? = null,
    val rateSource: String? = null,
    val referenceRate: String? = null,
    val spreadBps: Int? = null,
    /** Where [providerFeeMinor] came from: `LIVE`, `CACHED` or `STAFF_TABLE` (null before it was recorded). */
    val providerFeeSource: String? = null,
    /** A sale: the provider's tariff when the payout was sent. */
    val providerFeeActualMinor: Long? = null,
) {
    override fun toString(): String = "OpsRampOrder($orderId, $state)"
}

/** RO4's answer: the order as it stands now, and what the provider said (`queued` for a re-check). */
data class OpsRampResolved(val order: OpsRampOrder, val providerSaid: String?)

/** RO4's outcomes. */
object RampResolutions {
    const val MARK_PAID = "MARK_PAID"
    const val REFUND = "REFUND"
    const val RECHECK = "RECHECK"
    val ALL: List<String> = listOf(MARK_PAID, REFUND, RECHECK)
}

/**
 * Staff's view of the ramp. Errors: `ramp.merchant_not_found` (404), `ramp.merchant_not_ready` (409: approving a
 * merchant who hasn't applied), `ramp.merchant_kyc_required` (409: approving one whose identity isn't verified),
 * `ramp.settings_invalid` (400, the field named in the details) and `ramp.settings_changed` (409).
 */
interface RampAdmin {
    /** Merchants, newest first; [before] is the last id of the previous page. */
    suspend fun merchants(before: MerchantId?, limit: Int): List<OpsMerchant>

    /** Where a security notice to the merchant goes: the address they sign in with. Null: no such merchant. */
    suspend fun merchantEmail(merchantId: MerchantId): String?

    /**
     * Partner approval: an `APPLIED` or `SUSPENDED` merchant becomes `APPROVED`. Approving twice changes nothing.
     * Refused with `ramp.merchant_kyc_required` while the merchant's identity isn't verified on a network whose ramp
     * is open and requires KYC.
     */
    suspend fun approve(merchantId: MerchantId, by: UUID): Resource<OpsMerchant>

    /** Suspends the merchant and takes them offline at once; their open orders still finish. */
    suspend fun suspend(merchantId: MerchantId, by: UUID): Resource<OpsMerchant>

    suspend fun settings(network: Network): OpsRampSettings

    /**
     * Replaces one network's settings. A chain must belong to the network; the fee is 0 to 500 basis points, the
     * merchant's share 0 to 10 000; KYC can't be switched off on mainnet; the collections provider must be one this
     * server offers. In force everywhere within ten seconds, with no restart.
     */
    suspend fun updateSettings(settings: OpsRampSettings, by: UUID): Resource<OpsRampSettingsChange>

    /** The providers' own fee tables for [network] and staff's fallback tables beside them (2026-11-24). */
    suspend fun providerFeeTables(network: Network): OpsProviderFeeTables

    suspend fun previewAccess(network: Network): List<OpsRampPreviewAccess>

    /** Lets [userId] trade on [network] while its ramp is in `PREVIEW`, or takes that away; true when it changed. */
    suspend fun setPreviewAccess(
        userId: UserId,
        network: Network,
        enabled: Boolean,
        by: UUID,
    ): Boolean

    /** Orders in `REVIEW` on [network] (both when null), oldest first; [after] is the last id of the previous page. */
    suspend fun ordersInReview(
        network: Network?,
        after: RampOrderId?,
        limit: Int,
    ): List<OpsRampOrder>

    /**
     * What every merchant did on [network] in [period] (this Nairobi month when null): the approved merchants, and
     * any other with an order in the period. The totals are the sum of the rows.
     */
    suspend fun overview(network: Network, period: OpsRampPeriod?): OpsRampOverview

    /**
     * One merchant on [network] in [period] (this Nairobi month when null), with the same figures their own earnings
     * overview shows. `ramp.merchant_not_found` when there is no such merchant.
     */
    suspend fun merchantSummary(
        merchantId: MerchantId,
        network: Network,
        period: OpsRampPeriod?,
    ): Resource<OpsRampMerchantSummary>

    /**
     * The merchant's orders on [network], newest first: made in [period] (any day when null), in [state] (any when
     * null; an [RampOrderStates] name). [after] is the last order of the previous page.
     */
    suspend fun merchantOrders(
        merchantId: MerchantId,
        network: Network,
        period: OpsRampPeriod?,
        state: String?,
        after: OpsRampOrderCursor?,
        limit: Int,
    ): Resource<List<OpsRampMerchantOrder>>

    /**
     * The merchant's float withdrawals on [network], newest first (at most [limit]), and every withdrawal address they
     * saved there, removed ones too (2026-11-24). `ramp.merchant_not_found` when there is no such merchant.
     */
    suspend fun merchantWithdrawals(
        merchantId: MerchantId,
        network: Network,
        limit: Int,
    ): Resource<OpsRampWithdrawals>

    /** A user's ramp verification in each provider environment, and their block. Someone unknown has neither. */
    suspend fun userVerification(userId: UserId): OpsRampUserVerification

    /** The users barred from the ramp, newest first; [after] is the last block of the previous page. */
    suspend fun blocks(after: OpsRampBlockCursor?, limit: Int): List<OpsRampBlock>

    /**
     * Bars [userId] from the ramp, and with them the identity they verified with, so the same person can't come back
     * on a new account. Barring someone already barred answers the block there is, and tries again to learn whose
     * document it is where nobody could say.
     */
    suspend fun block(
        userId: UserId,
        note: String,
        by: UUID,
    ): Resource<OpsRampBlock>

    /** Lifts the user's block and the identity blocks that came from it; true when there was one. */
    suspend fun unblock(userId: UserId, by: UUID): Boolean

    /**
     * Removes a user's verification in [environment] (`SANDBOX` or `LIVE`), freeing the identity it holds, so the
     * person can verify again on this account or another; true when there was one. A reset hands the account to
     * whoever verifies next, so it is refused with `ramp.verification_held` while [OpsRampVerification.canKeepOwner]
     * ([keepVerifiedUser] comes first) and with `ramp.verification_reset_needs_approval` while
     * [OpsRampVerification.resetNeedsApproval].
     */
    suspend fun resetUserVerification(
        userId: UserId,
        environment: String,
        by: UUID,
    ): Resource<Boolean>

    /** The same for a merchant. `ramp.merchant_not_found` when there is no such merchant. */
    suspend fun resetMerchantVerification(
        merchantId: MerchantId,
        environment: String,
        by: UUID,
    ): Resource<Boolean>

    /**
     * Settles a user's held verification ([OpsRampVerification.canKeepOwner]) for the person the account was
     * verified as: the new approval is dropped and the owner keeps the account, `VERIFIED` or `EXPIRED` as their own
     * approval is at the provider now. [updatedAt] is the one staff read; `ramp.verification_changed` when it moved
     * since, `ramp.verification_not_held` for any other row, and `ramp.kyc_unavailable`, with nothing changed, while
     * the provider can't be asked. The row afterwards.
     */
    suspend fun keepVerifiedUser(
        userId: UserId,
        environment: String,
        updatedAt: Instant,
    ): Resource<OpsRampVerification>

    /** The same for a merchant. `ramp.merchant_not_found` when there is no such merchant. */
    suspend fun keepVerifiedMerchant(
        merchantId: MerchantId,
        environment: String,
        updatedAt: Instant,
    ): Resource<OpsRampVerification>

    /**
     * Why a verified user is held back from a payment partner, asked of the provider now; nothing is changed.
     * `ramp.person_not_verified`, or `ramp.kyc_unavailable` while it can't be asked.
     */
    suspend fun personHold(userId: UserId): Resource<OpsPersonHold>

    /**
     * Clears what holds the user back, for the approval and the causes [version] names and no others. It lets the
     * partner be asked: no verification, badge or block changes. `ramp.person_hold_changed` when it isn't what was
     * read any more, or [OpsPersonHold.obstacle].
     */
    suspend fun clearPersonHold(
        userId: UserId,
        version: String,
        by: UUID,
    ): Resource<OpsPersonHold>

    /**
     * The reset two ADMINs agreed on ([OpsRampVerification.resetNeedsApproval]); the caller holds their agreement. Only
     * the verification as it was read at [updatedAt] is removed: `ramp.verification_changed` when it moved since, and
     * `ramp.verification_held` whoever agrees. False when there is nothing left to remove, so it can be asked again.
     */
    suspend fun resetVerifiedUser(
        userId: UserId,
        environment: String,
        updatedAt: Instant,
    ): Resource<Boolean>

    /** The same for a merchant. `ramp.merchant_not_found` when there is no such merchant. */
    suspend fun resetVerifiedMerchant(
        merchantId: MerchantId,
        environment: String,
        updatedAt: Instant,
    ): Resource<Boolean>

    /**
     * Whether [resetVerifiedUser] would remove something now, before a second ADMIN is asked: its errors (a
     * verification that is gone has changed), or `ramp.verification_approval_not_needed` when one ADMIN is enough.
     */
    suspend fun checkVerifiedUserReset(
        userId: UserId,
        environment: String,
        updatedAt: Instant,
    ): Resource<Unit>

    /** The same for a merchant. `ramp.merchant_not_found` when there is no such merchant. */
    suspend fun checkVerifiedMerchantReset(
        merchantId: MerchantId,
        environment: String,
        updatedAt: Instant,
    ): Resource<Unit>

    /**
     * RO4 (2026-11-23): resolves an order in `REVIEW`, in either direction. [resolution] is one of
     * [RampResolutions.ALL]; `MARK_PAID` needs the M-Pesa [receipt] staff saw. A sale marked paid completes; a sale
     * refunded sends its USDC back to the user (the ops process does it); a purchase marked paid is released; a
     * purchase refunded closes unreleased. `RECHECK` asks the app's process to ask the provider again (it alone holds
     * the merchant's keys). Errors: `ramp.order_not_found`, `ramp.resolution_invalid`, `ramp.receipt_required`,
     * `ramp.payout_may_be_paid`.
     */
    suspend fun resolve(
        orderId: RampOrderId,
        resolution: String,
        receipt: String?,
        by: UUID,
    ): Resource<OpsRampResolved>
}

/** The provider environments a verification can be in, as [RampAdmin.resetUserVerification] takes them. */
object RampKycEnvironments {
    val ALL: List<String> = listOf("SANDBOX", "LIVE")
}

/** The states an order can be in, as [RampAdmin.merchantOrders] takes them. */
object RampOrderStates {
    val ALL: List<String> =
        listOf(
            "RESERVED",
            "PAYMENT_REQUESTED",
            "PAID",
            "RELEASING",
            "COMPLETED",
            "EXPIRED",
            "CANCELLED",
            "FAILED",
            "REVIEW",
            "AWAITING_TRANSFER",
            "FUNDED",
            "PAYING_OUT",
            "REFUNDING",
            "REFUNDED",
        )
}

/** One merchant's float withdrawals and saved addresses on a network, for staff (2026-11-24). */
data class OpsRampWithdrawals(
    val withdrawals: List<OpsRampWithdrawal>,
    val destinations: List<OpsRampWithdrawalDestination>,
)

/** A float withdrawal: `REQUESTED`, `SENT`, `COMPLETED` or `FAILED` (with [failureReason]); amounts in USDC. */
data class OpsRampWithdrawal(
    val withdrawalId: UUID,
    val state: String,
    val amount: RampAmount,
    val blockchain: String,
    val destinationAddress: String,
    val destinationLabel: String,
    val txHash: String?,
    val explorerUrl: String?,
    val failureReason: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val closedAt: Instant?,
)

/** An address a merchant saved: usable from [usableAt]; [removedAt] once they removed it. */
data class OpsRampWithdrawalDestination(
    val destinationId: UUID,
    val label: String,
    val address: String,
    val blockchain: String,
    val createdAt: Instant,
    val usableAt: Instant,
    val removedAt: Instant?,
    /** Frozen by a "This wasn't me" lock while it was cooling off (2026-11-24): never usable. */
    val frozenAt: Instant? = null,
)
