package com.circaso.payments.data.support

import com.circaso.integrations.api.CustodySeeds
import com.circaso.integrations.api.CustodySetups
import com.circaso.payments.domain.ports.UsdcContracts
import com.circaso.shared.Asset
import com.circaso.shared.Network

/**
 * The USDC contract on a chain as custody's settings name it: the wallet's tables once it has read them
 * ([CustodySetups], bound by the wallet module), the built-in seeds until then.
 */
class SettingsUsdcContracts(private val setups: () -> CustodySetups?, private val seeds: CustodySeeds) : UsdcContracts {
    override fun contractOn(network: Network, blockchain: String): String? =
        (setups()?.current(network) ?: seeds.seed(network))
            .supported
            .find(blockchain)
            ?.assets
            ?.firstOrNull { it.symbol == Asset.USDC.symbol }
            ?.tokenAddress
            ?.takeIf { it.isNotBlank() }
}
