package com.circaso.ramp.presentation.api

import com.circaso.payments.api.PartnerKycListener
import com.circaso.payments.api.PartnerKycPolicy
import com.circaso.payments.api.PartnerKycStanding
import com.circaso.payments.api.PartnerKycState
import com.circaso.ramp.presentation.services.PartnerKycService
import com.circaso.shared.Network
import com.circaso.shared.UserId

/** What payments asks of the ramp before it names a person to a partner. */
class PartnerKycPolicyImpl(private val checks: PartnerKycService) : PartnerKycPolicy {
    override suspend fun known(userId: UserId, network: Network): PartnerKycStanding = checks.known(userId, network)

    override suspend fun confirmed(userId: UserId, network: Network): PartnerKycStanding =
        checks.confirmed(userId, network)
}

/** A move of the partner's check goes out with the ramp's frames. */
class PartnerKycListenerImpl(private val checks: PartnerKycService) : PartnerKycListener {
    override suspend fun stateMoved(
        userId: UserId,
        network: Network,
        state: PartnerKycState,
    ) = checks.moved(userId, network, state)
}
