package com.circaso.payments.domain.support

import com.circaso.integrations.api.PayoutRoute
import com.circaso.payments.domain.models.ContractMatch
import com.circaso.payments.domain.ports.UsdcContracts
import com.circaso.shared.Network

/**
 * Whether the USDC a partner takes on a route is the USDC we hold there. A look-alike coin or a changed address must
 * close the route before anybody's money moves.
 */
class RouteContracts(private val contracts: UsdcContracts) {
    fun match(network: Network, route: PayoutRoute): ContractMatch {
        val ours = contracts.contractOn(network, route.blockchain) ?: return ContractMatch.NOT_SET
        // An EVM address means the same in any case; other chains' addresses don't.
        val ignoreCase = ours.startsWith("0x", ignoreCase = true)
        return if (route.tokenAddress.equals(ours, ignoreCase)) ContractMatch.MATCHES else ContractMatch.DIFFERS
    }
}
