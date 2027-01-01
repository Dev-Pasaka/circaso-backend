package com.circaso.ramp.presentation.services

import com.circaso.ramp.api.RampOrderId
import com.circaso.ramp.domain.models.BuyCommand
import com.circaso.ramp.domain.models.KycView
import com.circaso.ramp.domain.models.PageCursor
import com.circaso.ramp.domain.models.QuoteCommand
import com.circaso.ramp.domain.models.RampStatus
import com.circaso.ramp.domain.models.StartOffRampCommand
import com.circaso.ramp.domain.models.UserOrder
import com.circaso.ramp.domain.models.UserQuote
import com.circaso.ramp.domain.usecases.CancelOrder
import com.circaso.ramp.domain.usecases.CancelPartnerPurchase
import com.circaso.ramp.domain.usecases.CancelPartnerSale
import com.circaso.ramp.domain.usecases.CreateQuote
import com.circaso.ramp.domain.usecases.GetOrder
import com.circaso.ramp.domain.usecases.GetPartnerPurchase
import com.circaso.ramp.domain.usecases.GetPartnerSale
import com.circaso.ramp.domain.usecases.GetRampStatus
import com.circaso.ramp.domain.usecases.GetUserKyc
import com.circaso.ramp.domain.usecases.ListOrders
import com.circaso.ramp.domain.usecases.QuotePartnerPurchase
import com.circaso.ramp.domain.usecases.QuotePartnerSale
import com.circaso.ramp.domain.usecases.StartOffRamp
import com.circaso.ramp.domain.usecases.StartOnRamp
import com.circaso.ramp.domain.usecases.StartPartnerPurchase
import com.circaso.ramp.domain.usecases.StartPartnerSale
import com.circaso.ramp.domain.usecases.StartUserKyc
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.flatMap

/**
 * What the app asks the ramp (R0–R7). No logic of its own: each method is one use case, or the partner's one with the
 * merchants' behind it for whoever it says nothing about.
 */
class RampService(
    private val getStatus: GetRampStatus,
    private val createQuote: CreateQuote,
    private val startOnRamp: StartOnRamp,
    private val getOrder: GetOrder,
    private val listOrders: ListOrders,
    private val cancelOrder: CancelOrder,
    private val startUserKyc: StartUserKyc,
    private val getUserKyc: GetUserKyc,
    private val startOffRamp: StartOffRamp,
    private val quotePartnerSale: QuotePartnerSale,
    private val startPartnerSale: StartPartnerSale,
    private val getPartnerSale: GetPartnerSale,
    private val cancelPartnerSale: CancelPartnerSale,
    private val quotePartnerPurchase: QuotePartnerPurchase,
    private val startPartnerPurchase: StartPartnerPurchase,
    private val getPartnerPurchase: GetPartnerPurchase,
    private val cancelPartnerPurchase: CancelPartnerPurchase,
) {
    suspend fun sell(command: StartOffRampCommand, ipAddress: String): Resource<UserOrder> =
        startPartnerSale(command, ipAddress) ?: startOffRamp(command)

    suspend fun startKyc(userId: UserId, network: Network): Resource<KycView> = startUserKyc(userId, network)

    suspend fun kyc(userId: UserId, network: Network): Resource<KycView> = getUserKyc(userId, network)

    suspend fun status(userId: UserId, network: Network): Resource<RampStatus> = getStatus(userId, network)

    suspend fun quote(command: QuoteCommand): Resource<UserQuote> =
        quotePartnerSale(command) ?: quotePartnerPurchase(command) ?: createQuote(command)

    suspend fun buy(command: BuyCommand, ipAddress: String): Resource<UserOrder> =
        startPartnerPurchase(command, ipAddress) ?: command.toMerchant().flatMap { startOnRamp(it) }

    suspend fun order(userId: UserId, orderId: RampOrderId): Resource<UserOrder> =
        (getPartnerSale(userId, orderId) ?: getPartnerPurchase(userId, orderId))?.let { Resource.success(it) }
            ?: getOrder(userId, orderId)

    suspend fun orders(
        userId: UserId,
        network: Network,
        limit: Int,
        after: PageCursor?,
    ): Resource<List<UserOrder>> = listOrders(userId, network, limit, after)

    suspend fun cancel(userId: UserId, orderId: RampOrderId): Resource<UserOrder> =
        cancelPartnerSale(userId, orderId) ?: cancelPartnerPurchase(userId, orderId) ?: cancelOrder(userId, orderId)
}
