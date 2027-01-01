package com.circaso.payments.domain.support

import com.circaso.integrations.api.PaymentPartners
import com.circaso.integrations.api.TopUpPartner
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.models.TopUpState
import com.circaso.payments.domain.repositories.TopUpRepository
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.time.Clock
import java.util.UUID

/**
 * What the three requests of a person about their order begin with: the order as the partner has it at this moment.
 * What may be done is only ever decided by that, so a partner that can't be read means nothing is sent.
 */
class TopUpAtPartner(
    private val orders: TopUpRepository,
    private val partners: PaymentPartners,
    private val calls: PartnerCalls,
    private val driver: TopUpDriver,
    private val clock: Clock,
) {
    class Now(val order: TopUp, val partner: TopUpPartner, val actions: TopUpActions)

    /** [refusal] is the answer for an order that isn't waiting for its payment any more. */
    suspend fun look(
        userId: UserId,
        orderId: UUID,
        refusal: PaymentsError,
    ): Resource<Now> {
        val order =
            orders.find(PaymentOrderId(orderId))?.takeIf { it.userId == userId }
                ?: return Resource.error(PaymentsError.OrderNotFound)
        if (order.state != TopUpState.AWAITING_PAYMENT) return Resource.error(refusal)
        val partner =
            partners.named(order.partner)?.topUps ?: return Resource.error(PaymentsError.PartnerUnavailable)
        val fresh = driver.advance(order)
        if (!fresh.isRead) return Resource.error(PaymentsError.PartnerUnavailable)
        val made = calls.of(order.orderId)
        return Resource.success(Now(fresh.order, partner, TopUpActions.of(fresh.order, made, clock.instant())))
    }
}
