package com.circaso.integrations.api

import com.circaso.shared.Asset
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import java.math.BigDecimal
import java.time.Instant

/** The payment partners this server offers, by the name staff's settings use. */
interface PaymentPartners {
    val names: List<String>

    fun named(name: String): PaymentPartner?
}

/**
 * A company that takes a user's USDC and pays shillings out for it. Its own words, ids of records and status names
 * stay in its adapter, except where a field says otherwise.
 *
 * Reads fail with an [IntegrationError]. A failure never carries the exception behind it as its cause: a partner's
 * address can hold a person's email, and causes are logged.
 */
interface PaymentPartner {
    /** Whether this server has its keys and it works on [network]. */
    fun isAvailable(network: Network): Boolean

    /** Buying USDC from it; null when it only pays out. */
    val topUps: TopUpPartner? get() = null

    // Reads: safe to repeat.

    suspend fun payoutRoutes(network: Network): Resource<List<PayoutRoute>>

    /** The partner's limits on [route] now. They move with rates and with who pays out, so they are never kept long. */
    suspend fun limits(network: Network, route: PayoutRoute): Resource<PartnerLimits>

    /** The live rate for [ask]: a price at the partner, never an order. */
    suspend fun quote(network: Network, ask: PayoutAsk): Resource<PartnerQuote>

    suspend fun order(network: Network, partnerOrderId: String): Resource<PartnerOrder>

    /** The order made with our [reference]; `Success(null)` only when the partner says there is none. */
    suspend fun orderByReference(network: Network, reference: String): Resource<PartnerOrder?>

    /**
     * Where a person stands with the partner's own identity check. **Asking tells the partner the person's email**, and
     * it may register them: only for somebody who agreed to that, every time. Otherwise safe to repeat.
     */
    suspend fun verification(network: Network, ask: PartnerVerificationAsk): Resource<PartnerVerification>

    // Never sent twice: called only through the payments module's record of such calls.

    suspend fun createOrder(network: Network, order: NewPartnerOrder): PartnerReply<PartnerOrder>

    /** Tells the partner which transaction paid for the order. */
    suspend fun confirmDeposit(
        network: Network,
        partnerOrderId: String,
        txHash: String,
    ): PartnerReply<PartnerOrder>

    suspend fun cancel(network: Network, partnerOrderId: String): PartnerReply<PartnerOrder>
}

/** [amounts] null asks about the person in general, rather than about one top-up. */
class PartnerVerificationAsk(val email: String, val countryIso: String, val amounts: PartnerUsdAmounts? = null) {
    override fun toString(): String = "PartnerVerificationAsk(***)"
}

/** What a top-up is worth in US dollars by the partner's own quote: [deposit] before its fees, [payout] after them. */
class PartnerUsdAmounts(val deposit: BigDecimal, val payout: BigDecimal) {
    override fun toString(): String = "PartnerUsdAmounts(***)"
}

/** How thorough the partner's check is; in order, so a later one covers an earlier one. */
enum class PartnerCheckLevel { BASIC, ADVANCED }

/**
 * The partner's own identity check of one person. [isOn] false: the partner doesn't check our people, and the rest says
 * nothing. [pageUrl] is the partner's page for the [PartnerCheckLevel.ADVANCED] check, null when it gave none. It is
 * personal and good for one visit: handed to its person and never stored or logged.
 */
class PartnerVerification(
    val isOn: Boolean,
    val passed: PartnerCheckLevel?,
    /** What the amounts asked about need; null when they need nothing. */
    val required: PartnerCheckLevel?,
    /** The person has no tries left there, and waiting gives them none. */
    val isLimitReached: Boolean,
    /** The partner is looking at what the person gave. */
    val isInProgress: Boolean,
    val pageUrl: String?,
) {
    override fun toString(): String = "PartnerVerification(***)"
}

/** How a call that must not be repeated ended. */
sealed interface PartnerReply<out T> {
    data class Accepted<T>(val value: T) : PartnerReply<T>

    /** The partner looked at it and said no: nothing was done. */
    data class Refused(val reason: PartnerRefusal) : PartnerReply<Nothing>

    /** The request provably never left this server. */
    data object NotSent : PartnerReply<Nothing>

    /** It may have been carried out. Read it back; never send it again. */
    data object Unknown : PartnerReply<Nothing>
}

enum class PartnerRefusal {
    BELOW_MINIMUM,
    ABOVE_MAXIMUM,
    AMOUNT_STEP,
    ROUTE_UNAVAILABLE,

    /** The partner has the route, but not for our account. */
    ROUTE_CLOSED_TO_US,

    /** The person would first have to type a code the partner sends them, which we don't offer. */
    ONE_TIME_CODE,
    ACCESS_DENIED,
    CREDENTIALS,

    /** The order has moved on from where this could be done. */
    WRONG_STATE,
    NO_SUCH_ORDER,
    OTHER,
}

/** What kind of place money is paid out to. */
enum class PayoutKind { MOBILE_MONEY, }

/** One way out: this coin on this chain, paid out as [kind] in [countryIso]. */
data class PayoutRoute(
    val blockchain: String,
    val asset: Asset,
    /** The coin's contract as the partner knows it; it must be ours before any money moves. */
    val tokenAddress: String,
    val kind: PayoutKind,
    /** ISO 3166-1 alpha-2 (`KE`). */
    val countryIso: String,
    /** ISO 4217 (`KES`). */
    val currency: String,
    /**
     * Whose network a mobile-money route pays to, in our words; null for other kinds, or when the partner's code isn't
     * one we know.
     */
    val operator: MobileOperator?,
    /** The partner's own code for the operator, handed back to it as it is. */
    val carrier: String?,
)

/** Where money is paid out to. Sealed so that another kind is a new class, never a guess. */
sealed interface PayoutDestination {
    val kind: PayoutKind

    class MobileMoney(val phone: PhoneNumber) : PayoutDestination {
        override val kind = PayoutKind.MOBILE_MONEY

        override fun toString(): String = "MobileMoney(***)"
    }
}

/** The side of the trade the person typed. */
sealed interface PayoutAmount {
    data class Receive(val amount: FiatAmount) : PayoutAmount

    data class Pay(val amount: Money) : PayoutAmount
}

data class PayoutAsk(val route: PayoutRoute, val amount: PayoutAmount)

/** What one order may be, on each side. */
data class PartnerLimits(
    val payMin: Money,
    val payMax: Money,
    val receiveMin: FiatAmount,
    val receiveMax: FiatAmount,
    /** Received amounts must be a multiple of this; null when any will do. */
    val receiveStep: FiatAmount?,
)

/** What the partner asks for beside the quote before it makes an order. */
enum class PartnerNeed { PAYEE_PHONE, REFUND_ADDRESS }

/** One of the partner's fees, already inside the quote's amounts. */
data class PartnerFee(val label: String, val amount: FiatAmount)

/** One of the partner's fees taken in the coin. To be shown beside [PartnerQuote.pay], which already holds it. */
data class PartnerCoinFee(val label: String, val amount: Money)

data class PartnerQuote(
    val partnerQuoteId: String,
    val expiresAt: Instant,
    val pay: Money,
    val receive: FiatAmount,
    val fees: List<PartnerFee>,
    val needs: Set<PartnerNeed>,
    /** Fees taken in the coin, apart from [fees]: no partner's rate turns one into the other. Never added to [pay]. */
    val coinFees: List<PartnerCoinFee> = emptyList(),
)

/** What the partner is told about the person. Never stored whole and never logged. */
class PartnerCustomer(
    val email: String,
    val countryIso: String,
    val ipAddress: String,
    val walletAddress: String,
) {
    override fun toString(): String = "PartnerCustomer(***)"
}

class NewPartnerOrder(
    /** Our order's id, which the partner echoes. */
    val reference: String,
    val quote: PartnerQuote,
    val ask: PayoutAsk,
    val destination: PayoutDestination,
    val customer: PartnerCustomer,
) {
    override fun toString(): String = "NewPartnerOrder($reference)"
}

enum class PartnerOrderStatus {
    AWAITING_DEPOSIT,
    CHECKING_DEPOSIT,
    PAYING_OUT,

    /** A payout attempt failed; the partner may still pay or refund. */
    PAYOUT_DELAYED,
    COMPLETED,
    REFUNDING,
    REFUNDED,
    EXPIRED,
    CANCELLED,
    DEPOSIT_INVALID,

    /** A status we don't know. Never treated as final, and always worth an alert. */
    UNRECOGNISED,
}

class PartnerOrder(
    val partnerOrderId: String,
    val reference: String?,
    val status: PartnerOrderStatus,
    /** The partner's own word for [status], for staff to read. Nothing decides by it. */
    val rawStatus: String,
    /** Whether the order was made at the quote's price; null when read later. */
    val isQuoteHonoured: Boolean?,
    val pay: Money,
    val receive: FiatAmount,
    val depositAddress: String?,
    /** Exactly what must arrive at [depositAddress]. */
    val depositAmount: Money?,
    val expiresAt: Instant?,
    val updatedAt: Instant,
    val depositTxHash: String?,
    /** The payout's own receipt (an M-Pesa code). */
    val payoutReference: String?,
    val refundTxHash: String?,
) {
    override fun toString(): String = "PartnerOrder($partnerOrderId, $status)"
}

/**
 * Told that an order moved at a partner. A doorbell: it carries ids only, and what happened is read from the partner.
 * An error makes the partner ring again.
 */
interface PaymentPartnerNotifications {
    suspend fun onOrderChanged(
        partner: String,
        network: Network,
        partnerOrderId: String,
        reference: String?,
    ): Resource<Unit>
}
