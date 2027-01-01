package com.circaso.payments.presentation.api

import com.circaso.payments.api.CashOutCursor
import com.circaso.payments.api.CashOutQuoteOwner
import com.circaso.payments.api.PartnerTopUps
import com.circaso.payments.api.TopUpOffer
import com.circaso.payments.api.TopUpPriceAsk
import com.circaso.payments.api.TopUpPriceView
import com.circaso.payments.api.TopUpStart
import com.circaso.payments.api.TopUpView
import com.circaso.payments.domain.models.CashOutPageCursor
import com.circaso.payments.presentation.services.TopUpService
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.util.UUID

/** `payments:api`'s top-up contract, over the service. */
class PartnerTopUpsImpl(private val topUps: TopUpService) : PartnerTopUps {
    override suspend fun isOpenTo(userId: UserId, network: Network): Boolean = topUps.isOpenTo(userId, network)

    override suspend fun offer(userId: UserId, network: Network): TopUpOffer? = topUps.offer(userId, network)

    override suspend fun quote(request: TopUpPriceAsk): Resource<TopUpPriceView> = topUps.quote(request)

    override suspend fun quoteOwner(userId: UserId, quoteId: UUID): CashOutQuoteOwner =
        topUps.quoteOwner(userId, quoteId)

    override suspend fun start(request: TopUpStart): Resource<TopUpView> = topUps.start(request)

    override suspend fun order(userId: UserId, orderId: UUID): TopUpView? = topUps.order(userId, orderId)

    override suspend fun unsettled(userId: UserId, network: Network): TopUpView? = topUps.unsettled(userId, network)

    override suspend fun orders(
        userId: UserId,
        network: Network,
        limit: Int,
        after: CashOutCursor?,
    ): List<TopUpView> =
        topUps.orders(userId, network, limit, after?.let { CashOutPageCursor(it.createdAt, it.orderId) })

    override suspend fun prompt(userId: UserId, orderId: UUID): Resource<TopUpView> = topUps.prompt(userId, orderId)

    override suspend fun confirm(userId: UserId, orderId: UUID): Resource<TopUpView> = topUps.confirm(userId, orderId)

    override suspend fun cancel(userId: UserId, orderId: UUID): Resource<TopUpView> = topUps.cancel(userId, orderId)

    override suspend fun giveMpesaCode(
        userId: UserId,
        orderId: UUID,
        code: String,
    ): Resource<TopUpView> = topUps.mpesaCode(userId, orderId, code)
}
