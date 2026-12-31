package com.circaso.payments.presentation.services

import com.circaso.payments.domain.usecases.HandlePartnerOrderChange
import com.circaso.payments.domain.usecases.ReconcileCalls
import com.circaso.payments.domain.usecases.WatchUnsentConfirms
import com.circaso.shared.Network
import com.circaso.shared.Resource

/** What reaches payments without a person asking: a partner's doorbell, and the job that reads unknown calls back. */
class PaymentEventsService(
    private val handlePartnerOrderChange: HandlePartnerOrderChange,
    private val reconcileCallsUseCase: ReconcileCalls,
    private val watchUnsentConfirms: WatchUnsentConfirms,
) {
    suspend fun orderChanged(
        partner: String,
        network: Network,
        partnerOrderId: String,
        reference: String?,
    ): Resource<Unit> = handlePartnerOrderChange(partner, network, partnerOrderId, reference)

    /** How many calls were settled. */
    suspend fun reconcileCalls(): Int {
        watchUnsentConfirms()
        return reconcileCallsUseCase()
    }
}
