package com.circaso.ops

import com.circaso.payments.api.CashOutCursor
import com.circaso.payments.api.OpsCashOut
import com.circaso.payments.api.OpsCashOutDetail
import com.circaso.payments.api.OpsCashOutEvent
import com.circaso.payments.api.OpsCashOutPage
import com.circaso.payments.api.OpsPartnerCall
import com.circaso.payments.api.PaymentOrdersAdmin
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

/** Payments' staff contract for orders, in memory. */
class FakePaymentOrdersAdmin : PaymentOrdersAdmin {
    val rows = CopyOnWriteArrayList<OpsCashOut>()
    val checked = CopyOnWriteArrayList<UUID>()

    fun add(state: String, minutes: Long): OpsCashOut {
        val at = FakePaymentsAdmin.AT.plusSeconds(60 * minutes)
        val order =
            OpsCashOut(
                orderId = UUID.randomUUID(),
                userId = UserId.new(),
                network = Network.TESTNET,
                partner = FakePaymentsAdmin.PARTNER,
                state = state,
                failureReason = "transfer_mismatch".takeIf { state == "REVIEW" },
                blockchain = "BASE-SEPOLIA",
                pay = Money(10_000_000.toBigInteger(), Asset.USDC),
                receive = FiatAmount(126_900, "KES"),
                maskedDestination = "+254 7•• ••• 678",
                depositAddress = "0xpartner",
                partnerOrderId = "po-1",
                partnerStatus = "payout_pending",
                partnerMissingSince = at.takeIf { state == "REVIEW" },
                partnerMissingAt = at.plusSeconds(600).takeIf { state == "REVIEW" },
                walletTransferId = null,
                fundingTxHash = null,
                fundedAt = null,
                receipt = null,
                refundTxHash = null,
                payBy = at,
                createdAt = at,
                updatedAt = at,
            )
        rows += order
        return order
    }

    override suspend fun orders(
        network: Network,
        states: Set<String>,
        limit: Int,
        after: CashOutCursor?,
    ): Resource<OpsCashOutPage> {
        val found =
            rows
                .filter { it.network == network && (states.isEmpty() || it.state in states) }
                .filter { after == null || it.createdAt.isBefore(after.createdAt) }
                .sortedByDescending { it.createdAt }
                .take(limit)
        return Resource.success(OpsCashOutPage(found, 1, Money(10_000_000.toBigInteger(), Asset.USDC)))
    }

    override suspend fun order(orderId: UUID): Resource<OpsCashOutDetail> {
        val order = rows.firstOrNull { it.orderId == orderId } ?: return refused("payments.order_not_found")
        val at = order.createdAt
        return Resource.success(
            OpsCashOutDetail(
                order,
                listOf(OpsCashOutEvent(null, "CREATING", null, null, "PERSON", at)),
                listOf(OpsPartnerCall("CREATE_ORDER", "ACCEPTED", null, at, at)),
            ),
        )
    }

    override suspend fun checkNow(orderId: UUID): Resource<OpsCashOut> {
        val order = rows.firstOrNull { it.orderId == orderId } ?: return refused("payments.order_not_found")
        if (order.state == "COMPLETED") return refused("payments.order_over", ErrorKind.CONFLICT)
        checked += orderId
        return Resource.success(order)
    }

    private fun refused(code: String, kind: ErrorKind = ErrorKind.NOT_FOUND): Resource.Error =
        Resource.Error(Refusal(code, kind))

    private class Refusal(override val code: String, override val kind: ErrorKind) : DomainError {
        override val message: String = code
    }
}
