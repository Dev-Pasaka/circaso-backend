package com.circaso.payments.data.support

import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.shared.Network
import org.slf4j.LoggerFactory

/** What needs a person, as an ERROR line for the people on call: ids and codes, nothing else. */
class LoggedPaymentAlerts : PaymentAlerts {
    private val log = LoggerFactory.getLogger(LoggedPaymentAlerts::class.java)

    override fun credentialsRefused(partner: String, network: Network) {
        log.error("payment partner refused our keys: partner={} network={}", partner, network)
    }

    override fun accessDenied(partner: String, network: Network) {
        log.error("payment partner denied us access: partner={} network={}", partner, network)
    }

    override fun contractMismatch(
        partner: String,
        network: Network,
        blockchain: String,
        match: String,
    ) {
        log.error(
            "payment route closed, the partner's USDC contract isn't ours: partner={} network={} blockchain={} match={}",
            partner,
            network,
            blockchain,
            match,
        )
    }

    override fun unsettled(call: PartnerCall) = report("payment partner call still unsettled", call)

    override fun needsStaff(call: PartnerCall) = report("payment partner call needs a person", call)

    override fun unrecognisedStatus(call: PartnerCall) =
        report("payment partner gave an order a status we don't know", call)

    override fun stuck(what: String, reason: String) {
        log.warn("payments step not done, will be tried again: what={} reason={}", what, reason)
    }

    override fun unknownOrder(
        partner: String,
        network: Network,
        partnerOrderId: String,
    ) {
        log.info(
            "payment partner rang for an order we don't know: partner={} network={} partnerOrder={}",
            partner,
            network,
            partnerOrderId,
        )
    }

    private fun report(what: String, call: PartnerCall) {
        log.error(
            "$what: call={} kind={} order={} partner={} network={} partnerOrder={} lookups={}",
            call.callId,
            call.key.kind,
            call.key.orderId,
            call.key.partner,
            call.key.network,
            call.key.partnerOrderId,
            call.lookups,
        )
    }
}
