package com.circaso.payments.domain.support

import com.circaso.integrations.api.MobileOperator
import com.circaso.integrations.api.PayoutKind
import com.circaso.payments.domain.models.PayoutWay
import com.circaso.shared.Network

/** The one chain people cash out from on each network. A partner that lists more is asked for this one only. */
internal object CashOutChains {
    fun of(network: Network): String =
        when (network) {
            Network.MAINNET -> "BASE"
            Network.TESTNET -> "BASE-SEPOLIA"
        }

    /** Out of [network]'s chain to M-Pesa, the one kind of payee there is. */
    fun way(network: Network, operator: MobileOperator = MobileOperator.SAFARICOM): PayoutWay =
        PayoutWay(of(network), PayoutKind.MOBILE_MONEY, operator)
}
