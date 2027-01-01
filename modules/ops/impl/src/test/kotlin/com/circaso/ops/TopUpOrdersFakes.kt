package com.circaso.ops

import com.circaso.payments.api.CashOutCursor
import com.circaso.payments.api.OpsCashOutEvent
import com.circaso.payments.api.OpsPartnerCall
import com.circaso.payments.api.OpsTopUp
import com.circaso.payments.api.OpsTopUpDetail
import com.circaso.payments.api.OpsTopUpPage
import com.circaso.payments.api.TopUpOrdersAdmin
import com.circaso.shared.Asset
import com.circaso.shared.DomainError
import com.circaso.shared.ErrorKind
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** Payments' staff contract for top-ups, in memory. */
class FakeTopUpOrdersAdmin : TopUpOrdersAdmin {
    val rows = CopyOnWriteArrayList<OpsTopUp>()
    val checked = CopyOnWriteArrayList<UUID>()

    fun add(
        state: String,
        minutes: Long,
        isSaidPaid: Boolean = false,
    ): OpsTopUp {
        val at = FakePaymentsAdmin.AT.plusSeconds(60 * minutes)
        val order =
            OpsTopUp(
                orderId = UUID.randomUUID(),
                userId = UserId.new(),
                network = Network.TESTNET,
                partner = FakePaymentsAdmin.PARTNER,
                state = state,
                failureReason = "usdc_not_seen".takeIf { state == "REVIEW" },
                blockchain = "BASE-SEPOLIA",
                pay = FiatAmount(130_000, "KES"),
                receive = Money(9_980_000.toBigInteger(), Asset.USDC),
                maskedPayer = "+254 7•• ••• 678",
                walletAddress = "0xmine",
                partnerOrderId = "to-1",
                partnerStatus = "payout_pending",
                partnerMissingSince = null,
                partnerMissingAt = null,
                promptAttempts = 1,
                promptMaxAttempts = 3,
                saidPaidAt = at.takeIf { isSaidPaid },
                mpesaCode = null,
                payoutTxHash = null,
                walletTransferId = null,
                walletTransferAt = null,
                expiresAt = at.plusSeconds(1_800),
                watchedUntil = at.plusSeconds(604_800).takeIf { state == "EXPIRED" },
                stateSince = at.plusSeconds(30),
                createdAt = at,
                updatedAt = at,
            )
        rows += order
        return order
    }

    override suspend fun orders(
        network: Network,
        states: Set<String>,
        saidPaid: Boolean,
        limit: Int,
        after: CashOutCursor?,
    ): Resource<OpsTopUpPage> {
        val found =
            rows
                .filter { it.network == network && (states.isEmpty() || it.state in states) }
                .filter { !saidPaid || it.saidPaidAt != null }
                .filter { after == null || it.createdAt.isBefore(after.createdAt) }
                .sortedByDescending { it.createdAt }
                .take(limit)
        return Resource.success(OpsTopUpPage(found, 1, FiatAmount(130_000, "KES")))
    }

    override suspend fun order(orderId: UUID): Resource<OpsTopUpDetail> {
        val order = rows.firstOrNull { it.orderId == orderId } ?: return refused("payments.order_not_found")
        val at = order.createdAt
        return Resource.success(
            OpsTopUpDetail(
                order,
                listOf(OpsCashOutEvent(null, "CREATING", null, null, "PERSON", at)),
                listOf(OpsPartnerCall("PROMPT_TOP_UP", "ACCEPTED", null, at, at, attempt = 1)),
            ),
        )
    }

    override suspend fun checkNow(orderId: UUID): Resource<OpsTopUp> {
        val order = rows.firstOrNull { it.orderId == orderId } ?: return refused("payments.order_not_found")
        if (order.state == "REFUNDED") return refused("payments.order_over", ErrorKind.CONFLICT)
        checked += orderId
        return Resource.success(order)
    }

    private fun refused(code: String, kind: ErrorKind = ErrorKind.NOT_FOUND): Resource.Error =
        Resource.Error(Refusal(code, kind))

    private class Refusal(override val code: String, override val kind: ErrorKind) : DomainError {
        override val message: String = code
    }
}
