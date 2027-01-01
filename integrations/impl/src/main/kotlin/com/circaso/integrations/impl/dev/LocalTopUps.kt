package com.circaso.integrations.impl.dev

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.NewTopUpOrder
import com.circaso.integrations.api.OneTimeCode
import com.circaso.integrations.api.PartnerFee
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.PayoutRoute
import com.circaso.integrations.api.TopUpAmount
import com.circaso.integrations.api.TopUpAsk
import com.circaso.integrations.api.TopUpLimits
import com.circaso.integrations.api.TopUpNeed
import com.circaso.integrations.api.TopUpOrder
import com.circaso.integrations.api.TopUpPartner
import com.circaso.integrations.api.TopUpPrompt
import com.circaso.integrations.api.TopUpQuote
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
 * [LocalPaymentPartner]'s way in: a top-up nobody pays for and that sends no USDC, so a finished one never shows in the
 * wallet. What becomes of it is chosen by the last two digits of the whole shillings paid, once the person says they
 * have paid:
 *
 * | Ends in | What happens |
 * | --- | --- |
 * | `01` | the USDC is delayed for two minutes, then sent |
 * | `02` | the shillings are given back |
 * | `03` | the payment never arrives and the order runs out |
 * | else | the USDC is sent after 15 seconds |
 */
internal class LocalTopUps(private val clock: Clock, private val routesOf: (Network) -> Resource<List<PayoutRoute>>) :
    TopUpPartner {
    private val log = LoggerFactory.getLogger(LocalPaymentPartner::class.java)

    private class Kept(val orderId: String, val asked: NewTopUpOrder, val madeAt: Instant) {
        @Volatile var prompts: List<Instant> = emptyList()

        @Volatile var saidPaidAt: Instant? = null

        @Volatile var cancelledAt: Instant? = null
        val ending: Long get() = asked.quote.pay.amountMinor / FiatAmount.MINOR_PER_UNIT % ENDINGS
        val deadline: Instant get() = madeAt.plus(ORDER_LIFETIME)
    }

    private class Stage(val status: PartnerOrderStatus, val since: Instant)

    private val quotes = ConcurrentHashMap<String, TopUpQuote>()
    private val orders = ConcurrentHashMap<String, Kept>()

    override suspend fun routes(network: Network): Resource<List<PayoutRoute>> = routesOf(network)

    override suspend fun oneTimeCode(network: Network): Resource<OneTimeCode> = Resource.success(OneTimeCode.NOT_LISTED)

    override suspend fun limits(network: Network, route: PayoutRoute): Resource<TopUpLimits> =
        if (network == Network.TESTNET) Resource.success(LIMITS) else unavailable()

    /** 130 shillings a USDC, with KES 5 of fees inside. */
    override suspend fun quote(network: Network, ask: TopUpAsk): Resource<TopUpQuote> {
        if (network != Network.TESTNET) return unavailable()
        val (pay, receive) =
            when (val amount = ask.amount) {
                is TopUpAmount.Pay -> amount.amount to receivedFor(amount.amount)
                is TopUpAmount.Receive -> payFor(amount.amount) to amount.amount
            }
        val quote =
            TopUpQuote(
                partnerQuoteId = "ltq-${UUID.randomUUID()}",
                expiresAt = clock.instant().plus(QUOTE_LIFETIME),
                pay = pay,
                receive = receive,
                fees = listOf(PartnerFee("Test fee", FEE)),
                coinFees = emptyList(),
                needs = setOf(TopUpNeed.PAYER_PHONE, TopUpNeed.WALLET_ADDRESS),
                depositUsd = receive.whole,
                payoutUsd = receive.whole,
            )
        quotes[quote.partnerQuoteId] = quote
        return Resource.success(quote)
    }

    private fun receivedFor(pay: FiatAmount): Money {
        val worth = BigDecimal.valueOf(pay.amountMinor - FEE.amountMinor, FiatAmount.MINOR_DIGITS).max(BigDecimal.ONE)
        val coins = worth.divide(RATE, USDC_DECIMALS, RoundingMode.DOWN).movePointRight(USDC_DECIMALS)
        return Money(coins.toBigIntegerExact(), Asset.USDC)
    }

    private fun payFor(receive: Money): FiatAmount {
        val whole = (receive.whole * RATE).setScale(0, RoundingMode.UP).longValueExact()
        return FiatAmount(whole * FiatAmount.MINOR_PER_UNIT + FEE.amountMinor, KES)
    }

    override suspend fun create(network: Network, order: NewTopUpOrder): PartnerReply<TopUpOrder> {
        quotes.remove(order.quote.partnerQuoteId) ?: return PartnerReply.Refused(PartnerRefusal.OTHER)
        val kept = Kept("lt-${UUID.randomUUID()}", order, clock.instant())
        orders[kept.orderId] = kept
        log.info("local payment partner: top-up {} made for {}", kept.orderId, order.reference)
        return PartnerReply.Accepted(view(kept, isQuoteHonoured = true))
    }

    override suspend fun order(network: Network, partnerOrderId: String): Resource<TopUpOrder> =
        orders[partnerOrderId]?.let { Resource.success(view(it)) }
            ?: Resource.error(IntegrationError.PartnerRefused(PartnerRefusal.NO_SUCH_ORDER))

    override suspend fun orderByReference(network: Network, reference: String): Resource<TopUpOrder?> =
        Resource.success(orders.values.firstOrNull { it.asked.reference == reference }?.let { view(it) })

    /** One more than [PROMPTS] ends the order, as at a real partner. */
    override suspend fun prompt(network: Network, partnerOrderId: String): PartnerReply<TopUpOrder> =
        whileAwaiting(partnerOrderId) { kept, now ->
            kept.prompts += now
            if (kept.prompts.size > PROMPTS) kept.cancelledAt = now
        }

    override suspend fun confirm(network: Network, partnerOrderId: String): PartnerReply<TopUpOrder> =
        whileAwaiting(partnerOrderId) { kept, now -> kept.saidPaidAt = now }

    override suspend fun cancel(network: Network, partnerOrderId: String): PartnerReply<TopUpOrder> =
        whileAwaiting(partnerOrderId) { kept, now -> kept.cancelledAt = now }

    private fun whileAwaiting(partnerOrderId: String, change: (Kept, Instant) -> Unit): PartnerReply<TopUpOrder> {
        val kept = orders[partnerOrderId] ?: return PartnerReply.Refused(PartnerRefusal.NO_SUCH_ORDER)
        if (stageOf(kept).status != PartnerOrderStatus.AWAITING_DEPOSIT) {
            return PartnerReply.Refused(PartnerRefusal.WRONG_STATE)
        }
        change(kept, clock.instant())
        return PartnerReply.Accepted(view(kept))
    }

    private fun stageOf(order: Kept): Stage {
        val now = clock.instant()
        order.cancelledAt?.let { return Stage(PartnerOrderStatus.CANCELLED, it) }
        val paidAt = order.saidPaidAt
        if (paidAt == null || order.ending == NEVER_ARRIVES) {
            return when {
                !now.isBefore(order.deadline) -> Stage(PartnerOrderStatus.EXPIRED, order.deadline)
                paidAt != null -> Stage(PartnerOrderStatus.CHECKING_DEPOSIT, paidAt)
                else -> Stage(PartnerOrderStatus.AWAITING_DEPOSIT, order.prompts.lastOrNull() ?: order.madeAt)
            }
        }
        val steps =
            when (order.ending) {
                SLOW -> {
                    listOf(SEEN_AFTER to PartnerOrderStatus.PAYOUT_DELAYED, SLOW_SENT to PartnerOrderStatus.COMPLETED)
                }

                GIVEN_BACK -> {
                    listOf(SEEN_AFTER to PartnerOrderStatus.REFUNDING, SENT_AFTER to PartnerOrderStatus.REFUNDED)
                }

                else -> {
                    listOf(SEEN_AFTER to PartnerOrderStatus.PAYING_OUT, SENT_AFTER to PartnerOrderStatus.COMPLETED)
                }
            }
        return steps
            .map { (after, status) -> Stage(status, paidAt.plus(after)) }
            .lastOrNull { !now.isBefore(it.since) }
            ?: Stage(PartnerOrderStatus.CHECKING_DEPOSIT, paidAt)
    }

    private fun view(order: Kept, isQuoteHonoured: Boolean? = null): TopUpOrder {
        val stage = stageOf(order)
        val isAwaiting = stage.status == PartnerOrderStatus.AWAITING_DEPOSIT
        return TopUpOrder(
            partnerOrderId = order.orderId,
            reference = order.asked.reference,
            status = stage.status,
            rawStatus = "local_${stage.status.name.lowercase()}",
            isQuoteHonoured = isQuoteHonoured,
            pay = order.asked.quote.pay,
            receive = order.asked.quote.receive,
            isOtherMoney = false,
            tokenAddress = order.asked.ask.route.tokenAddress,
            walletAddress = order.asked.customer.walletAddress,
            promptAmount = order.asked.quote.pay,
            prompt =
                TopUpPrompt(
                    attempts = order.prompts.size,
                    maxAttempts = PROMPTS,
                    isAvailable = isAwaiting && order.prompts.size < PROMPTS,
                    isExecuted = order.prompts.isNotEmpty(),
                    nextAttemptAt = order.prompts.lastOrNull()?.plus(PROMPT_TIMEOUT),
                    timeout = PROMPT_TIMEOUT,
                ),
            expiresAt = order.deadline,
            updatedAt = stage.since,
            payoutTxHash =
                "0x${"0".repeat(HASH_DIGITS - UUID_DIGITS)}${order.orderId.removePrefix("lt-").replace("-", "")}"
                    .takeIf { stage.status == PartnerOrderStatus.COMPLETED },
            isRefundFailed = false,
        )
    }

    private fun <T> unavailable(): Resource<T> = Resource.error(IntegrationError.Unavailable(LocalPaymentPartner.NAME))

    private companion object {
        const val KES = "KES"
        const val USDC_DECIMALS = 6
        const val PROMPTS = 3
        const val ENDINGS = 100L
        const val SLOW = 1L
        const val GIVEN_BACK = 2L
        const val NEVER_ARRIVES = 3L
        const val HASH_DIGITS = 64
        const val UUID_DIGITS = 32
        val RATE = BigDecimal(130)
        val FEE = FiatAmount(500, KES)
        val QUOTE_LIFETIME: Duration = Duration.ofMinutes(2)
        val ORDER_LIFETIME: Duration = Duration.ofMinutes(5)
        val PROMPT_TIMEOUT: Duration = Duration.ofSeconds(20)
        val SEEN_AFTER: Duration = Duration.ofSeconds(5)
        val SENT_AFTER: Duration = Duration.ofSeconds(15)
        val SLOW_SENT: Duration = Duration.ofMinutes(2)
        val LIMITS =
            TopUpLimits(
                payMin = FiatAmount(20_000, KES),
                payMax = FiatAmount(1_000_000, KES),
                payStep = FiatAmount(FiatAmount.MINOR_PER_UNIT, KES),
                receiveMin = Money(1_500_000.toBigInteger(), Asset.USDC),
                receiveMax = Money(76_000_000.toBigInteger(), Asset.USDC),
            )
    }
}
