package com.circaso.payments.domain.support

import com.circaso.integrations.api.MobileOperator
import com.circaso.shared.PhoneNumber

/**
 * Whose network a Kenyan mobile number was issued on, by its prefix. A number moved to another operator keeps its
 * prefix, which nothing here can see; M-Pesa then refuses the payout and the partner gives the USDC back.
 */
internal object SafaricomNumbers {
    /** The three digits after `+254`. */
    private val ISSUED: Set<Int> =
        listOf(700..729, 740..743, 745..746, 748..748, 757..759, 768..769, 790..799, 110..115)
            .flatMap { it }
            .toSet()

    private val KENYAN_MOBILE = Regex("\\+254([17][0-9]{2})[0-9]{6}")

    /** Safaricom, or null for any other number: nobody else is paid. */
    fun operatorOf(phone: PhoneNumber): MobileOperator? {
        val prefix =
            KENYAN_MOBILE
                .matchEntire(phone.e164)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
        return MobileOperator.SAFARICOM.takeIf { prefix in ISSUED }
    }
}
