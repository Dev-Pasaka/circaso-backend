package com.circaso.payments.domain.usecases

import com.circaso.payments.api.CashOutOrder
import com.circaso.payments.api.CashOutQuoteOwner
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutPageCursor
import com.circaso.payments.domain.models.CashOutReason
import com.circaso.payments.domain.models.CashOutState
import com.circaso.payments.domain.models.MoveSource
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.repositories.CashOutRepository
import com.circaso.payments.domain.repositories.PriceRepository
import com.circaso.payments.domain.support.CashOutFlow
import com.circaso.payments.domain.support.CashOutGate
import com.circaso.payments.domain.support.CashOutViews
import com.circaso.payments.domain.support.OnItsWay
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.wallet.api.SaleDeposit
import com.circaso.wallet.api.Wallets
import java.time.Clock
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/** Whom we gave a price. An order made from it still tells once the price itself is purged. */
class FindCashOutQuoteOwner(private val prices: PriceRepository, private val orders: CashOutRepository) {
    suspend operator fun invoke(userId: UserId, quoteId: UUID): CashOutQuoteOwner =
        when (prices.find(quoteId)?.userId ?: orders.byQuote(quoteId)?.userId) {
            null -> CashOutQuoteOwner.NOBODY
            userId -> CashOutQuoteOwner.THEY
            else -> CashOutQuoteOwner.SOMEBODY_ELSE
        }
}

/** One order, to the person who made it; null for anybody else. */
class GetCashOut(private val orders: CashOutRepository, private val views: CashOutViews) {
    suspend operator fun invoke(userId: UserId, orderId: UUID): CashOutOrder? =
        orders.find(PaymentOrderId(orderId))?.takeIf { it.userId == userId }?.let(views::of)
}

/** A person's orders on a network, newest first. */
class ListCashOuts(private val orders: CashOutRepository, private val views: CashOutViews) {
    suspend operator fun invoke(
        userId: UserId,
        network: Network,
        limit: Int,
        after: CashOutPageCursor?,
    ): List<CashOutOrder> = orders.ofUser(userId, network, limit, after).map(views::of)
}

/** The order that keeps a person from starting another, a top-up included. */
class FindOpenCashOut(private val orders: CashOutRepository) {
    suspend operator fun invoke(userId: UserId): UUID? = orders.openIdOf(userId)?.value
}

/** Who made an order, whatever became of it; null when it isn't one of ours. */
class FindCashOutPayer(private val orders: CashOutRepository) {
    suspend operator fun invoke(orderId: UUID): UserId? = orders.find(PaymentOrderId(orderId))?.userId
}

/** Whether an id is one of our orders, whoever made it and whatever became of it. */
class IsCashOut(private val orders: CashOutRepository) {
    suspend operator fun invoke(orderId: UUID): Boolean = orders.find(PaymentOrderId(orderId)) != null
}

/**
 * Cancels before anything was sent, on our side only: the partner isn't told, so a payment signed at the last second
 * is still taken by it and the order then goes on. Once a payment has left it is refused.
 */
class CancelCashOut(
    private val orders: CashOutRepository,
    private val wallets: Wallets,
    private val flow: CashOutFlow,
    private val views: CashOutViews,
) {
    suspend operator fun invoke(userId: UserId, orderId: UUID): Resource<CashOutOrder> {
        val order =
            orders.find(PaymentOrderId(orderId))?.takeIf { it.userId == userId }
                ?: return Resource.error(PaymentsError.OrderNotFound)
        val isPayable = order.state == CashOutState.AWAITING_TRANSFER
        if (!isPayable || OnItsWay.hasLeft(wallets.transferForOrder(orderId))) {
            return Resource.error(PaymentsError.OrderNotCancellable)
        }
        val after =
            flow.move(order.orderId, MoveSource.PERSON) { current ->
                current
                    .takeIf { it.state == CashOutState.AWAITING_TRANSFER }
                    ?.ended(CashOutState.CANCELLED, CashOutReason.CANCELLED)
            }
        return if (after?.state == CashOutState.CANCELLED) {
            Resource.success(views.of(after))
        } else {
            Resource.error(PaymentsError.OrderNotCancellable)
        }
    }
}

/**
 * The wallet's question before it prepares a payment that names one of our orders: what exactly pays it now. Null once
 * the order no longer waits, past its deadline, and when the person is barred or nobody can say whether they are. The
 * wallet then refuses the payment, before anything is signed.
 */
class FindCashOutDeposit(
    private val orders: CashOutRepository,
    private val gate: CashOutGate,
    private val alerts: PaymentAlerts,
    private val clock: Clock,
) {
    suspend operator fun invoke(orderId: UUID): SaleDeposit? {
        val order = orders.find(PaymentOrderId(orderId)) ?: return null
        val address = order.depositAddress ?: return null
        val isWaiting = order.state == CashOutState.AWAITING_TRANSFER && clock.instant().isBefore(order.payBy)
        if (!isWaiting || !isClear(order)) return null
        return SaleDeposit(
            orderId = orderId,
            payer = order.userId,
            blockchain = order.blockchain,
            address = address,
            tokenAddress = order.tokenAddress,
            amountMinor = order.pay.amountMinor.longValueExact(),
            fundBy = order.payBy,
        )
    }

    private suspend fun isClear(order: CashOut): Boolean =
        try {
            gate.isKnownClear(order.userId, order.network)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            alerts.stuck("block check for order ${order.orderId}", e::class.simpleName.orEmpty())
            false
        }
}
