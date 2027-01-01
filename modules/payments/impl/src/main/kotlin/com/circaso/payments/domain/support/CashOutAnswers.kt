package com.circaso.payments.domain.support

import com.circaso.integrations.api.PartnerOrder
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CallOutcome
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutReason
import com.circaso.payments.domain.models.CashOutState
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.domain.ports.PartnerCallOutcomes
import com.circaso.payments.domain.ports.PartnerOrderBell
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.repositories.CashOutRepository
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.WalletNetwork
import kotlinx.coroutines.withContext

/**
 * What the orders do with news of a request whose end was unknown, and with a partner's doorbell. The same news may
 * come twice and differ; each time the order is moved from where it is now.
 */
class CashOutAnswers(
    private val orders: CashOutRepository,
    private val driver: CashOutDriver,
    private val alerts: PaymentAlerts,
) : PartnerCallOutcomes,
    PartnerOrderBell {
    /**
     * A create found again, or never made, ends its order either way: its price and coin can't be checked any more, and
     * nobody was shown an address. Its id at the partner is kept for staff.
     */
    override suspend fun settled(call: PartnerCall, order: PartnerOrder?): Resource<Unit> {
        val ours = orders.find(call.key.orderId) ?: return Resource.success(Unit)
        when (call.key.kind) {
            CallKind.CREATE_ORDER -> driver.giveUp(ours, order?.partnerOrderId)
            CallKind.CONFIRM_DEPOSIT -> confirmed(ours, call, order)
            CallKind.CANCEL_ORDER -> order?.let { driver.apply(ours, it) }
            CallKind.CREATE_TOP_UP, CallKind.PROMPT_TOP_UP, CallKind.CONFIRM_TOP_UP, CallKind.CANCEL_TOP_UP -> Unit
        }
        return Resource.success(Unit)
    }

    private suspend fun confirmed(
        ours: CashOut,
        call: PartnerCall,
        order: PartnerOrder?,
    ) {
        val after = order?.let { driver.apply(ours, it) } ?: ours
        if (call.outcome == CallOutcome.NEEDS_STAFF && after.state == CashOutState.FUNDED) {
            driver.toReview(after, CashOutReason.CONFIRM_UNRESOLVED)
        }
    }

    override suspend fun rang(
        partner: String,
        network: Network,
        partnerOrderId: String,
        reference: String?,
    ): Resource<Unit> {
        val order =
            orders.byPartnerOrder(partner, network, partnerOrderId)
                ?: reference?.let(PaymentOrderId::parse)?.let { orders.find(it) }?.takeIf { it.partner == partner }
        if (order == null) {
            alerts.unknownOrder(partner, network, partnerOrderId)
        } else {
            withContext(WalletNetwork(network)) { driver.advance(order) }
        }
        return Resource.success(Unit)
    }
}
