package com.circaso.payments.presentation.api

import com.circaso.payments.api.CashOutAsk
import com.circaso.payments.api.CashOutConsent
import com.circaso.payments.api.CashOutCursor
import com.circaso.payments.api.CashOutOffer
import com.circaso.payments.api.CashOutOrder
import com.circaso.payments.api.CashOutQuote
import com.circaso.payments.api.CashOutQuoteOwner
import com.circaso.payments.api.CashOutStart
import com.circaso.payments.api.PartnerCashOut
import com.circaso.payments.domain.models.CashOutPageCursor
import com.circaso.payments.presentation.services.CashOutEventsService
import com.circaso.payments.presentation.services.CashOutOfferService
import com.circaso.payments.presentation.services.CashOutService
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.wallet.api.RampSaleDeposits
import com.circaso.wallet.api.SaleDeposit
import java.util.UUID

/** `payments:api`'s cash-out contract, over the services. */
class PartnerCashOutImpl(private val offers: CashOutOfferService, private val orders: CashOutService) :
    PartnerCashOut {
    override suspend fun isOpenTo(userId: UserId, network: Network): Boolean = offers.isOpenTo(userId, network)

    override suspend fun offer(userId: UserId, network: Network): CashOutOffer? = offers.offer(userId, network)

    override suspend fun consent(userId: UserId, network: Network): Resource<CashOutConsent> =
        offers.consent(userId, network)

    override suspend fun agree(
        userId: UserId,
        network: Network,
        version: String,
    ): Resource<CashOutConsent> = offers.agree(userId, network, version)

    override suspend fun quote(request: CashOutAsk): Resource<CashOutQuote> = offers.quote(request)

    override suspend fun quoteOwner(userId: UserId, quoteId: UUID): CashOutQuoteOwner =
        offers.quoteOwner(userId, quoteId)

    override suspend fun start(request: CashOutStart): Resource<CashOutOrder> = orders.start(request)

    override suspend fun order(userId: UserId, orderId: UUID): CashOutOrder? = orders.order(userId, orderId)

    override suspend fun orders(
        userId: UserId,
        network: Network,
        limit: Int,
        after: CashOutCursor?,
    ): List<CashOutOrder> =
        orders.orders(userId, network, limit, after?.let { CashOutPageCursor(it.createdAt, it.orderId) })

    override suspend fun cancel(userId: UserId, orderId: UUID): Resource<CashOutOrder> = orders.cancel(userId, orderId)

    override suspend fun openOrderId(userId: UserId): UUID? = orders.openOrderId(userId)

    override suspend fun isOrder(orderId: UUID): Boolean = orders.isOrder(orderId)
}

/**
 * The wallet's [RampSaleDeposits] for partners' orders: each takes its exact payment or none, for good, since USDC that
 * reached a partner is out of Circaso's hands.
 */
class CashOutDeposits(private val events: CashOutEventsService) : RampSaleDeposits {
    override suspend fun awaiting(orderId: UUID): SaleDeposit? = events.deposit(orderId)

    override suspend fun mustMatch(orderId: UUID): Boolean = events.isOrder(orderId)

    override suspend fun payerOf(orderId: UUID): UserId? = events.payerOf(orderId)
}
