package com.circaso.ramp.domain.usecases

import com.circaso.payments.api.PartnerKycPage
import com.circaso.payments.api.PartnerKycScreen
import com.circaso.payments.api.PartnerKycStanding
import com.circaso.payments.api.PartnerKycState
import com.circaso.payments.api.PartnerKycView
import com.circaso.ramp.domain.errors.RampError
import com.circaso.ramp.domain.ports.FrameSender
import com.circaso.ramp.domain.support.PartnerKycStandings
import com.circaso.ramp.domain.support.PartnerRoute
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId

/** R11: where a person stands with the identity check of the partner they would top up through. Off without payments. */
class GetPartnerKyc(private val find: () -> PartnerKycScreen?) {
    suspend operator fun invoke(userId: UserId, network: Network): Resource<PartnerKycView> {
        val screen = find() ?: return Resource.success(PartnerKycView(PartnerKycState.OFF))
        return PartnerRoute.inOurWords(screen.view(userId, network))
    }
}

/** R11: records that the person agreed to the wording that was on their screen. */
class AgreeToPartnerKyc(private val find: () -> PartnerKycScreen?) {
    suspend operator fun invoke(
        userId: UserId,
        network: Network,
        version: String,
    ): Resource<PartnerKycView> {
        val screen = find() ?: return Resource.error(RampError.PartnerKycClosed)
        return PartnerRoute.inOurWords(screen.agree(userId, network, version))
    }
}

/** R11: a fresh link to the partner's own page, for the person who asks and nobody else. */
class OpenPartnerKycPage(private val find: () -> PartnerKycScreen?) {
    suspend operator fun invoke(userId: UserId, network: Network): Resource<PartnerKycPage> {
        val screen = find() ?: return Resource.error(RampError.PartnerKycClosed)
        return PartnerRoute.inOurWords(screen.page(userId, network))
    }
}

/** Whether we stand behind a person before a partner is told of them, for payments; as our own rows have it. */
class GetKnownPartnerKycStanding(private val standings: PartnerKycStandings) {
    suspend operator fun invoke(userId: UserId, network: Network): PartnerKycStanding = standings.known(userId, network)
}

/** The same with the identity provider asked again. */
class ConfirmPartnerKycStanding(private val standings: PartnerKycStandings) {
    suspend operator fun invoke(userId: UserId, network: Network): PartnerKycStanding =
        standings.confirmed(userId, network)
}

/** Tells the person that where they stand with the partner changed. */
class TellPartnerKycMoved(private val frames: FrameSender) {
    suspend operator fun invoke(
        userId: UserId,
        network: Network,
        state: PartnerKycState,
    ) = frames.partnerKycUpdated(userId, network, state)
}
