package com.circaso.payments

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.MobileOperator
import com.circaso.integrations.api.NewPartnerOrder
import com.circaso.integrations.api.PartnerLimits
import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerQuote
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PaymentPartners
import com.circaso.integrations.api.PayoutAsk
import com.circaso.integrations.api.PayoutKind
import com.circaso.integrations.api.PayoutRoute
import com.circaso.shared.Asset
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.Resource
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A payment partner in memory, under whatever name a test gives it. It answers from its fields and keeps what it was
 * asked: [reads] are safe to repeat, and [posts] are the requests that must never be sent twice.
 */
class FakePaymentPartner(private val networks: Set<Network> = Network.entries.toSet()) : PaymentPartner {
    @Volatile
    var routes: Resource<List<PayoutRoute>> = Resource.success(listOf(route()))

    @Volatile
    var limits: Resource<PartnerLimits> = Resource.success(limits())

    /** Limits of one operator's route, where they differ from [limits]. */
    val limitsOf = ConcurrentHashMap<MobileOperator, PartnerLimits>()

    /** What every order read answers. Null: there is none. */
    @Volatile
    var found: Resource<PartnerOrder?> = Resource.success(null)

    fun finds(
        status: PartnerOrderStatus,
        reference: String? = null,
        partnerOrderId: String = "po-1",
    ) {
        found = Resource.success(order(status, reference, partnerOrderId))
    }

    val reads = CopyOnWriteArrayList<String>()
    val posts = CopyOnWriteArrayList<String>()

    override fun isAvailable(network: Network): Boolean = network in networks

    override suspend fun payoutRoutes(network: Network): Resource<List<PayoutRoute>> {
        reads += "routes $network"
        return routes
    }

    override suspend fun limits(network: Network, route: PayoutRoute): Resource<PartnerLimits> {
        reads += "limits $network ${route.blockchain}"
        return route.operator?.let { limitsOf[it] }?.let { Resource.success(it) } ?: limits
    }

    override suspend fun quote(network: Network, ask: PayoutAsk): Resource<PartnerQuote> =
        error("payments asks for no quote before E3")

    override suspend fun order(network: Network, partnerOrderId: String): Resource<PartnerOrder> {
        reads += "order $partnerOrderId"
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

    override suspend fun orderByReference(network: Network, reference: String): Resource<PartnerOrder?> {
        reads += "reference $reference"
        return found
    }

    override suspend fun createOrder(network: Network, order: NewPartnerOrder): PartnerReply<PartnerOrder> =
        post("create ${order.reference}")

    override suspend fun confirmDeposit(
        network: Network,
        partnerOrderId: String,
        txHash: String,
    ): PartnerReply<PartnerOrder> = post("confirm $partnerOrderId")

    override suspend fun cancel(network: Network, partnerOrderId: String): PartnerReply<PartnerOrder> =
        post("cancel $partnerOrderId")

    private fun post(what: String): PartnerReply<PartnerOrder> {
        posts += what
        return PartnerReply.Unknown
    }

    companion object {
        const val USDC = "0xAbCdEf0000000000000000000000000000000001"

        fun route(
            blockchain: String = "BASE",
            tokenAddress: String = USDC,
            currency: String = "KES",
            countryIso: String = "KE",
            operator: MobileOperator? = MobileOperator.SAFARICOM,
        ) = PayoutRoute(
            blockchain = blockchain,
            asset = Asset.USDC,
            tokenAddress = tokenAddress,
            kind = PayoutKind.MOBILE_MONEY,
            countryIso = countryIso,
            currency = currency,
            operator = operator,
            carrier = "partner-code-${operator?.name?.lowercase()}",
        )

        /** Shillings in cents, and USDC in its millionths. */
        fun limits(
            receiveMin: Long = 10_000,
            receiveMax: Long = 5_000_000,
            step: Long? = 100,
        ) = PartnerLimits(
            payMin = usdc(1_000_000),
            payMax = usdc(400_000_000),
            receiveMin = kes(receiveMin),
            receiveMax = kes(receiveMax),
            receiveStep = step?.let(::kes),
        )

        fun order(
            status: PartnerOrderStatus,
            reference: String? = null,
            partnerOrderId: String = "po-1",
        ) = PartnerOrder(
            partnerOrderId = partnerOrderId,
            reference = reference,
            status = status,
            rawStatus = status.name.lowercase(),
            isQuoteHonoured = null,
            pay = usdc(1_000_000),
            receive = kes(12_900),
            depositAddress = null,
            depositAmount = null,
            expiresAt = null,
            updatedAt = Instant.EPOCH,
            depositTxHash = null,
            payoutReference = null,
            refundTxHash = null,
        )

        fun kes(minor: Long) = FiatAmount(minor, "KES")

        fun usdc(minor: Long) = Money(minor.toBigInteger(), Asset.USDC)
    }
}

class FakePartners(private val all: Map<String, PaymentPartner>) : PaymentPartners {
    constructor(vararg partners: Pair<String, PaymentPartner>) : this(linkedMapOf(*partners))

    override val names: List<String> = all.keys.toList()

    override fun named(name: String): PaymentPartner? = all[name]
}
