package com.circaso.payments.presentation.api

import com.circaso.payments.api.PartnerKyc
import com.circaso.payments.api.PartnerKycAsk
import com.circaso.payments.api.PartnerKycDecision
import com.circaso.payments.api.PartnerKycPage
import com.circaso.payments.api.PartnerKycScreen
import com.circaso.payments.api.PartnerKycView
import com.circaso.payments.presentation.services.PartnerKycService
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId

/** `payments:api`'s two contracts of the partner's identity check, over the service. */
class PartnerKycImpl(private val checks: PartnerKycService) :
    PartnerKyc,
    PartnerKycScreen {
    override suspend fun check(ask: PartnerKycAsk): PartnerKycDecision = checks.check(ask)

    override suspend fun view(userId: UserId, network: Network): Resource<PartnerKycView> = checks.view(userId, network)

    override suspend fun agree(
        userId: UserId,
        network: Network,
        version: String,
    ): Resource<PartnerKycView> = checks.agree(userId, network, version)

    override suspend fun page(userId: UserId, network: Network): Resource<PartnerKycPage> = checks.page(userId, network)
}
