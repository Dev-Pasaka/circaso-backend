package com.circaso.ramp.domain.models

import com.circaso.payments.api.TopUpPriceView
import com.circaso.payments.api.TopUpView
import com.circaso.ramp.api.QuoteId
import com.circaso.shared.FieldError
import com.circaso.shared.Network
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.SharedError
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID

/** A payment partner's price for somebody buying (2027-01-01). Its rules are payments'; the ramp only shows it. */
data class PartnerPurchaseQuote(val quote: TopUpPriceView) : UserQuote

/** A purchase through a payment partner: it lives in payments, and the app sees it among the ramp's orders. */
data class PartnerPurchase(val order: TopUpView) : UserOrder {
    override val id: UUID get() = order.orderId
    override val createdAt: Instant get() = order.createdAt
}

/** R3's input before it is known whose price it is. [phone] is null when none was given, or none that is a number. */
data class BuyCommand(
    val userId: UserId,
    val network: Network,
    val quoteId: QuoteId,
    val phone: PhoneNumber?,
) {
    /** A merchant's prompt goes to the number the app names; a partner's only ever to the account's own. */
    fun toMerchant(): Resource<StartOnRampCommand> =
        phone?.let { Resource.success(StartOnRampCommand(userId, network, quoteId, it)) }
            ?: Resource.error(SharedError.Malformed(listOf(FieldError("phone", "not an E.164 number"))))
}
