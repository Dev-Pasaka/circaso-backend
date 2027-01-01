package com.circaso.payments

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.NewTopUpOrder
import com.circaso.integrations.api.OneTimeCode
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.PayoutRoute
import com.circaso.integrations.api.TopUpAsk
import com.circaso.integrations.api.TopUpLimits
import com.circaso.integrations.api.TopUpOrder
import com.circaso.integrations.api.TopUpPartner
import com.circaso.integrations.api.TopUpPrompt
import com.circaso.integrations.api.TopUpQuote
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.Resource
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** [FakePaymentPartner]'s way in. [posts] are the requests that must never be sent twice. */
class FakeTopUps : TopUpPartner {
    @Volatile
    var routes: Resource<List<PayoutRoute>> =
        Resource.success(listOf(FakePaymentPartner.route(CashOutHarness.CHAIN)))

    @Volatile
    var limits: Resource<TopUpLimits> = Resource.success(LIMITS)

    @Volatile
    var code: Resource<OneTimeCode> = Resource.success(OneTimeCode.NOT_LISTED)

    @Volatile
    var pricing: (TopUpAsk) -> Resource<TopUpQuote> = { Resource.error(IntegrationError.Unavailable("acme")) }

    /** What every order read answers. Null: there is none. */
    @Volatile
    var found: Resource<TopUpOrder?> = Resource.success(null)

    @Volatile
    var creating: suspend (NewTopUpOrder) -> PartnerReply<TopUpOrder> = { PartnerReply.Unknown }

    @Volatile
    var prompting: suspend () -> PartnerReply<TopUpOrder> = { PartnerReply.Unknown }

    @Volatile
    var confirming: suspend () -> PartnerReply<TopUpOrder> = { PartnerReply.Unknown }

    @Volatile
    var cancelling: suspend () -> PartnerReply<TopUpOrder> = { PartnerReply.Unknown }

    /** Runs before an order read answers, to hold several readers at the same point. */
    @Volatile
    var reading: suspend () -> Unit = {}

    val reads = CopyOnWriteArrayList<String>()
    val posts = CopyOnWriteArrayList<String>()
    val created = CopyOnWriteArrayList<NewTopUpOrder>()

    fun posted(what: String): Int = posts.count { it == what }

    override suspend fun routes(network: Network): Resource<List<PayoutRoute>> {
        reads += "routes"
        return routes
    }

    override suspend fun limits(network: Network, route: PayoutRoute): Resource<TopUpLimits> {
        reads += "limits"
        return limits
    }

    override suspend fun oneTimeCode(network: Network): Resource<OneTimeCode> {
        reads += "code"
        return code
    }

    override suspend fun quote(network: Network, ask: TopUpAsk): Resource<TopUpQuote> {
        reads += "quote"
        return pricing(ask)
    }

    override suspend fun order(network: Network, partnerOrderId: String): Resource<TopUpOrder> {
        reads += "order"
        reading()
        return when (val answer = found) {
            is Resource.Error -> {
                answer
            }

            is Resource.Success -> {
                answer.data?.let { Resource.success(it) }
                    ?: Resource.error(IntegrationError.PartnerRefused(PartnerRefusal.NO_SUCH_ORDER))
            }
        }
    }

    override suspend fun orderByReference(network: Network, reference: String): Resource<TopUpOrder?> {
        reads += "reference"
        return found
    }

    override suspend fun create(network: Network, order: NewTopUpOrder): PartnerReply<TopUpOrder> {
        posts += "create"
        created += order
        return creating(order)
    }

    override suspend fun prompt(network: Network, partnerOrderId: String): PartnerReply<TopUpOrder> {
        posts += "prompt"
        return prompting()
    }

    override suspend fun confirm(network: Network, partnerOrderId: String): PartnerReply<TopUpOrder> {
        posts += "confirm"
        return confirming()
    }

    override suspend fun cancel(network: Network, partnerOrderId: String): PartnerReply<TopUpOrder> {
        posts += "cancel"
        return cancelling()
    }

    companion object {
        val LIMITS =
            TopUpLimits(
                payMin = FakePaymentPartner.kes(20_000),
                payMax = FakePaymentPartner.kes(6_000_000),
                payStep = FakePaymentPartner.kes(100),
                receiveMin = FakePaymentPartner.usdc(1_000_000),
                receiveMax = FakePaymentPartner.usdc(450_000_000),
            )
    }
}

fun promptOf(
    attempts: Int? = 0,
    most: Int? = 3,
    isAvailable: Boolean = true,
    nextAt: Instant? = null,
    timeout: Duration? = Duration.ofSeconds(60),
) = TopUpPrompt(attempts, most, isAvailable, attempts?.let { it > 0 }, nextAt, timeout)

/** The same order with something changed. The contract has no such thing: a partner's answer is taken as it is. */
fun TopUpOrder.copy(
    partnerOrderId: String = this.partnerOrderId,
    reference: String? = this.reference,
    status: PartnerOrderStatus = this.status,
    isQuoteHonoured: Boolean? = this.isQuoteHonoured,
    pay: FiatAmount? = this.pay,
    receive: Money? = this.receive,
    isOtherMoney: Boolean = this.isOtherMoney,
    tokenAddress: String? = this.tokenAddress,
    walletAddress: String? = this.walletAddress,
    promptAmount: FiatAmount? = this.promptAmount,
    prompt: TopUpPrompt? = this.prompt,
    expiresAt: Instant? = this.expiresAt,
    updatedAt: Instant = this.updatedAt,
    payoutTxHash: String? = this.payoutTxHash,
    isRefundFailed: Boolean = this.isRefundFailed,
) = TopUpOrder(
    partnerOrderId = partnerOrderId,
    reference = reference,
    status = status,
    rawStatus = status.name.lowercase(),
    isQuoteHonoured = isQuoteHonoured,
    pay = pay,
    receive = receive,
    isOtherMoney = isOtherMoney,
    tokenAddress = tokenAddress,
    walletAddress = walletAddress,
    promptAmount = promptAmount,
    prompt = prompt,
    expiresAt = expiresAt,
    updatedAt = updatedAt,
    payoutTxHash = payoutTxHash,
    isRefundFailed = isRefundFailed,
)
