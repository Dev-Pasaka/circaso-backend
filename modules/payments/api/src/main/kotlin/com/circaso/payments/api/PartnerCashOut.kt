package com.circaso.payments.api

import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID

/**
 * Cash-out through a payment partner (E3, decision 2026-12-31), for the ramp, which has the app's cash-out routes. The
 * person sends their own USDC to the partner's address; Circaso never holds it. Errors carry [PaymentErrorCodes].
 */
interface PartnerCashOut {
    /**
     * Whether [userId] cashes out through a partner on [network]: the switch is open to them and a partner is set.
     * They then never go to a merchant, not even while the partner can't be reached.
     */
    suspend fun isOpenTo(userId: UserId, network: Network): Boolean

    /** What the person needs to know before they sell; null when [isOpenTo] is false. */
    suspend fun offer(userId: UserId, network: Network): CashOutOffer?

    suspend fun consent(userId: UserId, network: Network): Resource<CashOutConsent>

    /** Records that the person agreed to [version] of the wording; agreeing again keeps the first time. */
    suspend fun agree(
        userId: UserId,
        network: Network,
        version: String,
    ): Resource<CashOutConsent>

    suspend fun quote(request: CashOutAsk): Resource<CashOutQuote>

    /** Whose price of this module's [quoteId] is. Its order is made here when it is [userId]'s. */
    suspend fun quoteOwner(userId: UserId, quoteId: UUID): CashOutQuoteOwner

    /** Makes the order at the partner. The same quote again answers the same order and sends nothing. */
    suspend fun start(request: CashOutStart): Resource<CashOutOrder>

    /** Null when there is none or it is somebody else's. */
    suspend fun order(userId: UserId, orderId: UUID): CashOutOrder?

    /** Newest first. */
    suspend fun orders(
        userId: UserId,
        network: Network,
        limit: Int,
        after: CashOutCursor?,
    ): List<CashOutOrder>

    suspend fun cancel(userId: UserId, orderId: UUID): Resource<CashOutOrder>

    /** The order that keeps [userId] from starting another, on any network. */
    suspend fun openOrderId(userId: UserId): UUID?

    /** Whether [orderId] is one of this module's orders, whoever made it. */
    suspend fun isOrder(orderId: UUID): Boolean
}

/**
 * What stops a person from trading, asked of the module that keeps the block list and the identity checks (the ramp
 * binds it). Payments never depends on the ramp, so the question is declared here. An exception means nobody knows,
 * and is a refusal.
 */
interface CashOutPolicy {
    suspend fun standing(userId: UserId, network: Network): CashOutStanding

    /** Whether the person has an order of the other module's still open. */
    suspend fun hasOpenOrder(userId: UserId): Boolean
}

/** [NOBODY]: not a price of this module's, or one that is long over. */
enum class CashOutQuoteOwner { THEY, SOMEBODY_ELSE, NOBODY }

enum class CashOutStanding { CLEAR, BLOCKED, KYC_REQUIRED }

/** Told after an order moved, so that the person's app hears of it (the ramp binds it, with its frames). */
fun interface CashOutOrderListener {
    suspend fun orderMoved(order: CashOutOrder)
}

/** The codes of cash-out's refusals and the partner's identity check's; the ramp turns each into its own. */
object PaymentErrorCodes {
    const val UNAVAILABLE = "payments.unavailable"
    const val PARTNER_UNAVAILABLE = "payments.partner_unavailable"
    const val LIMIT_EXCEEDED = "payments.limit_exceeded"
    const val AMOUNT_INVALID = "payments.amount_invalid"
    const val CHAIN_UNSUPPORTED = "payments.chain_unsupported"
    const val ACCOUNT_RESTRICTED = "payments.account_restricted"
    const val BLOCKED = "payments.blocked"
    const val KYC_REQUIRED = "payments.kyc_required"
    const val PHONE_UNSUPPORTED = "payments.phone_unsupported"
    const val PHONE_NOT_YOURS = "payments.phone_not_yours"
    const val CONSENT_REQUIRED = "payments.consent_required"
    const val CONSENT_OUTDATED = "payments.consent_outdated"
    const val EMAIL_UNCONFIRMED = "payments.email_unconfirmed"
    const val WALLET_REQUIRED = "payments.wallet_required"
    const val QUOTE_NOT_FOUND = "payments.quote_not_found"
    const val QUOTE_EXPIRED = "payments.quote_expired"
    const val PRICE_CHANGED = "payments.price_changed"
    const val ORDER_IN_PROGRESS = "payments.order_in_progress"
    const val ORDER_NOT_FOUND = "payments.order_not_found"
    const val ORDER_NOT_CANCELLABLE = "payments.order_not_cancellable"
    const val PARTNER_KYC_REQUIRED = "payments.partner_kyc_required"
    const val PARTNER_KYC_REFUSED = "payments.partner_kyc_refused"
    const val PROMPT_NOT_AVAILABLE = "payments.prompt_not_available"
    const val CONFIRM_NOT_AVAILABLE = "payments.confirm_not_available"
    const val MPESA_CODE_INVALID = "payments.mpesa_code_invalid"
    const val MPESA_CODE_NOT_NEEDED = "payments.mpesa_code_not_needed"
    const val PARTNER_KYC_CLOSED = "payments.partner_kyc_closed"
    const val PARTNER_KYC_UNAVAILABLE = "payments.partner_kyc_unavailable"
}

/**
 * [limits] are the partner's live ones; null while it can't take a cash-out now. [partnerName] is what the person is
 * shown.
 */
data class CashOutOffer(
    val partnerName: String,
    val blockchains: List<String>,
    val limits: CashOutLimits?,
    val isConsentRequired: Boolean,
    val consentVersion: String,
    val isEmailConfirmed: Boolean,
) {
    val isAvailable: Boolean get() = limits != null
}

/** [receiveStep]: received amounts must be a multiple of it; null when any will do. */
data class CashOutLimits(
    val payMin: Money,
    val payMax: Money,
    val receiveMin: FiatAmount,
    val receiveMax: FiatAmount,
    val receiveStep: FiatAmount?,
)

/** What the partner is told about a person, for the app to list. */
enum class SharedDetail { EMAIL, IP_ADDRESS, COUNTRY, PHONE, WALLET_ADDRESS }

/** The wording in force and whether the person agreed to it. */
data class CashOutConsent(
    val partnerName: String,
    val version: String,
    val title: String,
    val text: String,
    val shares: List<SharedDetail>,
    val agreedAt: Instant?,
)

/** Exactly one of [receive] and [pay]: the side the person typed. [phone] null: they gave none. */
data class CashOutAsk(
    val userId: UserId,
    val network: Network,
    val blockchain: String,
    val receive: FiatAmount?,
    val pay: Money?,
    val phone: PhoneNumber?,
)

/** The partner's fees, already inside the price: never added to it, nor to each other. */
data class CashOutFees(val inFiat: List<FiatAmount>, val inCoin: List<Money>)

data class CashOutQuote(
    val quoteId: UUID,
    val network: Network,
    val blockchain: String,
    val partnerName: String,
    val pay: Money,
    val receive: FiatAmount,
    val fees: CashOutFees,
    val expiresAt: Instant,
)

/** [ipAddress] is the caller's, which the partner is told. */
class CashOutStart(
    val userId: UserId,
    val network: Network,
    val quoteId: UUID,
    val phone: PhoneNumber,
    val ipAddress: String,
) {
    override fun toString(): String = "CashOutStart($quoteId)"
}

/** Where a page of orders continues: after this order, going back in time. */
data class CashOutCursor(val createdAt: Instant, val orderId: UUID)

/**
 * An order as its person sees it. [state] is one of the ramp's words for a sale, or `CREATING`. [depositAddress] is
 * there only while the partner waits for the USDC and every check on its answer has passed.
 */
data class CashOutOrder(
    val orderId: UUID,
    val userId: UserId,
    val network: Network,
    val blockchain: String,
    val state: String,
    val failureReason: String?,
    val partnerName: String,
    val pay: Money,
    val receive: FiatAmount,
    val fees: CashOutFees,
    val maskedDestination: String,
    val depositAddress: String?,
    val payBy: Instant,
    /** The payout's own receipt. */
    val receipt: String?,
    /** The transaction that brought the USDC back. */
    val refundTxHash: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    override fun toString(): String = "CashOutOrder($orderId, $state)"
}
