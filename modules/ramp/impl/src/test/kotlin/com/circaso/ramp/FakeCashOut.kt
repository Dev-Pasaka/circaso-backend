package com.circaso.ramp

import com.circaso.payments.api.CashOutAsk
import com.circaso.payments.api.CashOutConsent
import com.circaso.payments.api.CashOutCursor
import com.circaso.payments.api.CashOutFees
import com.circaso.payments.api.CashOutLimits
import com.circaso.payments.api.CashOutOffer
import com.circaso.payments.api.CashOutOrder
import com.circaso.payments.api.CashOutQuote
import com.circaso.payments.api.CashOutQuoteOwner
import com.circaso.payments.api.CashOutStart
import com.circaso.payments.api.PartnerCashOut
import com.circaso.payments.api.PaymentErrorCodes
import com.circaso.payments.api.SharedDetail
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

/** Payments' cash-out contract in memory: [person] is on the partner route while [isOpen]. */
class FakeCashOut(private val person: UserId) : PartnerCashOut {
    var isOpen = true
    var limits: CashOutLimits? =
        CashOutLimits(usdc(1_000_000), usdc(400_000_000), kes(12_000), kes(15_000_000), kes(100))
    var agreedAt: Instant? = null
    var isEmailConfirmed = true

    /** The code every request is refused with, when set. */
    var refusal: String? = null
    val orders = mutableListOf<CashOutOrder>()
    val asked = mutableListOf<CashOutAsk>()
    val started = mutableListOf<CashOutStart>()
    private val quotes = mutableSetOf<UUID>()

    /** Prices given to somebody else. */
    val othersQuotes = mutableSetOf<UUID>()

    override suspend fun isOpenTo(userId: UserId, network: Network): Boolean = isOpen && userId == person

    override suspend fun offer(userId: UserId, network: Network): CashOutOffer? =
        CashOutOffer("Fonbnk", listOf("BASE-SEPOLIA"), limits, agreedAt == null, VERSION, isEmailConfirmed)
            .takeIf { isOpenTo(userId, network) }

    override suspend fun consent(userId: UserId, network: Network): Resource<CashOutConsent> =
        answer { CashOutConsent("Fonbnk", VERSION, "Share?", "Your email.", listOf(SharedDetail.EMAIL), agreedAt) }

    override suspend fun agree(
        userId: UserId,
        network: Network,
        version: String,
    ): Resource<CashOutConsent> {
        if (version != VERSION) refusal = PaymentErrorCodes.CONSENT_OUTDATED else agreedAt = Instant.EPOCH
        return consent(userId, network)
    }

    override suspend fun quote(request: CashOutAsk): Resource<CashOutQuote> {
        asked += request
        return answer {
            CashOutQuote(UUID.randomUUID(), request.network, request.blockchain, "Fonbnk", PAY, RECEIVE, FEES, LATER)
                .also { quotes += it.quoteId }
        }
    }

    override suspend fun quoteOwner(userId: UserId, quoteId: UUID): CashOutQuoteOwner =
        when {
            quoteId in othersQuotes -> CashOutQuoteOwner.SOMEBODY_ELSE
            quoteId !in quotes -> CashOutQuoteOwner.NOBODY
            userId == person -> CashOutQuoteOwner.THEY
            else -> CashOutQuoteOwner.SOMEBODY_ELSE
        }

    override suspend fun start(request: CashOutStart): Resource<CashOutOrder> {
        started += request
        return answer { order("AWAITING_TRANSFER").also { orders += it } }
    }

    fun order(
        state: String,
        at: Instant = Instant.now(),
        orderId: UUID = UUID.randomUUID(),
    ) = CashOutOrder(
        orderId = orderId,
        userId = person,
        network = Network.TESTNET,
        blockchain = "BASE-SEPOLIA",
        state = state,
        failureReason = null,
        partnerName = "Fonbnk",
        pay = PAY,
        receive = RECEIVE,
        fees = FEES,
        maskedDestination = "+254 7•• ••• 678",
        depositAddress = "0xpartner".takeIf { state == "AWAITING_TRANSFER" },
        payBy = LATER,
        receipt = null,
        refundTxHash = "0xback".takeIf { state == "REFUNDED" },
        createdAt = at,
        updatedAt = at,
    )

    override suspend fun order(userId: UserId, orderId: UUID): CashOutOrder? =
        orders.firstOrNull { it.orderId == orderId && it.userId == userId }

    override suspend fun orders(
        userId: UserId,
        network: Network,
        limit: Int,
        after: CashOutCursor?,
    ): List<CashOutOrder> =
        orders
            .filter { it.userId == userId && it.network == network }
            .filter { after == null || it.createdAt.isBefore(after.createdAt) }
            .sortedByDescending { it.createdAt }
            .take(limit)

    override suspend fun cancel(userId: UserId, orderId: UUID): Resource<CashOutOrder> =
        answer { order("CANCELLED", orderId = orderId) }

    override suspend fun openOrderId(userId: UserId): UUID? =
        orders.firstOrNull { it.userId == userId && it.state == "AWAITING_TRANSFER" }?.orderId

    override suspend fun isOrder(orderId: UUID): Boolean = orders.any { it.orderId == orderId }

    private fun <T> answer(value: () -> T): Resource<T> =
        refusal?.let { Resource.error(Refused(it)) } ?: Resource.success(value())

    private class Refused(override val code: String) : DomainError {
        override val message = "payments' own words"
        override val kind = ErrorKind.INVALID
    }

    companion object {
        const val VERSION = "fonbnk-2026-12-31"
        val PAY = usdc(10_000_000)
        val RECEIVE = kes(126_900)
        val FEES = CashOutFees(listOf(kes(1_300)), listOf(usdc(100_000)))
        val LATER: Instant = Instant.parse("2026-12-31T09:15:00Z")

        private fun usdc(minor: Long) = Money(minor.toBigInteger(), Asset.USDC)

        private fun kes(minor: Long) = FiatAmount(minor, "KES")
    }
}
