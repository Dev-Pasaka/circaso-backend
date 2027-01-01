package com.circaso.payments.api

import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID

/**
 * People's cash-outs for staff (E3, decision 2026-12-31), behind the ops gateway only. Staff look, and may ask for an
 * order to be read again; nobody can say here that an order was paid, since only the partner's own answer does that.
 * The payee is always masked.
 */
interface PaymentOrdersAdmin {
    /** Newest first. [states] empty: all. */
    suspend fun orders(
        network: Network,
        states: Set<String>,
        limit: Int,
        after: CashOutCursor?,
    ): Resource<OpsCashOutPage>

    suspend fun order(orderId: UUID): Resource<OpsCashOutDetail>

    /**
     * Has the app's server read the order from the partner again within seconds. `payments.order_over` when it has
     * ended for good. Sends the partner nothing that wasn't due anyway.
     */
    suspend fun checkNow(orderId: UUID): Resource<OpsCashOut>
}

/**
 * [atRisk]: USDC people have sent on the network that is neither paid out nor back, in [ordersAtRisk] orders. Every
 * order in `REVIEW` counts, also when our wallet can't prove that its USDC reached the partner.
 */
data class OpsCashOutPage(val orders: List<OpsCashOut>, val ordersAtRisk: Int, val atRisk: Money)

/**
 * [partnerStatus] is the partner's own last word. While it says instead that it has no such order,
 * [partnerMissingSince] and [partnerMissingAt] are the first and the last time it did. [state] and [failureReason] are
 * what the person's app reads.
 */
data class OpsCashOut(
    val orderId: UUID,
    val userId: UserId,
    val network: Network,
    val partner: String,
    val state: String,
    val failureReason: String?,
    val blockchain: String,
    val pay: Money,
    val receive: FiatAmount,
    val maskedDestination: String,
    val depositAddress: String?,
    val partnerOrderId: String?,
    val partnerStatus: String?,
    val partnerMissingSince: Instant?,
    val partnerMissingAt: Instant?,
    val walletTransferId: UUID?,
    val fundingTxHash: String?,
    val fundedAt: Instant?,
    val receipt: String?,
    val refundTxHash: String?,
    val payBy: Instant,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** The order, everything that happened to it (oldest first), and each request to the partner that is never repeated. */
data class OpsCashOutDetail(val order: OpsCashOut, val events: List<OpsCashOutEvent>, val calls: List<OpsPartnerCall>)

data class OpsCashOutEvent(
    val from: String?,
    val to: String,
    val partnerStatus: String?,
    val reason: String?,
    val source: String,
    val at: Instant,
)

data class OpsPartnerCall(
    val kind: String,
    val outcome: String,
    val refusal: String?,
    val at: Instant,
    val settledAt: Instant?,
    /** Which of a top-up's prompts, from 1; null for everything that happens once. */
    val attempt: Int? = null,
)
