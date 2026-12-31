package com.circaso.ramp.presentation.services

import com.circaso.payments.api.CashOutConsent
import com.circaso.payments.api.CashOutOrder
import com.circaso.payments.api.CashOutStanding
import com.circaso.ramp.domain.usecases.AgreeToPartner
import com.circaso.ramp.domain.usecases.GetCashOutStanding
import com.circaso.ramp.domain.usecases.GetPartnerConsent
import com.circaso.ramp.domain.usecases.HasOpenOrder
import com.circaso.ramp.domain.usecases.TellPartnerSaleMoved
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId

/** Around a sale through a payment partner (E3): the person's consent (R10), and what payments asks and tells us. */
class PartnerSaleService(
    private val getConsent: GetPartnerConsent,
    private val agreeToPartner: AgreeToPartner,
    private val getStanding: GetCashOutStanding,
    private val hasOpenOrder: HasOpenOrder,
    private val tellMoved: TellPartnerSaleMoved,
) {
    suspend fun consent(userId: UserId, network: Network): Resource<CashOutConsent> = getConsent(userId, network)

    suspend fun agree(
        userId: UserId,
        network: Network,
        version: String,
    ): Resource<CashOutConsent> = agreeToPartner(userId, network, version)

    suspend fun standing(userId: UserId, network: Network): CashOutStanding = getStanding(userId, network)

    /** Of the ramp's own orders; payments knows its own. */
    suspend fun hasMerchantOrder(userId: UserId): Boolean = hasOpenOrder(userId)

    suspend fun moved(order: CashOutOrder) = tellMoved(order)
}
