package com.circaso.payments.api

import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID

/**
 * People's top-ups for staff (2027-01-01), behind the ops gateway only, as [PaymentOrdersAdmin] is for cash-outs:
 * staff look, and may ask for an order to be read again. Nobody can say here that an order was paid. The payer is
 * always masked.
 */
interface TopUpOrdersAdmin {
    /**
     * Newest first. [states] empty: all. [saidPaid]: only those somebody says they paid and the partner hasn't
     * settled, whatever their age.
     */
    suspend fun orders(
        network: Network,
        states: Set<String>,
        saidPaid: Boolean,
        limit: Int,
        after: CashOutCursor?,
    ): Resource<OpsTopUpPage>

    suspend fun order(orderId: UUID): Resource<OpsTopUpDetail>

    /** As [PaymentOrdersAdmin.checkNow]. */
    suspend fun checkNow(orderId: UUID): Resource<OpsTopUp>
}

/**
 * [atRisk]: shillings the partner has, or may have, in [ordersAtRisk] orders, for which neither USDC nor the shillings
 * came back.
 */
data class OpsTopUpPage(val orders: List<OpsTopUp>, val ordersAtRisk: Int, val atRisk: FiatAmount)

/**
 * [stateSince] is when it got its [state]; [updatedAt] moves only when something about the order changes, never
 * because it was read. [walletTransferId] is the payment in the person's wallet that brought the USDC: a `COMPLETED`
 * order without one has only the partner's word. [watchedUntil]: until when a late payment is still looked for after
 * it ended unpaid. [mpesaCode] is what the person typed, checked by nobody.
 */
data class OpsTopUp(
    val orderId: UUID,
    val userId: UserId,
    val network: Network,
    val partner: String,
    val state: String,
    val failureReason: String?,
    val blockchain: String,
    val pay: FiatAmount,
    val receive: Money,
    val maskedPayer: String,
    val walletAddress: String,
    val partnerOrderId: String?,
    val partnerStatus: String?,
    val partnerMissingSince: Instant?,
    val partnerMissingAt: Instant?,
    val promptAttempts: Int?,
    val promptMaxAttempts: Int?,
    val saidPaidAt: Instant?,
    val mpesaCode: String?,
    val payoutTxHash: String?,
    val walletTransferId: UUID?,
    val walletTransferAt: Instant?,
    val expiresAt: Instant,
    val watchedUntil: Instant?,
    val stateSince: Instant,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    override fun toString(): String = "OpsTopUp($orderId, $state)"
}

/** As [OpsCashOutDetail]. */
data class OpsTopUpDetail(val order: OpsTopUp, val events: List<OpsCashOutEvent>, val calls: List<OpsPartnerCall>)
