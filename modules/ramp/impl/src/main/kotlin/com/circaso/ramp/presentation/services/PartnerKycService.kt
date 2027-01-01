package com.circaso.ramp.presentation.services

import com.circaso.payments.api.PartnerKycPage
import com.circaso.payments.api.PartnerKycStanding
import com.circaso.payments.api.PartnerKycState
import com.circaso.payments.api.PartnerKycView
import com.circaso.ramp.domain.usecases.AgreeToPartnerKyc
import com.circaso.ramp.domain.usecases.ConfirmPartnerKycStanding
import com.circaso.ramp.domain.usecases.GetKnownPartnerKycStanding
import com.circaso.ramp.domain.usecases.GetPartnerKyc
import com.circaso.ramp.domain.usecases.OpenPartnerKycPage
import com.circaso.ramp.domain.usecases.TellPartnerKycMoved
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId

/** Around a payment partner's own identity check: the person's screen (R11), and what payments asks and tells us. */
class PartnerKycService(
    private val getPartnerKyc: GetPartnerKyc,
    private val agreeToPartnerKyc: AgreeToPartnerKyc,
    private val openPage: OpenPartnerKycPage,
    private val getKnown: GetKnownPartnerKycStanding,
    private val confirm: ConfirmPartnerKycStanding,
    private val tellMoved: TellPartnerKycMoved,
) {
    suspend fun view(userId: UserId, network: Network): Resource<PartnerKycView> = getPartnerKyc(userId, network)

    suspend fun agree(
        userId: UserId,
        network: Network,
        version: String,
    ): Resource<PartnerKycView> = agreeToPartnerKyc(userId, network, version)

    suspend fun page(userId: UserId, network: Network): Resource<PartnerKycPage> = openPage(userId, network)

    suspend fun known(userId: UserId, network: Network): PartnerKycStanding = getKnown(userId, network)

    suspend fun confirmed(userId: UserId, network: Network): PartnerKycStanding = confirm(userId, network)

    suspend fun moved(
        userId: UserId,
        network: Network,
        state: PartnerKycState,
    ) = tellMoved(userId, network, state)
}
