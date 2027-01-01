package com.circaso.integrations.impl.dev

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.MobileOperator
import com.circaso.integrations.api.NewPartnerOrder
import com.circaso.integrations.api.PartnerCoinFee
import com.circaso.integrations.api.PartnerFee
import com.circaso.integrations.api.PartnerLimits
import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerQuote
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.PartnerVerification
import com.circaso.integrations.api.PartnerVerificationAsk
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PayoutAmount
import com.circaso.integrations.api.PayoutAsk
import com.circaso.integrations.api.PayoutKind
import com.circaso.integrations.api.PayoutRoute
import com.circaso.integrations.api.TopUpPartner
import com.circaso.shared.Asset
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.Resource
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * `local`: a payment partner that calls nobody and pays nobody, for running a whole cash-out on a developer's machine
 * (`CIRCASO_ENV` set to `local`, testnet only). Its orders live in memory and are gone when the server restarts.
 *
 * What becomes of an order is chosen by the last two digits of the whole shillings received, once it is told of the
 * deposit:
 *
 * | Ends in | What happens |
 * | --- | --- |
 * | `01` | the payout is delayed for two minutes, then paid |
 * | `02` | the USDC is given back |
 * | `03` | the order runs out before the partner sees the USDC |
 * | else | paid after 15 seconds |
 *
 * [LocalTopUps] is the way in.
 *
 * [contractOf] is our own USDC contract on a chain, as custody has it, so that the local wallet's payment matches.
 */
class LocalPaymentPartner(
    private val clock: Clock = Clock.systemUTC(),
    private val contractOf: (Network, String) -> String?,
) : PaymentPartner {
    private val log = LoggerFactory.getLogger(LocalPaymentPartner::class.java)

    private class Kept(
        val orderId: String,
        val asked: NewPartnerOrder,
        val madeAt: Instant,
        @Volatile var deposit: Deposit? = null,
    ) {
        val receive: FiatAmount get() = asked.quote.receive
        val ending: Long get() = receive.amountMinor / FiatAmount.MINOR_PER_UNIT % ENDINGS
    }

    private class Deposit(val txHash: String, val at: Instant)

    /** An order's status, and since when. */
    private class Stage(val status: PartnerOrderStatus, val since: Instant)

    private val quotes = ConcurrentHashMap<String, PartnerQuote>()
    private val orders = ConcurrentHashMap<String, Kept>()

    override fun isAvailable(network: Network): Boolean = network == Network.TESTNET && contract() != null

    private fun contract(): String? = contractOf(Network.TESTNET, CHAIN)

    override val topUps: TopUpPartner = LocalTopUps(clock, ::routesOn)

    override suspend fun payoutRoutes(network: Network): Resource<List<PayoutRoute>> = routesOn(network)

    private fun routesOn(network: Network): Resource<List<PayoutRoute>> {
        val contract = contract()?.takeIf { network == Network.TESTNET } ?: return unavailable()
        val route =
            PayoutRoute(
                blockchain = CHAIN,
                asset = Asset.USDC,
                tokenAddress = contract,
                kind = PayoutKind.MOBILE_MONEY,
                countryIso = "KE",
                currency = KES,
                operator = MobileOperator.SAFARICOM,
                carrier = "test-safaricom",
            )
        return Resource.success(listOf(route))
    }

    override suspend fun limits(network: Network, route: PayoutRoute): Resource<PartnerLimits> =
        if (network == Network.TESTNET) Resource.success(LIMITS) else unavailable()

    /** It checks nobody, and there is no page of its own to show. */
    override suspend fun verification(network: Network, ask: PartnerVerificationAsk): Resource<PartnerVerification> {
        if (network != Network.TESTNET) return unavailable()
        return Resource.success(
            PartnerVerification(
                isOn = false,
                passed = null,
                required = null,
                isLimitReached = false,
                isInProgress = false,
                pageUrl = null,
            ),
        )
    }

    /** 130 shillings a USDC, with KES 5 and 0.1 USDC of fees inside; the side that wasn't typed is rounded for it. */
    override suspend fun quote(network: Network, ask: PayoutAsk): Resource<PartnerQuote> {
        if (network != Network.TESTNET) return unavailable()
        val (pay, receive) =
            when (val amount = ask.amount) {
                is PayoutAmount.Receive -> payFor(amount.amount) to amount.amount
                is PayoutAmount.Pay -> amount.amount to receivedFor(amount.amount)
            }
        val quote =
            PartnerQuote(
                partnerQuoteId = "lq-${UUID.randomUUID()}",
                expiresAt = clock.instant().plus(QUOTE_LIFETIME),
                pay = pay,
                receive = receive,
                fees = listOf(PartnerFee("Test fee", KES_FEE)),
                needs = emptySet(),
                coinFees = listOf(PartnerCoinFee("Test network fee", COIN_FEE)),
            )
        quotes[quote.partnerQuoteId] = quote
        return Resource.success(quote)
    }

    private fun payFor(receive: FiatAmount): Money {
        val worth = shillings(receive.amountMinor + KES_FEE.amountMinor)
        val coins = worth.divide(RATE, USDC_DECIMALS, RoundingMode.UP).movePointRight(USDC_DECIMALS)
        return Money(coins.toBigIntegerExact() + COIN_FEE.amountMinor, Asset.USDC)
    }

    private fun receivedFor(pay: Money): FiatAmount {
        val worth = (pay.whole - COIN_FEE.whole) * RATE - shillings(KES_FEE.amountMinor)
        val whole = worth.setScale(0, RoundingMode.DOWN).longValueExact().coerceAtLeast(1)
        return FiatAmount(whole * FiatAmount.MINOR_PER_UNIT, KES)
    }

    private fun shillings(minor: Long): BigDecimal = BigDecimal.valueOf(minor, FiatAmount.MINOR_DIGITS)

    override suspend fun createOrder(network: Network, order: NewPartnerOrder): PartnerReply<PartnerOrder> {
        // Its own price only, and once: as a real one would.
        quotes.remove(order.quote.partnerQuoteId) ?: return PartnerReply.Refused(PartnerRefusal.OTHER)
        val kept = Kept("lo-${UUID.randomUUID()}", order, clock.instant())
        orders[kept.orderId] = kept
        log.info("local payment partner: order {} made for {}", kept.orderId, order.reference)
        return PartnerReply.Accepted(
            view(kept, Stage(PartnerOrderStatus.AWAITING_DEPOSIT, kept.madeAt), isQuoteHonoured = true),
        )
    }

    override suspend fun order(network: Network, partnerOrderId: String): Resource<PartnerOrder> =
        orders[partnerOrderId]?.let { Resource.success(view(it, stageOf(it))) }
            ?: Resource.error(IntegrationError.PartnerRefused(PartnerRefusal.NO_SUCH_ORDER))

    override suspend fun orderByReference(network: Network, reference: String): Resource<PartnerOrder?> =
        Resource.success(orders.values.firstOrNull { it.asked.reference == reference }?.let { view(it, stageOf(it)) })

    override suspend fun confirmDeposit(
        network: Network,
        partnerOrderId: String,
        txHash: String,
    ): PartnerReply<PartnerOrder> {
        val kept = orders[partnerOrderId] ?: return PartnerReply.Refused(PartnerRefusal.NO_SUCH_ORDER)
        if (stageOf(kept).status != PartnerOrderStatus.AWAITING_DEPOSIT) {
            return PartnerReply.Refused(PartnerRefusal.WRONG_STATE)
        }
        kept.deposit = Deposit(txHash, clock.instant())
        return PartnerReply.Accepted(view(kept, stageOf(kept)))
    }

    override suspend fun cancel(network: Network, partnerOrderId: String): PartnerReply<PartnerOrder> =
        PartnerReply.Refused(PartnerRefusal.WRONG_STATE)

    private fun stageOf(order: Kept): Stage {
        val now = clock.instant()
        val deposit =
            order.deposit ?: return when {
                order.ending == RUNS_OUT -> Stage(PartnerOrderStatus.EXPIRED, order.madeAt)
                !now.isBefore(deadlineOf(order)) -> Stage(PartnerOrderStatus.EXPIRED, deadlineOf(order))
                else -> Stage(PartnerOrderStatus.AWAITING_DEPOSIT, order.madeAt)
            }
        val steps =
            when (order.ending) {
                SLOW -> {
                    listOf(
                        CHECKED_AFTER to PartnerOrderStatus.PAYOUT_DELAYED,
                        SLOW_PAYOUT to PartnerOrderStatus.COMPLETED,
                    )
                }

                GIVEN_BACK -> {
                    listOf(CHECKED_AFTER to PartnerOrderStatus.REFUNDING, PAID_AFTER to PartnerOrderStatus.REFUNDED)
                }

                else -> {
                    listOf(CHECKED_AFTER to PartnerOrderStatus.PAYING_OUT, PAID_AFTER to PartnerOrderStatus.COMPLETED)
                }
            }
        return steps
            .map { (after, status) -> Stage(status, deposit.at.plus(after)) }
            .lastOrNull { !now.isBefore(it.since) }
            ?: Stage(PartnerOrderStatus.CHECKING_DEPOSIT, deposit.at)
    }

    private fun deadlineOf(order: Kept): Instant = order.madeAt.plus(ORDER_LIFETIME)

    private fun view(
        order: Kept,
        stage: Stage,
        isQuoteHonoured: Boolean? = null,
    ) = PartnerOrder(
        partnerOrderId = order.orderId,
        reference = order.asked.reference,
        status = stage.status,
        rawStatus = "local_${stage.status.name.lowercase()}",
        isQuoteHonoured = isQuoteHonoured,
        pay = order.asked.quote.pay,
        receive = order.receive,
        depositAddress = "0x" + hex(order.orderId, ADDRESS_DIGITS),
        depositAmount = order.asked.quote.pay,
        expiresAt = deadlineOf(order),
        updatedAt = stage.since,
        depositTxHash = order.deposit?.txHash,
        payoutReference =
            "TEST${hex(order.orderId, RECEIPT_DIGITS).uppercase()}"
                .takeIf { stage.status == PartnerOrderStatus.COMPLETED },
        refundTxHash =
            "0x${hex("refund-${order.orderId}", HASH_DIGITS)}"
                .takeIf { stage.status == PartnerOrderStatus.REFUNDED },
    )

    /** Made up, and the same each time for the same [seed]. */
    private fun hex(seed: String, digits: Int): String =
        generateSequence(0) { it + 1 }
            .map { UUID.nameUUIDFromBytes("$seed-$it".toByteArray()).toString().replace("-", "") }
            .take(digits / UUID_DIGITS + 1)
            .joinToString("")
            .take(digits)

    private fun <T> unavailable(): Resource<T> = Resource.error(IntegrationError.Unavailable(NAME))

    companion object {
        /** As staff's settings name it. */
        const val NAME = "local"
        private const val CHAIN = "BASE-SEPOLIA"
        private const val KES = "KES"
        private const val USDC_DECIMALS = 6
        private const val ENDINGS = 100L
        private const val SLOW = 1L
        private const val GIVEN_BACK = 2L
        private const val RUNS_OUT = 3L
        private const val ADDRESS_DIGITS = 40
        private const val HASH_DIGITS = 64
        private const val RECEIPT_DIGITS = 6
        private const val UUID_DIGITS = 32
        private val RATE = BigDecimal(130)
        private val KES_FEE = FiatAmount(500, KES)
        private val COIN_FEE = usdc(100_000)
        private val QUOTE_LIFETIME = Duration.ofMinutes(2)
        private val ORDER_LIFETIME = Duration.ofHours(1)
        private val CHECKED_AFTER = Duration.ofSeconds(5)
        private val PAID_AFTER = Duration.ofSeconds(15)
        private val SLOW_PAYOUT = Duration.ofMinutes(2)

        /** Small, and each side inside the other at [RATE]. */
        private val LIMITS =
            PartnerLimits(
                payMin = usdc(1_000_000),
                payMax = usdc(76_000_000),
                receiveMin = FiatAmount(10_000, KES),
                receiveMax = FiatAmount(990_000, KES),
                receiveStep = FiatAmount(FiatAmount.MINOR_PER_UNIT, KES),
            )

        private fun usdc(minor: Long) = Money(minor.toBigInteger(), Asset.USDC)
    }
}
