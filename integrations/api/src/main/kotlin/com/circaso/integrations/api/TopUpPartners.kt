package com.circaso.integrations.api

import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant

/**
 * The other way round at a [PaymentPartner]: it takes a person's shillings over M-Pesa and sends USDC straight to their
 * own wallet. Circaso holds neither. Its words, ids and failures are kept as [PaymentPartner]'s are.
 *
 * A [PayoutRoute] names the same two ends here: the coin and the chain it is sent on, and where the shillings come from.
 */
interface TopUpPartner {
    // Reads: safe to repeat.

    suspend fun routes(network: Network): Resource<List<PayoutRoute>>

    /** The partner's limits on [route] now, never kept long. */
    suspend fun limits(network: Network, route: PayoutRoute): Resource<TopUpLimits>

    /** Whether the partner lists a one-time code for paying in, for staff. What a price asks for is what counts. */
    suspend fun oneTimeCode(network: Network): Resource<OneTimeCode>

    /** The live rate for [ask]: a price at the partner, never an order. */
    suspend fun quote(network: Network, ask: TopUpAsk): Resource<TopUpQuote>

    suspend fun order(network: Network, partnerOrderId: String): Resource<TopUpOrder>

    /** The order made with our [reference]; `Success(null)` only when the partner says there is none. */
    suspend fun orderByReference(network: Network, reference: String): Resource<TopUpOrder?>

    // Never sent twice: called only through the payments module's record of such calls.

    suspend fun create(network: Network, order: NewTopUpOrder): PartnerReply<TopUpOrder>

    /** Has an M-Pesa prompt sent to the payer's phone. Each one is another request for the same money. */
    suspend fun prompt(network: Network, partnerOrderId: String): PartnerReply<TopUpOrder>

    /** Tells the partner that the person says they paid. */
    suspend fun confirm(network: Network, partnerOrderId: String): PartnerReply<TopUpOrder>

    suspend fun cancel(network: Network, partnerOrderId: String): PartnerReply<TopUpOrder>
}

/** A code the payer would have to type before an M-Pesa prompt is sent, as far as the partner's list tells. */
enum class OneTimeCode {
    NOT_LISTED,

    /** Listed beside the plain prompt; only a price tells which of them it is. */
    POSSIBLE,

    /** The only way listed. */
    REQUIRED,

    /** The partner doesn't say. */
    UNKNOWN,
}

/** The side of a top-up the person typed. */
sealed interface TopUpAmount {
    data class Pay(val amount: FiatAmount) : TopUpAmount

    data class Receive(val amount: Money) : TopUpAmount
}

data class TopUpAsk(val route: PayoutRoute, val amount: TopUpAmount)

/** What one top-up may be, on each side. */
data class TopUpLimits(
    val payMin: FiatAmount,
    val payMax: FiatAmount,
    /** Paid amounts must be a multiple of this; null when any will do. */
    val payStep: FiatAmount?,
    val receiveMin: Money,
    val receiveMax: Money,
)

/** What the partner asks for beside the quote before it makes a top-up's order. */
enum class TopUpNeed { PAYER_PHONE, CARRIER, WALLET_ADDRESS }

data class TopUpQuote(
    val partnerQuoteId: String,
    val expiresAt: Instant,
    /** What leaves the person's M-Pesa, every fee inside. */
    val pay: FiatAmount,
    /** What reaches their wallet. */
    val receive: Money,
    /** Fees taken in shillings, and in the coin. Both are inside the amounts already: only ever shown. */
    val fees: List<PartnerFee>,
    val coinFees: List<PartnerCoinFee>,
    val needs: Set<TopUpNeed>,
    /** The partner's own dollar figures, as it gave them: its rules on who may pay how much go by these. */
    val depositUsd: BigDecimal?,
    val payoutUsd: BigDecimal?,
)

class NewTopUpOrder(
    /** Our order's id, which the partner echoes. */
    val reference: String,
    val quote: TopUpQuote,
    val ask: TopUpAsk,
    /** Whose M-Pesa is prompted: the person's own verified number. */
    val payer: PhoneNumber,
    /** [PartnerCustomer.walletAddress] is where the USDC goes. */
    val customer: PartnerCustomer,
) {
    override fun toString(): String = "NewTopUpOrder($reference)"
}

/**
 * A top-up at the partner. What it says of the money is what it really says: a figure it doesn't give, or gives in
 * other money than ours, is null, and it is for the caller to decide what that means.
 */
class TopUpOrder(
    val partnerOrderId: String,
    val reference: String?,
    val status: PartnerOrderStatus,
    /** The partner's own word for [status], for staff to read. Nothing decides by it. */
    val rawStatus: String,
    /** Whether the order was made at the quote's price; null when read later. */
    val isQuoteHonoured: Boolean?,
    val pay: FiatAmount?,
    val receive: Money?,
    /** It names another coin or currency than the route's. */
    val isOtherMoney: Boolean,
    /** The coin's contract, and the wallet it is sent to. */
    val tokenAddress: String?,
    val walletAddress: String?,
    /** What the M-Pesa prompt asks for. */
    val promptAmount: FiatAmount?,
    /** Null when the person would have to pay in any other way than by a prompt and "I've paid". */
    val prompt: TopUpPrompt?,
    val expiresAt: Instant?,
    val updatedAt: Instant,
    /** The transaction that sent the USDC. */
    val payoutTxHash: String?,
    /** Giving the shillings back failed; only the partner can try again. [status] stays `REFUNDING`. */
    val isRefundFailed: Boolean,
) {
    override fun toString(): String = "TopUpOrder($partnerOrderId, $status)"
}

/** Where the M-Pesa prompts of an order stand. Null: the partner doesn't say. */
data class TopUpPrompt(
    val attempts: Int?,
    val maxAttempts: Int?,
    val isAvailable: Boolean,
    val isExecuted: Boolean?,
    val nextAttemptAt: Instant?,
    /** How long a prompt is waited for before it counts as lost. */
    val timeout: Duration?,
)
