package com.circaso.payments.domain.usecases

import com.circaso.payments.api.CashOutQuoteOwner
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.api.TopUpOffer
import com.circaso.payments.api.TopUpView
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CashOutPageCursor
import com.circaso.payments.domain.models.MoveSource
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.models.TopUpCharge
import com.circaso.payments.domain.models.TopUpState
import com.circaso.payments.domain.repositories.TopUpPriceRepository
import com.circaso.payments.domain.repositories.TopUpRepository
import com.circaso.payments.domain.support.CashOutChains
import com.circaso.payments.domain.support.LiveTopUpLimits
import com.circaso.payments.domain.support.PartnerCalls
import com.circaso.payments.domain.support.TopUpActions
import com.circaso.payments.domain.support.TopUpAtPartner
import com.circaso.payments.domain.support.TopUpDriver
import com.circaso.payments.domain.support.TopUpFlow
import com.circaso.payments.domain.support.TopUpGate
import com.circaso.payments.domain.support.TopUpSchedule
import com.circaso.payments.domain.support.TopUpViews
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.wallet.api.Wallets
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Whether staff have topping up through a partner on for a person on a network. Asks no partner. */
class IsTopUpOpen(private val gate: TopUpGate) {
    suspend operator fun invoke(userId: UserId, network: Network): Boolean = gate.isOn(userId, network)
}

/** What the person needs to know before they buy: the live limits, and whether anything known stands in the way. */
class GetTopUpOffer(
    private val gate: TopUpGate,
    private val live: LiveTopUpLimits,
    private val wallets: Wallets,
    private val views: TopUpViews,
) {
    suspend operator fun invoke(userId: UserId, network: Network): TopUpOffer? {
        if (!gate.isOn(userId, network)) return null
        val chain = CashOutChains.of(network)
        // On without a partner that can do it: nobody sells to them, and that is what they read.
        val settings =
            (gate.route(userId, network) as? Resource.Success)?.data
                ?: return TopUpOffer(null, listOf(chain), null, canBuy = false)
        val partner = gate.offered(settings).first()
        // With no order left to allow, nothing can be taken, whatever the partner says.
        val limits = if (settings.onRampOrdersAllowed > 0) live.on(network) else null
        val isReady =
            limits != null && gate.canAskIdentity && gate.enter(userId, network) is Resource.Success &&
                gate.payerOf(userId) is Resource.Success && wallets.depositAddress(userId, chain) != null
        return TopUpOffer(views.nameOf(partner), listOf(chain), limits?.let(views::of), canBuy = isReady)
    }
}

/** Whom we gave a top-up's price. An order made from it still tells once the price itself is purged. */
class FindTopUpQuoteOwner(private val prices: TopUpPriceRepository, private val orders: TopUpRepository) {
    suspend operator fun invoke(userId: UserId, quoteId: UUID): CashOutQuoteOwner =
        when (prices.find(quoteId)?.userId ?: orders.byQuote(quoteId)?.userId) {
            null -> CashOutQuoteOwner.NOBODY
            userId -> CashOutQuoteOwner.THEY
            else -> CashOutQuoteOwner.SOMEBODY_ELSE
        }
}

/** One top-up, to the person who made it; null for anybody else. */
class GetTopUp(private val orders: TopUpRepository, private val views: TopUpViews) {
    suspend operator fun invoke(userId: UserId, orderId: UUID): TopUpView? =
        orders.find(PaymentOrderId(orderId))?.takeIf { it.userId == userId }?.let { views.of(it) }
}

/**
 * The person's newest top-up that ended, or went to a person here, while a payment for it may still turn up: the app
 * asks about it before they pay for another. It keeps nobody from anything. Null when a newer one is open or settled,
 * and for an order nobody can have been asked to pay.
 */
class FindUnsettledTopUp(
    private val orders: TopUpRepository,
    private val calls: PartnerCalls,
    private val views: TopUpViews,
    private val clock: Clock,
) {
    suspend operator fun invoke(userId: UserId, network: Network): TopUpView? {
        val now = clock.instant()
        for (order in orders.ofUser(userId, network, LOOKED_AT, after = null)) {
            val hasEnded = order.state.isUnpaidEnd || order.state == TopUpState.REVIEW
            if (!hasEnded) return null
            if (!TopUpSchedule.isUnsettled(order, now)) continue
            val made = calls.of(order.orderId)
            val isAbout =
                order.state == TopUpState.REVIEW ||
                    (
                        TopUpActions.chargeOf(order, made) != TopUpCharge.NONE &&
                            TopUpActions.mayHaveBeenAsked(order, made, now)
                    )
            if (isAbout) return views.of(order)
        }
        return null
    }

    private companion object {
        const val LOOKED_AT = 20
    }
}

/** A person's top-ups on a network, newest first. */
class ListTopUps(private val orders: TopUpRepository, private val views: TopUpViews) {
    suspend operator fun invoke(
        userId: UserId,
        network: Network,
        limit: Int,
        after: CashOutPageCursor?,
    ): List<TopUpView> = orders.ofUser(userId, network, limit, after).map { views.of(it) }
}

/**
 * Has an M-Pesa prompt sent: another request for the person's money, so only on their tap, only when the partner says
 * just now that one may go, and each one once. A tap whose answer is lost is never repeated.
 */
class PromptTopUp(
    private val atPartner: TopUpAtPartner,
    private val orders: TopUpRepository,
    private val calls: PartnerCalls,
    private val gate: TopUpGate,
    private val driver: TopUpDriver,
    private val flow: TopUpFlow,
    private val views: TopUpViews,
    private val clock: Clock,
) {
    suspend operator fun invoke(userId: UserId, orderId: UUID): Resource<TopUpView> {
        val now =
            when (val look = atPartner.look(userId, orderId, PaymentsError.PromptNotAvailable)) {
                is Resource.Error -> return look
                is Resource.Success -> look.data
            }
        val isAllowed = now.actions.sendPrompt || now.actions.sendAgain
        if (!isAllowed) return Resource.error(PaymentsError.PromptNotAvailable)
        if (!gate.isKnownClear(userId, now.order.network)) return Resource.error(PaymentsError.Blocked)
        return withContext(NonCancellable) {
            val asked =
                driver.ask(
                    order = now.order,
                    kind = CallKind.PROMPT_TOP_UP,
                    attempt = now.actions.attempt,
                    isWanted = { isStillWanted(now) },
                ) { now.partner.prompt(now.order.network, it) }
            if (asked.isHeldBack) return@withContext Resource.error(PaymentsError.PromptNotAvailable)
            if (asked.isNotSent) return@withContext Resource.error(PaymentsError.PartnerUnavailable)
            Resource.success(views.of(if (asked.isAccepted) prompted(asked.order) else asked.order))
        }
    }

    /** "I've paid", a code or a cancellation from another phone may have come since the partner was asked. */
    private suspend fun isStillWanted(seen: TopUpAtPartner.Now): Boolean {
        val order = orders.lock(seen.order.orderId) ?: return false
        val actions = TopUpActions.of(order, calls.of(order.orderId), clock.instant())
        return (actions.sendPrompt || actions.sendAgain) && actions.attempt == seen.actions.attempt
    }

    private suspend fun prompted(order: TopUp): TopUp =
        flow.move(order.orderId, MoveSource.PERSON) { current ->
            current.copy(promptedAt = clock.instant().truncatedTo(ChronoUnit.MICROS)).takeUnless { it.isOver }
        } ?: order
}

/**
 * "I've paid". It can only come from the person, after a prompt went out and had its time, and the partner is told once.
 * It proves nothing: the order is only paid once the partner says it has the money.
 */
class ConfirmTopUp(
    private val atPartner: TopUpAtPartner,
    private val orders: TopUpRepository,
    private val driver: TopUpDriver,
    private val flow: TopUpFlow,
    private val views: TopUpViews,
    private val clock: Clock,
) {
    suspend operator fun invoke(userId: UserId, orderId: UUID): Resource<TopUpView> {
        known(userId, orderId)?.let { return Resource.success(views.of(it)) }
        val now =
            when (val look = atPartner.look(userId, orderId, PaymentsError.ConfirmNotAvailable)) {
                is Resource.Error -> return look
                is Resource.Success -> look.data
            }
        if (isOnItsWay(now.order)) return Resource.success(views.of(now.order))
        if (!now.actions.confirm) return Resource.error(PaymentsError.ConfirmNotAvailable)
        return withContext(NonCancellable) { tell(now) }
    }

    /** Said before, or seen by the partner already: there is nothing more to say. */
    private suspend fun known(userId: UserId, orderId: UUID): TopUp? =
        orders.find(PaymentOrderId(orderId))?.takeIf { it.userId == userId && isOnItsWay(it) }

    private fun isOnItsWay(order: TopUp): Boolean =
        when (order.state) {
            TopUpState.CHECKING, TopUpState.PAID, TopUpState.DELAYED, TopUpState.COMPLETED -> true
            else -> false
        }

    private suspend fun tell(now: TopUpAtPartner.Now): Resource<TopUpView> {
        val said =
            flow.move(now.order.orderId, MoveSource.PERSON) { current ->
                current
                    .takeIf { it.state == TopUpState.AWAITING_PAYMENT }
                    ?.to(TopUpState.CHECKING)
                    ?.copy(saidPaidAt = clock.instant().truncatedTo(ChronoUnit.MICROS))
            } ?: now.order
        if (said.state != TopUpState.CHECKING) return Resource.success(views.of(said))
        val asked = driver.ask(said, CallKind.CONFIRM_TOP_UP) { now.partner.confirm(said.network, it) }
        if (!asked.isNotSent) return Resource.success(views.of(asked.order))
        driver.takeBack(said)
        return Resource.error(PaymentsError.PartnerUnavailable)
    }
}

/**
 * Cancels before the person says they paid. The order is only cancelled once the partner says so: until then a prompt
 * on the phone can still be paid.
 */
class CancelTopUp(
    private val atPartner: TopUpAtPartner,
    private val driver: TopUpDriver,
    private val views: TopUpViews,
) {
    suspend operator fun invoke(userId: UserId, orderId: UUID): Resource<TopUpView> {
        val now =
            when (val look = atPartner.look(userId, orderId, PaymentsError.OrderNotCancellable)) {
                is Resource.Error -> return look
                is Resource.Success -> look.data
            }
        if (!now.actions.cancel) return Resource.error(PaymentsError.OrderNotCancellable)
        return withContext(NonCancellable) {
            val asked = driver.cancel(now.order, now.partner)
            if (asked.isNotSent) return@withContext Resource.error(PaymentsError.PartnerUnavailable)
            Resource.success(views.of(asked.order))
        }
    }
}

/** Keeps the M-Pesa code of a payment that is in question. It is for support to take to the partner, and decides nothing. */
class GiveMpesaCode(
    private val orders: TopUpRepository,
    private val calls: PartnerCalls,
    private val flow: TopUpFlow,
    private val views: TopUpViews,
) {
    suspend operator fun invoke(
        userId: UserId,
        orderId: UUID,
        code: String,
    ): Resource<TopUpView> {
        val order =
            orders.find(PaymentOrderId(orderId))?.takeIf { it.userId == userId }
                ?: return Resource.error(PaymentsError.OrderNotFound)
        val given = code.filterNot { it.isWhitespace() }.uppercase()
        if (!CODE.matches(given)) return Resource.error(PaymentsError.MpesaCodeInvalid)
        val made = calls.of(order.orderId)
        if (!TopUpActions.takesCode(order, made)) return Resource.error(PaymentsError.MpesaCodeNotNeeded)
        val after =
            flow.move(order.orderId, MoveSource.PERSON) { current ->
                current.takeIf { TopUpActions.takesCode(it, made) }?.copy(mpesaCode = given)
            }
        // Said here too: the job no longer looks at an order that ended more than a week ago.
        after?.let(flow::saySaidPaid)
        return if (after?.mpesaCode == given) {
            Resource.success(views.of(after))
        } else {
            Resource.error(PaymentsError.MpesaCodeNotNeeded)
        }
    }

    private companion object {
        val CODE = Regex("[A-Z0-9]{10}")
    }
}
