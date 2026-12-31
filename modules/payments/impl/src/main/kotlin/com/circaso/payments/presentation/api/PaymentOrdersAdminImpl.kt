package com.circaso.payments.presentation.api

import com.circaso.payments.api.CashOutCursor
import com.circaso.payments.api.OpsCashOut
import com.circaso.payments.api.OpsCashOutDetail
import com.circaso.payments.api.OpsCashOutEvent
import com.circaso.payments.api.OpsCashOutPage
import com.circaso.payments.api.OpsPartnerCall
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.api.PaymentOrdersAdmin
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutEvent
import com.circaso.payments.domain.models.CashOutPageCursor
import com.circaso.payments.domain.models.CashOutState
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.presentation.services.PaymentOrdersAdminService
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.SharedError
import com.circaso.shared.map
import java.util.UUID

/** `payments:api`'s staff contract for orders, over the service. */
class PaymentOrdersAdminImpl(private val orders: PaymentOrdersAdminService) : PaymentOrdersAdmin {
    override suspend fun orders(
        network: Network,
        states: Set<String>,
        limit: Int,
        after: CashOutCursor?,
    ): Resource<OpsCashOutPage> {
        val wanted = CashOutState.entries.filter { it.name in states }.toSet()
        if (wanted.size != states.size) {
            val names = CashOutState.entries.joinToString()
            return Resource.error(SharedError.Malformed("state", "must be one of $names"))
        }
        return orders
            .orders(network, wanted, limit, after?.let { CashOutPageCursor(it.createdAt, it.orderId) })
            .map { OpsCashOutPage(it.orders.map { order -> order.toOps() }, it.atRisk.orders, it.atRisk.amount) }
    }

    override suspend fun order(orderId: UUID): Resource<OpsCashOutDetail> =
        orders.order(PaymentOrderId(orderId)).map { history ->
            OpsCashOutDetail(
                order = history.order.toOps(),
                events = history.events.map { it.toOps() },
                calls = history.calls.map { it.toOps() },
            )
        }

    override suspend fun checkNow(orderId: UUID): Resource<OpsCashOut> =
        orders.checkNow(PaymentOrderId(orderId)).map { it.toOps() }

    private fun CashOut.toOps() =
        OpsCashOut(
            orderId = orderId.value,
            userId = userId,
            network = network,
            partner = partner,
            state = state.name,
            failureReason = failureReason?.code,
            blockchain = blockchain,
            pay = pay,
            receive = receive,
            maskedDestination = maskedDestination,
            depositAddress = depositAddress,
            partnerOrderId = partnerOrderId,
            partnerStatus = partnerSide?.rawStatus,
            partnerMissingSince = missing?.since,
            partnerMissingAt = missing?.lastAt,
            walletTransferId = funding?.transferId,
            fundingTxHash = funding?.txHash,
            fundedAt = funding?.at,
            receipt = payoutReference,
            refundTxHash = refundTxHash,
            payBy = payBy,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )

    private fun CashOutEvent.toOps() =
        OpsCashOutEvent(from?.name, to.name, partnerStatus, reason?.code, source.name, at)

    private fun PartnerCall.toOps() = OpsPartnerCall(key.kind.name, outcome.name, reason?.name, claimedAt, settledAt)
}
