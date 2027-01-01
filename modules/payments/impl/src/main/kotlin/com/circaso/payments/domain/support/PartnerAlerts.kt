package com.circaso.payments.domain.support

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.shared.DomainError
import com.circaso.shared.Network

/** Raises the refusals that are about us rather than about one payout: they stop every payout until someone acts. */
internal fun PaymentAlerts.refused(
    partner: String,
    network: Network,
    reason: PartnerRefusal,
) {
    when (reason) {
        PartnerRefusal.CREDENTIALS -> credentialsRefused(partner, network)
        PartnerRefusal.ACCESS_DENIED -> accessDenied(partner, network)
        PartnerRefusal.ROUTE_CLOSED_TO_US -> routeClosedToUs(partner, network)
        PartnerRefusal.ONE_TIME_CODE -> oneTimeCodeAsked(partner, network)
        else -> Unit
    }
}

/** A failed read as a code for staff: the refusal's own name where the partner gave one. Never a partner's words. */
internal fun DomainError.problemCode(): String =
    if (this is IntegrationError.PartnerRefused) "$code:${reason.name}" else code

/** Refusals another amount would get past. */
internal fun PartnerRefusal.isAboutAmount(): Boolean =
    this == PartnerRefusal.BELOW_MINIMUM || this == PartnerRefusal.ABOVE_MAXIMUM || this == PartnerRefusal.AMOUNT_STEP
