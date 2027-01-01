package com.circaso.payments.domain.support

import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.ports.PartnerOrderBell
import com.circaso.payments.domain.repositories.TopUpRepository
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.WalletNetwork
import kotlinx.coroutines.withContext

/**
 * A partner has one doorbell for both directions. A top-up is looked at here; anything else is [cashOuts]' to answer,
 * as it was before there were top-ups.
 */
class PartnerBells(
    private val topUps: TopUpRepository,
    private val driver: TopUpDriver,
    private val cashOuts: PartnerOrderBell,
) : PartnerOrderBell {
    override suspend fun rang(
        partner: String,
        network: Network,
        partnerOrderId: String,
        reference: String?,
    ): Resource<Unit> {
        val order =
            topUps.byPartnerOrder(partner, network, partnerOrderId)
                ?: reference?.let(PaymentOrderId::parse)?.let { topUps.find(it) }?.takeIf { it.partner == partner }
                ?: return cashOuts.rang(partner, network, partnerOrderId, reference)
        withContext(WalletNetwork(network)) { driver.advance(order) }
        return Resource.success(Unit)
    }
}
