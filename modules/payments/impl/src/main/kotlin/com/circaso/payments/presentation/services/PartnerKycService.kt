package com.circaso.payments.presentation.services

import com.circaso.payments.api.PartnerKycAsk
import com.circaso.payments.api.PartnerKycDecision
import com.circaso.payments.api.PartnerKycPage
import com.circaso.payments.api.PartnerKycView
import com.circaso.payments.domain.models.PartnerStanding
import com.circaso.payments.domain.usecases.AgreeToPartnerKyc
import com.circaso.payments.domain.usecases.CheckPartnerKyc
import com.circaso.payments.domain.usecases.ForgetPartnerStandings
import com.circaso.payments.domain.usecases.GetPartnerKyc
import com.circaso.payments.domain.usecases.ListPartnerStandings
import com.circaso.payments.domain.usecases.OpenPartnerKycPage
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId

/** A partner's own identity check of the people who top up through it. */
class PartnerKycService(
    private val checkPartnerKyc: CheckPartnerKyc,
    private val getPartnerKyc: GetPartnerKyc,
    private val agreeToPartnerKyc: AgreeToPartnerKyc,
    private val openPage: OpenPartnerKycPage,
    private val listStandings: ListPartnerStandings,
    private val forgetStandings: ForgetPartnerStandings,
) {
    suspend fun check(ask: PartnerKycAsk): PartnerKycDecision = checkPartnerKyc(ask)

    suspend fun view(userId: UserId, network: Network): Resource<PartnerKycView> = getPartnerKyc(userId, network)

    suspend fun agree(
        userId: UserId,
        network: Network,
        version: String,
    ): Resource<PartnerKycView> = agreeToPartnerKyc(userId, network, version)

    suspend fun page(userId: UserId, network: Network): Resource<PartnerKycPage> = openPage(userId, network)

    suspend fun standings(userId: UserId, network: Network): Resource<List<PartnerStanding>> =
        listStandings(userId, network)

    suspend fun accountDeleted(userId: UserId): Resource<Unit> = forgetStandings(userId)
}
