package com.circaso.payments.presentation.services

import com.circaso.payments.api.CashOutAsk
import com.circaso.payments.api.CashOutConsent
import com.circaso.payments.api.CashOutOffer
import com.circaso.payments.api.CashOutOrder
import com.circaso.payments.api.CashOutQuote
import com.circaso.payments.api.CashOutQuoteOwner
import com.circaso.payments.api.CashOutStart
import com.circaso.payments.domain.models.CashOutPageCursor
import com.circaso.payments.domain.usecases.CancelCashOut
import com.circaso.payments.domain.usecases.FindCashOutQuoteOwner
import com.circaso.payments.domain.usecases.FindOpenCashOut
import com.circaso.payments.domain.usecases.GetCashOut
import com.circaso.payments.domain.usecases.GetCashOutOffer
import com.circaso.payments.domain.usecases.GetConsent
import com.circaso.payments.domain.usecases.IsCashOut
import com.circaso.payments.domain.usecases.IsPartnerRoute
import com.circaso.payments.domain.usecases.ListCashOuts
import com.circaso.payments.domain.usecases.PriceCashOut
import com.circaso.payments.domain.usecases.RecordConsent
import com.circaso.payments.domain.usecases.StartCashOut
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.util.UUID

/** What comes before an order: whether the route is open, what it takes, the consent and the price. */
class CashOutOfferService(
    private val isPartnerRoute: IsPartnerRoute,
    private val getOffer: GetCashOutOffer,
    private val getConsent: GetConsent,
    private val recordConsent: RecordConsent,
    private val priceCashOut: PriceCashOut,
    private val findQuoteOwner: FindCashOutQuoteOwner,
) {
    suspend fun isOpenTo(userId: UserId, network: Network): Boolean = isPartnerRoute(userId, network)

    suspend fun offer(userId: UserId, network: Network): CashOutOffer? = getOffer(userId, network)

    suspend fun consent(userId: UserId, network: Network): Resource<CashOutConsent> = getConsent(userId, network)

    suspend fun agree(
        userId: UserId,
        network: Network,
        version: String,
    ): Resource<CashOutConsent> = recordConsent(userId, network, version)

    suspend fun quote(request: CashOutAsk): Resource<CashOutQuote> = priceCashOut(request)

    suspend fun quoteOwner(userId: UserId, quoteId: UUID): CashOutQuoteOwner = findQuoteOwner(userId, quoteId)
}

/** People's own orders. */
class CashOutService(
    private val startCashOut: StartCashOut,
    private val getCashOut: GetCashOut,
    private val listCashOuts: ListCashOuts,
    private val cancelCashOut: CancelCashOut,
    private val findOpenCashOut: FindOpenCashOut,
    private val isCashOut: IsCashOut,
) {
    suspend fun start(command: CashOutStart): Resource<CashOutOrder> = startCashOut(command)

    suspend fun order(userId: UserId, orderId: UUID): CashOutOrder? = getCashOut(userId, orderId)

    suspend fun orders(
        userId: UserId,
        network: Network,
        limit: Int,
        after: CashOutPageCursor?,
    ): List<CashOutOrder> = listCashOuts(userId, network, limit, after)

    suspend fun cancel(userId: UserId, orderId: UUID): Resource<CashOutOrder> = cancelCashOut(userId, orderId)

    suspend fun openOrderId(userId: UserId): UUID? = findOpenCashOut(userId)

    suspend fun isOrder(orderId: UUID): Boolean = isCashOut(orderId)
}
