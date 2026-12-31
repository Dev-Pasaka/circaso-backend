package com.circaso.payments.domain.usecases

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PaymentPartners
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutPageCursor
import com.circaso.payments.domain.models.CashOutState
import com.circaso.payments.domain.ports.OrderAlert
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.repositories.CashOutRepository
import com.circaso.payments.domain.support.Reconciliation
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.WalletNetwork
import com.circaso.wallet.api.TransferId
import com.circaso.wallet.api.Wallets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * `payments.compare-cash-outs`: reads every order of the last week back from its partner, and its payment from the
 * wallet, and tells staff where the two sides differ. Finished orders are read too: that is the point, since nothing
 * else looks at them again. It only reads and never moves an order.
 *
 * It goes by our own orders. The partner's contract can't list its orders by date, so one we have no record of at all
 * isn't found here.
 */
class CompareCashOuts(
    private val orders: CashOutRepository,
    private val partners: PaymentPartners,
    private val wallets: Wallets,
    private val alerts: PaymentAlerts,
    private val clock: Clock,
) {
    /** What this process already told staff, so a difference isn't said every run. */
    private val said = ConcurrentHashMap.newKeySet<String>()

    /** How many orders were compared. */
    suspend operator fun invoke(): Int = Network.entries.sumOf { compare(it) }

    private suspend fun compare(network: Network): Int {
        val oldest = clock.instant().minus(LOOK_BACK)
        var after: CashOutPageCursor? = null
        var compared = 0
        do {
            val page = orders.page(network, emptySet(), PAGE, after)
            val recent = page.takeWhile { it.createdAt.isAfter(oldest) }
            recent.forEach { check(it) }
            compared += recent.size
            after = page.lastOrNull()?.let { CashOutPageCursor(it.createdAt, it.orderId.value) }
        } while (page.size == PAGE && recent.size == PAGE)
        // An order that is still not over after a week is out of the pages above, but its USDC isn't back.
        return compared + compareLeftovers(network, oldest)
    }

    private suspend fun compareLeftovers(network: Network, newest: Instant): Int {
        var after: CashOutPageCursor? = CashOutPageCursor(newest, LOWEST)
        var compared = 0
        do {
            val page = orders.page(network, HOLDING, PAGE, after)
            page.forEach { check(it) }
            compared += page.size
            after = page.lastOrNull()?.let { CashOutPageCursor(it.createdAt, it.orderId.value) }
        } while (page.size == PAGE)
        return compared
    }

    /** One order that can't be read must not keep the others from being compared. */
    private suspend fun check(order: CashOut) {
        try {
            val difference = withContext(WalletNetwork(order.network)) { differenceOf(order) } ?: return
            // It may have moved while it was read; then the next run says whether anything is still wrong.
            if (orders.find(order.orderId) != order) return
            if (said.add("${order.orderId}:$difference")) alerts.order(OrderAlert.DIFFERS, order, difference)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            alerts.stuck("comparing order ${order.orderId}", e::class.simpleName.orEmpty())
        }
    }

    private suspend fun differenceOf(order: CashOut): String? {
        val payment = order.funding?.let { wallets.transfer(TransferId(it.transferId)) }
        return Reconciliation.ownDifference(order, payment, clock.instant()) ?: atPartner(order)
    }

    private suspend fun atPartner(order: CashOut): String? {
        val partner = partners.named(order.partner) ?: return null
        val partnerOrderId = order.partnerOrderId
        val read =
            if (partnerOrderId != null) {
                partner.order(order.network, partnerOrderId)
            } else {
                partner.orderByReference(order.network, order.orderId.toString())
            }
        return when (read) {
            is Resource.Success -> {
                read.data?.let { Reconciliation.partnerDifference(order, it) }
            }

            is Resource.Error -> {
                val refusal = (read.error as? IntegrationError.PartnerRefused)?.reason
                "missing_at_partner".takeIf { partnerOrderId != null && refusal == PartnerRefusal.NO_SUCH_ORDER }
            }
        }
    }

    private companion object {
        const val PAGE = 100
        val LOOK_BACK: Duration = Duration.ofDays(7)
        val LOWEST = UUID(0, 0)

        /** Orders that may have somebody's USDC in them. */
        val HOLDING =
            setOf(CashOutState.FUNDED, CashOutState.PAYING_OUT, CashOutState.REFUNDING, CashOutState.REVIEW)
    }
}
