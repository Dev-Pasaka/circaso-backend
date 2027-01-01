package com.circaso.payments.domain.models

import com.circaso.integrations.api.MobileOperator
import com.circaso.integrations.api.OneTimeCode
import com.circaso.integrations.api.PartnerLimits
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PayoutKind
import com.circaso.integrations.api.PayoutRoute
import com.circaso.integrations.api.TopUpLimits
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
    /** Null when the partner takes no top-ups, or wasn't asked. */
    val topUps: TopUpCheck? = null,
)

/** The ways in at a partner, as [PartnerCheck] has the ways out. */
class TopUpCheck(val problem: String?, val oneTimeCode: OneTimeCode, val routes: List<TopUpRouteCheck>)

/** [check] carries no limits: a top-up's are the other way round, in [limits]. */
class TopUpRouteCheck(val check: RouteCheck, val limits: TopUpLimits?)

/** Why a route a partner offers is never used. */
enum class RouteClosure {
    /** A top-up is paid from a Safaricom number only. */
    OPERATOR_NOT_USED,

    /** Another coin, currency or country. */
    NOT_USDC_TO_KES,

    /** Not the one chain people cash out from on this network. */
    CHAIN_NOT_USED,

    /** The adapter doesn't know whose network the partner's code means. */
    OPERATOR_UNKNOWN,
    CONTRACT_DIFFERS,
    CONTRACT_NOT_SET,

    /** The same way out more than once: which one would pay is a guess, so none is used. */
    LISTED_TWICE,

    /** Its limits are in other money than the route's. */
    LIMITS_UNUSABLE,
}

class RouteCheck(
    val route: PayoutRoute,
    val contract: ContractMatch,
    val limits: PartnerLimits?,
    val problem: String?,
    /** Null when it is used. */
    val closed: RouteClosure?,
)
