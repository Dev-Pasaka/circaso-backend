package com.circaso.payments.domain.usecases

import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.ports.PartnerOrderBell
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.repositories.PartnerCallRepository
import com.circaso.shared.Network
import com.circaso.shared.Resource

/**
 * A partner rang to say an order moved. A doorbell and no more: nothing it says is believed, and whoever answers
 * [bell] reads the order from the partner. An order we never made is acknowledged and logged by id, or the partner
 * would go on ringing for it. An error is passed on, so the partner rings again.
 */
class HandlePartnerOrderChange(
    private val calls: PartnerCallRepository,
    private val alerts: PaymentAlerts,
    /** Null until E3's orders are here to answer. */
    private val bell: () -> PartnerOrderBell?,
) {
    suspend operator fun invoke(
        partner: String,
        network: Network,
        partnerOrderId: String,
        reference: String?,
    ): Resource<Unit> {
        val answering = bell()
        if (answering == null || !mayBeOurs(partner, network, partnerOrderId, reference)) {
            alerts.unknownOrder(partner, network, partnerOrderId)
            return Resource.success(Unit)
        }
        return answering.rang(partner, network, partnerOrderId, reference)
    }

    /**
     * Whether we asked [partner] to make this order. Without a [reference] this module can't tell (its rows are found
     * by our id only), so the orders themselves decide.
     */
    private suspend fun mayBeOurs(
        partner: String,
        network: Network,
        partnerOrderId: String,
        reference: String?,
    ): Boolean {
        if (reference == null) return true
        val orderId = PaymentOrderId.parse(reference) ?: return false
        val made =
            (calls.find(orderId, CallKind.CREATE_ORDER) ?: calls.find(orderId, CallKind.CREATE_TOP_UP))?.key
                ?: return false
        // The partner's id is still missing when the bell overtakes the answer to our own request.
        val isSameOrder = made.partnerOrderId == null || made.partnerOrderId == partnerOrderId
        return made.partner == partner && made.network == network && isSameOrder
    }
}
