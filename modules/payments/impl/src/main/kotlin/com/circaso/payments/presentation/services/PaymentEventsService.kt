package com.circaso.payments.presentation.services

import com.circaso.payments.domain.usecases.HandlePartnerOrderChange
import com.circaso.payments.domain.usecases.ReconcileCalls
import com.circaso.shared.Network
import com.circaso.shared.Resource

/** What reaches payments without a person asking: a partner's doorbell, and the job that reads unknown calls back. */
class PaymentEventsService(
    private val handlePartnerOrderChange: HandlePartnerOrderChange,
    private val reconcileCallsUseCase: ReconcileCalls,
) {
    suspend fun orderChanged(
        partner: String,
        network: Network,
        partnerOrderId: String,
        reference: String?,
    ): Resource<Unit> = handlePartnerOrderChange(partner, network, partnerOrderId, reference)

    suspend fun reconcileCalls(): Int = reconcileCallsUseCase()
}
