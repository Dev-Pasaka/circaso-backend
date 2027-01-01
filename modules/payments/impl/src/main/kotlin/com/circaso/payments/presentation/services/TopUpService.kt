package com.circaso.payments.presentation.services

import com.circaso.payments.api.CashOutQuoteOwner
import com.circaso.payments.api.TopUpOffer
import com.circaso.payments.api.TopUpPriceAsk
import com.circaso.payments.api.TopUpPriceView
import com.circaso.payments.api.TopUpStart
import com.circaso.payments.api.TopUpView
import com.circaso.payments.domain.models.CashOutPageCursor
import com.circaso.payments.domain.usecases.CancelTopUp
import com.circaso.payments.domain.usecases.ConfirmTopUp
import com.circaso.payments.domain.usecases.FindTopUpQuoteOwner
import com.circaso.payments.domain.usecases.FindUnsettledTopUp
import com.circaso.payments.domain.usecases.GetTopUp
import com.circaso.payments.domain.usecases.GetTopUpOffer
import com.circaso.payments.domain.usecases.GiveMpesaCode
import com.circaso.payments.domain.usecases.IsTopUpOpen
import com.circaso.payments.domain.usecases.ListTopUps
import com.circaso.payments.domain.usecases.PriceTopUp
import com.circaso.payments.domain.usecases.PromptTopUp
import com.circaso.payments.domain.usecases.StartTopUp
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.util.UUID

/** People's own top-ups through a partner. */
class TopUpService(
    private val isTopUpOpen: IsTopUpOpen,
    private val getOffer: GetTopUpOffer,
    private val priceTopUp: PriceTopUp,
    private val findQuoteOwner: FindTopUpQuoteOwner,
    private val startTopUp: StartTopUp,
    private val getTopUp: GetTopUp,
    private val listTopUps: ListTopUps,
    private val findUnsettled: FindUnsettledTopUp,
    private val promptTopUp: PromptTopUp,
    private val confirmTopUp: ConfirmTopUp,
    private val cancelTopUp: CancelTopUp,
    private val giveMpesaCode: GiveMpesaCode,
) {
    suspend fun isOpenTo(userId: UserId, network: Network): Boolean = isTopUpOpen(userId, network)

    suspend fun offer(userId: UserId, network: Network): TopUpOffer? = getOffer(userId, network)

    suspend fun quote(request: TopUpPriceAsk): Resource<TopUpPriceView> = priceTopUp(request)

    suspend fun quoteOwner(userId: UserId, quoteId: UUID): CashOutQuoteOwner = findQuoteOwner(userId, quoteId)

    suspend fun start(command: TopUpStart): Resource<TopUpView> = startTopUp(command)

    suspend fun order(userId: UserId, orderId: UUID): TopUpView? = getTopUp(userId, orderId)

    suspend fun unsettled(userId: UserId, network: Network): TopUpView? = findUnsettled(userId, network)

    suspend fun orders(
        userId: UserId,
        network: Network,
        limit: Int,
        after: CashOutPageCursor?,
    ): List<TopUpView> = listTopUps(userId, network, limit, after)

    suspend fun prompt(userId: UserId, orderId: UUID): Resource<TopUpView> = promptTopUp(userId, orderId)

    suspend fun confirm(userId: UserId, orderId: UUID): Resource<TopUpView> = confirmTopUp(userId, orderId)

    suspend fun cancel(userId: UserId, orderId: UUID): Resource<TopUpView> = cancelTopUp(userId, orderId)

    suspend fun mpesaCode(
        userId: UserId,
        orderId: UUID,
        code: String,
    ): Resource<TopUpView> = giveMpesaCode(userId, orderId, code)
}
