package com.circaso.ramp

import com.circaso.payments.api.CashOutCursor
import com.circaso.payments.api.CashOutFees
import com.circaso.payments.api.CashOutQuoteOwner
import com.circaso.payments.api.PartnerTopUps
import com.circaso.payments.api.TopUpActionsView
import com.circaso.payments.api.TopUpLimitsView
import com.circaso.payments.api.TopUpOffer
import com.circaso.payments.api.TopUpPriceAsk
import com.circaso.payments.api.TopUpPriceView
import com.circaso.payments.api.TopUpStart
import com.circaso.payments.api.TopUpView
import com.circaso.shared.Asset
import com.circaso.shared.DomainError
import com.circaso.shared.ErrorKind
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID

/** Payments' top-up contract in memory: [person] buys through the partner while [isOpen]. */
class FakeTopUps(private val person: UserId) : PartnerTopUps {
    var isOpen = true
    var canBuy = true
    var limits: TopUpLimitsView? =
        TopUpLimitsView(kes(20_000), kes(6_000_000), kes(100), usdc(1_000_000), usdc(450_000_000))

    /** The code every request is refused with, when set. */
    var refusal: String? = null
    val asked = mutableListOf<TopUpPriceAsk>()
    val started = mutableListOf<TopUpStart>()
    val sent = mutableListOf<String>()
    val orders = mutableListOf<TopUpView>()
    val othersQuotes = mutableSetOf<UUID>()
    private val quotes = mutableSetOf<UUID>()

    override suspend fun isOpenTo(userId: UserId, network: Network): Boolean = isOpen && userId == person

    override suspend fun offer(userId: UserId, network: Network): TopUpOffer? =
        TopUpOffer("Fonbnk", listOf(CHAIN), limits, canBuy).takeIf { isOpenTo(userId, network) }

    override suspend fun quote(request: TopUpPriceAsk): Resource<TopUpPriceView> {
        asked += request
        return answer {
            val quoteId = UUID.randomUUID().also { quotes += it }
            TopUpPriceView(quoteId, Network.TESTNET, CHAIN, "Fonbnk", PAY, RECEIVE, FEES, MASKED, LATER)
        }
    }

    override suspend fun quoteOwner(userId: UserId, quoteId: UUID): CashOutQuoteOwner =
        when (quoteId) {
            in quotes -> CashOutQuoteOwner.THEY
            in othersQuotes -> CashOutQuoteOwner.SOMEBODY_ELSE
            else -> CashOutQuoteOwner.NOBODY
        }

    override suspend fun start(request: TopUpStart): Resource<TopUpView> {
        started += request
        return answer { order("AWAITING_PAYMENT").also { orders += it } }
    }

    fun order(
        state: String,
        at: Instant = Instant.now(),
        orderId: UUID = UUID.randomUUID(),
    ) = TopUpView(
        orderId = orderId,
        userId = person,
        network = Network.TESTNET,
        blockchain = CHAIN,
        state = state,
        failureReason = null,
        charge = if (state == "AWAITING_PAYMENT") "NONE" else "UNKNOWN",
        partnerName = "Fonbnk",
        pay = PAY,
        receive = RECEIVE,
        fees = FEES,
        maskedPayer = MASKED,
        actions =
            TopUpActionsView(
                sendPrompt = state == "AWAITING_PAYMENT",
                sendAgain = false,
                sendAgainAt = LATER,
                confirm = false,
                confirmAt = null,
                cancel = state == "AWAITING_PAYMENT",
                mpesaCode = state == "CHECKING",
                noPrompt = false,
            ),
        expiresAt = LATER,
        txHash = null,
        createdAt = at,
        updatedAt = at,
    )

    override suspend fun order(userId: UserId, orderId: UUID): TopUpView? =
        orders.firstOrNull { it.orderId == orderId && it.userId == userId }

    var unsettled: TopUpView? = null

    override suspend fun unsettled(userId: UserId, network: Network): TopUpView? = unsettled

    override suspend fun orders(
        userId: UserId,
        network: Network,
        limit: Int,
        after: CashOutCursor?,
    ): List<TopUpView> =
        orders
            .filter { it.userId == userId && it.network == network }
            .filter { after == null || it.createdAt.isBefore(after.createdAt) }
            .sortedByDescending { it.createdAt }
            .take(limit)

    override suspend fun prompt(userId: UserId, orderId: UUID): Resource<TopUpView> =
        on(userId, orderId, "prompt", "AWAITING_PAYMENT")

    override suspend fun confirm(userId: UserId, orderId: UUID): Resource<TopUpView> =
        on(userId, orderId, "confirm", "CHECKING")

    override suspend fun cancel(userId: UserId, orderId: UUID): Resource<TopUpView> =
        on(userId, orderId, "cancel", "CANCELLED")

    override suspend fun giveMpesaCode(
        userId: UserId,
        orderId: UUID,
        code: String,
    ): Resource<TopUpView> = on(userId, orderId, "code $code", "CHECKING")

    private suspend fun on(
        userId: UserId,
        orderId: UUID,
        what: String,
        state: String,
    ): Resource<TopUpView> {
        order(userId, orderId) ?: return Resource.error(Refused("payments.order_not_found"))
        sent += what
        return answer { order(state, orderId = orderId) }
    }

    private fun <T> answer(value: () -> T): Resource<T> =
        refusal?.let { Resource.error(Refused(it)) } ?: Resource.success(value())

    private class Refused(override val code: String) : DomainError {
        override val message = "payments' own words"
        override val kind = ErrorKind.INVALID
    }

    companion object {
        private const val CHAIN = "BASE-SEPOLIA"
        private const val MASKED = "+254 7•• ••• 678"
        val PAY = kes(130_000)
        val RECEIVE = usdc(9_980_000)
        val FEES = CashOutFees(listOf(kes(1_300)), listOf(usdc(20_000)))
        val LATER: Instant = Instant.parse("2027-01-01T09:30:00Z")

        private fun usdc(minor: Long) = Money(minor.toBigInteger(), Asset.USDC)

        private fun kes(minor: Long) = FiatAmount(minor, "KES")
    }
}
