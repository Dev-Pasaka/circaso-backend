package com.circaso.payments

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.MobileOperator
import com.circaso.integrations.api.NewPartnerOrder
import com.circaso.integrations.api.PartnerCheckLevel
import com.circaso.integrations.api.PartnerLimits
import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerQuote
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.PartnerVerification
import com.circaso.integrations.api.PartnerVerificationAsk
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PaymentPartners
import com.circaso.integrations.api.PayoutAsk
import com.circaso.integrations.api.PayoutKind
import com.circaso.integrations.api.PayoutRoute
import com.circaso.payments.api.SharedDetail
import com.circaso.payments.domain.support.PartnerWording
import com.circaso.payments.domain.support.PartnerWordings
import com.circaso.payments.domain.support.TopUpWording
import com.circaso.payments.domain.support.TopUpWordings
import com.circaso.shared.Asset
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.Resource
import kotlinx.coroutines.CompletableDeferred
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A payment partner in memory, under whatever name a test gives it. It answers from its fields and keeps what it was
 * asked: [reads] are safe to repeat, and [posts] are the requests that must never be sent twice.
 */
class FakePaymentPartner(private val networks: Set<Network> = Network.entries.toSet()) : PaymentPartner {
    /** Null for a partner that only pays out. */
    @Volatile
    override var topUps: FakeTopUps? = null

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

    /** While it is there, what the limits are isn't answered: the partner has the connection and says nothing. */
    @Volatile
    var stalled: CompletableDeferred<Unit>? = null

    override fun isAvailable(network: Network): Boolean = network in networks

    override suspend fun payoutRoutes(network: Network): Resource<List<PayoutRoute>> {
        reads += "routes $network"
        return routes
    }

    override suspend fun limits(network: Network, route: PayoutRoute): Resource<PartnerLimits> {
        reads += "limits $network ${route.blockchain}"
        stalled?.await()
        return route.operator?.let { limitsOf[it] }?.let { Resource.success(it) } ?: limits
    }

    /** The price of an ask; a test changes it to answer something else. */
    @Volatile
    var pricing: (PayoutAsk) -> Resource<PartnerQuote> = { Resource.error(IntegrationError.Unavailable("acme")) }

    override suspend fun quote(network: Network, ask: PayoutAsk): Resource<PartnerQuote> {
        reads += "quote $network"
        return pricing(ask)
    }

    /** What the partner says of a person; a test changes it. */
    @Volatile
    var verifying: suspend (PartnerVerificationAsk) -> Resource<PartnerVerification> = {
        Resource.success(verification())
    }

    val verified = CopyOnWriteArrayList<PartnerVerificationAsk>()

    override suspend fun verification(network: Network, ask: PartnerVerificationAsk): Resource<PartnerVerification> {
        reads += "verification $network"
        verified += ask
        return verifying(ask)
    }

    /** What the partner was handed with each create. */
    val created = CopyOnWriteArrayList<NewPartnerOrder>()

    /** The order and the transaction of each confirmation. */
    val confirmed = CopyOnWriteArrayList<Pair<String, String>>()

    @Volatile
    var creating: suspend (NewPartnerOrder) -> PartnerReply<PartnerOrder> = { PartnerReply.Unknown }

    @Volatile
    var confirming: suspend (String) -> PartnerReply<PartnerOrder> = { PartnerReply.Unknown }

    /** Runs before an order read answers, to hold several readers at the same point. */
    @Volatile
    var reading: suspend () -> Unit = {}

    override suspend fun order(network: Network, partnerOrderId: String): Resource<PartnerOrder> {
        reads += "order $partnerOrderId"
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

    override suspend fun orderByReference(network: Network, reference: String): Resource<PartnerOrder?> {
        reads += "reference $reference"
        return found
    }

    override suspend fun createOrder(network: Network, order: NewPartnerOrder): PartnerReply<PartnerOrder> {
        post("create ${order.reference}")
        created += order
        return creating(order)
    }

    override suspend fun confirmDeposit(
        network: Network,
        partnerOrderId: String,
        txHash: String,
    ): PartnerReply<PartnerOrder> {
        post("confirm $partnerOrderId")
        confirmed += partnerOrderId to txHash
        return confirming(txHash)
    }

    override suspend fun cancel(network: Network, partnerOrderId: String): PartnerReply<PartnerOrder> =
        post("cancel $partnerOrderId")

    private fun post(what: String): PartnerReply<PartnerOrder> {
        posts += what
        return PartnerReply.Unknown
    }

    companion object {
        /** Nobody has done anything there yet, and nothing is needed. */
        fun verification(
            isOn: Boolean = true,
            passed: PartnerCheckLevel? = null,
            required: PartnerCheckLevel? = null,
            isLimitReached: Boolean = false,
            isInProgress: Boolean = false,
            pageUrl: String? = "https://partner.test/page",
        ) = PartnerVerification(isOn, passed, required, isLimitReached, isInProgress, pageUrl)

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

/** The same order with something changed. The contract has no such thing: a partner's answer is taken as it is. */
fun PartnerOrder.copy(
    partnerOrderId: String = this.partnerOrderId,
    reference: String? = this.reference,
    status: PartnerOrderStatus = this.status,
    rawStatus: String = this.rawStatus,
    isQuoteHonoured: Boolean? = this.isQuoteHonoured,
    pay: Money = this.pay,
    receive: FiatAmount = this.receive,
    depositAddress: String? = this.depositAddress,
    depositAmount: Money? = this.depositAmount,
    expiresAt: Instant? = this.expiresAt,
    updatedAt: Instant = this.updatedAt,
    depositTxHash: String? = this.depositTxHash,
    payoutReference: String? = this.payoutReference,
    refundTxHash: String? = this.refundTxHash,
) = PartnerOrder(
    partnerOrderId = partnerOrderId,
    reference = reference,
    status = status,
    rawStatus = rawStatus,
    isQuoteHonoured = isQuoteHonoured,
    pay = pay,
    receive = receive,
    depositAddress = depositAddress,
    depositAmount = depositAmount,
    expiresAt = expiresAt,
    updatedAt = updatedAt,
    depositTxHash = depositTxHash,
    payoutReference = payoutReference,
    refundTxHash = refundTxHash,
)

/** A wording for each of [names], which a partner must have before it is offered. Its version is `<name>-v1`. */
fun wordingsFor(vararg names: String): PartnerWordings =
    PartnerWordings(
        names.associateWith {
            PartnerWording(
                "The $it",
                "$it-v1",
                "Share with $it?",
                "Your email.",
                listOf(SharedDetail.EMAIL),
            )
        },
    )

class FakePartners(private val all: Map<String, PaymentPartner>) : PaymentPartners {
    constructor(vararg partners: Pair<String, PaymentPartner>) : this(linkedMapOf(*partners))

    override val names: List<String> = all.keys.toList()

    override fun named(name: String): PaymentPartner? = all[name]
}

/** Words for topping up through each partner named, and whether they are approved. */
fun topUpWordingsFor(vararg names: Pair<String, Boolean>): TopUpWordings =
    TopUpWordings(
        names.associate { (name, isApproved) ->
            name to TopUpWording(checkNotNull(wordingsFor(name).of(name)), isApproved)
        },
    )
