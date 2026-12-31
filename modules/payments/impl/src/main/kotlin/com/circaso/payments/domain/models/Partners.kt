package com.circaso.payments.domain.models

import com.circaso.integrations.api.MobileOperator
import com.circaso.integrations.api.PartnerLimits
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PayoutKind
import com.circaso.integrations.api.PayoutRoute
import com.circaso.shared.Network

/**
 * Where the USDC leaves from and whose network the shillings go to. Both are settled before a partner is looked for: the
 * USDC is on that chain, and the payee's phone is with that operator.
 */
data class PayoutWay(
    val blockchain: String,
    val kind: PayoutKind,
    /** Needed for mobile money. */
    val operator: MobileOperator?,
) {
    init {
        require(kind != PayoutKind.MOBILE_MONEY || operator != null) { "Mobile money needs the payee's operator" }
    }
}

/** The partner a payout goes to: its [route] pays from our USDC contract and [limits] fit the amount. */
class PartnerPick(
    val name: String,
    val partner: PaymentPartner,
    val route: PayoutRoute,
    val limits: PartnerLimits,
)

/** A partner's USDC contract beside ours (custody's settings). Only [MATCHES] is ever used. */
enum class ContractMatch {
    MATCHES,
    DIFFERS,

    /** We hold no USDC contract on that chain. */
    NOT_SET,
}

/** What a partner offers right now, for staff. [problem] is a code; null when the routes were read. */
class PartnerCheck(
    val name: String,
    val network: Network,
    val isAvailable: Boolean,
    val problem: String?,
    val routes: List<RouteCheck>,
)

/** Why a route a partner offers is never used. */
enum class RouteClosure {
    /** The adapter doesn't know whose network the partner's code means. */
    OPERATOR_UNKNOWN,
    CONTRACT_DIFFERS,
    CONTRACT_NOT_SET,
}

class RouteCheck(
    val route: PayoutRoute,
    val contract: ContractMatch,
    val limits: PartnerLimits?,
    val problem: String?,
) {
    val closed: RouteClosure?
        get() =
            when {
                route.kind == PayoutKind.MOBILE_MONEY && route.operator == null -> RouteClosure.OPERATOR_UNKNOWN
                contract == ContractMatch.DIFFERS -> RouteClosure.CONTRACT_DIFFERS
                contract == ContractMatch.NOT_SET -> RouteClosure.CONTRACT_NOT_SET
                else -> null
            }
}
