package com.circaso.payments.presentation.api

import com.circaso.payments.api.CashOutCursor
import com.circaso.payments.api.OpsCashOutEvent
import com.circaso.payments.api.OpsPartnerCall
import com.circaso.payments.api.OpsTopUp
import com.circaso.payments.api.OpsTopUpDetail
import com.circaso.payments.api.OpsTopUpPage
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.api.TopUpOrdersAdmin
import com.circaso.payments.domain.models.CashOutPageCursor
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.models.TopUpEvent
import com.circaso.payments.domain.models.TopUpState
import com.circaso.payments.domain.support.TopUpSchedule
import com.circaso.payments.presentation.services.TopUpOrdersAdminService
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.SharedError
import com.circaso.shared.map
import java.util.UUID

/** `payments:api`'s staff contract for top-ups, over the service. */
class TopUpOrdersAdminImpl(private val orders: TopUpOrdersAdminService) : TopUpOrdersAdmin {
    override suspend fun orders(
        network: Network,
        states: Set<String>,
        saidPaid: Boolean,
        limit: Int,
        after: CashOutCursor?,
    ): Resource<OpsTopUpPage> {
        val wanted = TopUpState.entries.filter { it.name in states }.toSet()
        if (wanted.size != states.size) {
            val names = TopUpState.entries.joinToString()
            return Resource.error(SharedError.Malformed("state", "must be one of $names"))
        }
        return orders
            .orders(network, wanted, saidPaid, limit, after?.let { CashOutPageCursor(it.createdAt, it.orderId) })
            .map { OpsTopUpPage(it.orders.map { order -> order.toOps() }, it.atRisk.orders, it.atRisk.amount) }
    }

    override suspend fun order(orderId: UUID): Resource<OpsTopUpDetail> =
        orders.order(PaymentOrderId(orderId)).map { history ->
            OpsTopUpDetail(
                order = history.order.toOps(),
                events = history.events.map { it.toOps() },
                calls = history.calls.map { it.toOps() },
            )
        }

    override suspend fun checkNow(orderId: UUID): Resource<OpsTopUp> =
        orders.checkNow(PaymentOrderId(orderId)).map { it.toOps() }

    private fun TopUp.toOps() =
        OpsTopUp(
            orderId = orderId.value,
            userId = userId,
            network = network,
            partner = partner,
            state = state.name,
            failureReason = failureReason?.code,
            blockchain = blockchain,
            pay = pay,
            receive = receive,
            maskedPayer = maskedPayer,
            walletAddress = walletAddress,
            partnerOrderId = partnerOrderId,
            partnerStatus = partnerSide?.rawStatus,
            partnerMissingSince = missing?.since,
            partnerMissingAt = missing?.lastAt,
            promptAttempts = prompt?.attempts,
            promptMaxAttempts = prompt?.most,
            saidPaidAt = saidPaidAt,
            mpesaCode = mpesaCode,
            payoutTxHash = payoutTxHash,
            walletTransferId = deposit?.depositId,
            walletTransferAt = deposit?.at,
            expiresAt = expiresAt,
            watchedUntil = TopUpSchedule.watchedUntil(this),
            stateSince = stateSince,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )

    private fun TopUpEvent.toOps() = OpsCashOutEvent(from?.name, to.name, partnerStatus, reason?.code, source.name, at)

    private fun PartnerCall.toOps() =
        OpsPartnerCall(
            kind = key.kind.name,
            outcome = outcome.name,
            refusal = reason?.name,
            at = claimedAt,
            settledAt = settledAt,
            attempt = key.attempt.takeIf { it > 0 },
        )
}
