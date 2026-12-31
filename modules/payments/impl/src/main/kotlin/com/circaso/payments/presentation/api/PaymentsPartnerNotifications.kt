package com.circaso.payments.presentation.api

import com.circaso.integrations.api.PaymentPartnerNotifications
import com.circaso.payments.presentation.services.PaymentEventsService
import com.circaso.shared.Network
import com.circaso.shared.Resource

/** A partner's webhook rings here, with ids only; what happened is read from the partner itself. */
class PaymentsPartnerNotifications(private val events: PaymentEventsService) : PaymentPartnerNotifications {
    override suspend fun onOrderChanged(
        partner: String,
        network: Network,
        partnerOrderId: String,
        reference: String?,
    ): Resource<Unit> = events.orderChanged(partner, network, partnerOrderId, reference)
}
