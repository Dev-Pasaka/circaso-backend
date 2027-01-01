package com.circaso.payments.data.support

import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.domain.models.PayoutWay
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.ports.OrderAlert
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.ports.TopUpAlert
import com.circaso.shared.Network
import com.circaso.shared.UserId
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

    override fun routeClosedToUs(partner: String, network: Network) {
        log.error(
            "payment partner keeps a route closed to our account, ask it to open it: partner={} network={}",
            partner,
            network,
        )
    }

    override fun oneTimeCodeAsked(partner: String, network: Network) {
        log.error(
            "payment partner asks people for a one-time code, its route is closed until that is off: " +
                "partner={} network={}",
            partner,
            network,
        )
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

    override fun ambiguousRoute(
        partner: String,
        network: Network,
        way: PayoutWay,
    ) {
        log.error(
            "payment partner lists several routes where one is expected, none is used: " +
                "partner={} network={} blockchain={} kind={} operator={}",
            partner,
            network,
            way.blockchain,
            way.kind,
            way.operator,
        )
    }

    override fun unsettled(call: PartnerCall) = report("payment partner call still unsettled", call)

    override fun needsStaff(call: PartnerCall) = report("payment partner call needs a person", call)

    override fun unsentConfirm(call: PartnerCall) =
        report("payment partner still not told of a deposit, the confirmation never left this server", call)

    override fun foreignOrder(call: PartnerCall) =
        report("payment partner answered with an order that doesn't carry our reference", call)

    override fun outcomeLost(call: PartnerCall, reason: String) {
        log.warn(
            "payment partner request has no recorded outcome, it is never sent again and its order is read back: " +
                "call={} kind={} order={} partner={} reason={}",
            call.callId,
            call.key.kind,
            call.key.orderId,
            call.key.partner,
            reason,
        )
    }

    override fun unrecognisedStatus(call: PartnerCall) =
        report("payment partner gave an order a status we don't know", call)

    override fun order(
        what: OrderAlert,
        order: CashOut,
        detail: String?,
    ) {
        log.error(
            "cash-out needs a look: what={} detail={} order={} state={} reason={} partner={} network={} " +
                "partnerOrder={} partnerStatus={} transfer={}",
            what,
            detail,
            order.orderId,
            order.state,
            order.failureReason?.code,
            order.partner,
            order.network,
            order.partnerOrderId,
            order.partnerSide?.status,
            order.funding?.transferId,
        )
    }

    override fun topUp(
        what: TopUpAlert,
        order: TopUp,
        detail: String?,
    ) {
        log.error(
            "top-up needs a look: what={} detail={} order={} state={} reason={} partner={} network={} " +
                "partnerOrder={} partnerStatus={}",
            what,
            detail,
            order.orderId,
            order.state,
            order.failureReason?.code,
            order.partner,
            order.network,
            order.partnerOrderId,
            order.partnerSide?.status,
        )
    }

    override fun verificationUnknown(
        partner: String,
        network: Network,
        userId: UserId,
        problem: String,
    ) {
        log.error(
            "nobody can say whether a person may top up, so they can't: partner={} network={} user={} problem={}",
            partner,
            network,
            userId,
            problem,
        )
    }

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
            "$what: call={} kind={} order={} partner={} network={} partnerOrder={} refused={} lookups={}",
            call.callId,
            call.key.kind,
            call.key.orderId,
            call.key.partner,
            call.key.network,
            call.key.partnerOrderId,
            call.reason,
            call.lookups,
        )
    }
}
