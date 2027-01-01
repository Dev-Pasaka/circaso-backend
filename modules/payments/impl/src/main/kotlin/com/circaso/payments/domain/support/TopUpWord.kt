package com.circaso.payments.domain.support

import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.TopUpOrder
import com.circaso.payments.domain.models.MONEY_SEEN
import com.circaso.payments.domain.models.MissingAtPartner
import com.circaso.payments.domain.models.PromptSeen
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.models.TopUpReason
import com.circaso.payments.domain.models.TopUpState
import com.circaso.payments.domain.models.sideOf
import java.time.Instant
import java.time.temporal.ChronoUnit

/** How a top-up partner's word is taken. It only decides; [TopUpFlow] writes. What isn't expected goes to a person. */
internal object TopUpWord {
    /** What is wrong with the order the partner made, before anybody may be asked to pay it. */
    class Problem(val reason: TopUpReason, val detail: String)

    /**
     * Every check on a made order; null when it is exactly what the person accepted, to their own wallet. An answer
     * read back later doesn't say whether the quote was used, and then the amounts alone must be the same.
     */
    fun problemOf(order: TopUp, answer: TopUpOrder): Problem? =
        when {
            answer.isQuoteHonoured == false -> changed("quote")
            answer.isOtherMoney -> mismatch("money")
            answer.pay != order.pay -> changed("pay")
            answer.receive != order.receive -> changed("receive")
            answer.promptAmount != null && answer.promptAmount != order.pay -> changed("prompt_amount")
            !answer.tokenAddress.equals(order.tokenAddress, ignoreCase = true) -> mismatch("contract")
            !answer.walletAddress.equals(order.walletAddress, ignoreCase = true) -> mismatch("wallet")
            answer.reference != order.orderId.toString() -> mismatch("reference")
            answer.status == PartnerOrderStatus.AWAITING_DEPOSIT && answer.prompt == null -> mismatch("transfer_type")
            answer.expiresAt == null -> mismatch("no_deadline")
            else -> null
        }

    private fun changed(detail: String) = Problem(TopUpReason.PRICE_CHANGED, detail)

    private fun mismatch(detail: String) = Problem(TopUpReason.PARTNER_MISMATCH, detail)

    /**
     * [order] as [fresh], read just now, says it is; null when that changes nothing. Every difference from what was
     * agreed, and every word that can't follow the one before, is a person's to look into.
     */
    fun applied(
        order: TopUp,
        fresh: TopUpOrder,
        now: Instant,
    ): TopUp? {
        if (order.isOver || fresh.partnerOrderId != order.partnerOrderId) return null
        val side = sideOf(fresh)
        // Older news of the order, but it does have it.
        if (order.partnerSide?.updatedAt?.isAfter(side.updatedAt) == true) {
            return order.takeIf { it.missing != null }?.copy(missing = null)
        }
        val prompt = fresh.prompt?.let(PromptSeen::of) ?: order.prompt
        val seen =
            order.copy(
                partnerSide = side,
                missing = null,
                prompt = prompt,
                promptedAt = if (isNewPrompt(order.prompt, prompt, now)) now else order.promptedAt,
                noneWentAt = now.takeIf { order.state == TopUpState.AWAITING_PAYMENT && saysNoneWent(fresh) },
                expiresAt = fresh.expiresAt?.truncatedTo(ChronoUnit.MICROS) ?: order.expiresAt,
                payoutTxHash = fresh.payoutTxHash ?: order.payoutTxHash,
                moneySeenAt = order.moneySeenAt ?: now.takeIf { fresh.status in MONEY_SEEN },
            )
        val isStillNothing = order.state == TopUpState.FAILED && fresh.status in UNPAID
        return when {
            isStillNothing -> seen
            differs(order, fresh) -> seen.toReview(TopUpReason.PARTNER_MISMATCH)
            else -> moved(seen, fresh.status, order.partnerSide?.status)
        }
    }

    /** In this very answer: what it leaves out is no word of it. */
    private fun saysNoneWent(fresh: TopUpOrder): Boolean = fresh.prompt?.let(PromptSeen::of)?.saysNoneWent == true

    private fun isNewPrompt(
        before: PromptSeen?,
        after: PromptSeen?,
        now: Instant,
    ): Boolean {
        if (after == null || !after.wentOut(now)) return false
        return before == null || !before.wentOut(now) || (after.attempts ?: 0) > (before.attempts ?: 0)
    }

    /** What the partner leaves out of a later answer says nothing. */
    private fun differs(order: TopUp, fresh: TopUpOrder): Boolean =
        fresh.isOtherMoney ||
            (fresh.reference != null && fresh.reference != order.orderId.toString()) ||
            (fresh.pay != null && fresh.pay != order.pay) ||
            (fresh.receive != null && fresh.receive != order.receive) ||
            isOther(fresh.tokenAddress, order.tokenAddress) ||
            isOther(fresh.walletAddress, order.walletAddress)

    private fun isOther(theirs: String?, ours: String): Boolean =
        theirs != null && !theirs.equals(ours, ignoreCase = true)

    private fun moved(
        order: TopUp,
        status: PartnerOrderStatus,
        before: PartnerOrderStatus?,
    ): TopUp {
        // Staff have it: only the partner's final word takes it back, and not one it had said before.
        if (order.state == TopUpState.REVIEW && (status !in FINAL || status == before)) return order
        return when (status) {
            PartnerOrderStatus.AWAITING_DEPOSIT -> {
                if (order.hasMoney) backwards(order) else waiting(order)
            }

            // After it ended, a payment is only looked at: it counts once the partner has it.
            PartnerOrderStatus.CHECKING_DEPOSIT -> {
                when {
                    order.hasMoney -> backwards(order)
                    order.state.isUnpaidEnd -> order
                    else -> order.to(TopUpState.CHECKING)
                }
            }

            PartnerOrderStatus.PAYING_OUT -> {
                if (order.state in BEYOND_PAYOUT) backwards(order) else order.to(TopUpState.PAID)
            }

            PartnerOrderStatus.PAYOUT_DELAYED -> {
                if (order.state in BEYOND_PAYOUT) backwards(order) else order.to(TopUpState.DELAYED)
            }

            PartnerOrderStatus.COMPLETED -> {
                if (order.state == TopUpState.REFUNDING) backwards(order) else order.to(TopUpState.COMPLETED)
            }

            PartnerOrderStatus.REFUNDING -> {
                if (order.state == TopUpState.COMPLETED) backwards(order) else order.to(TopUpState.REFUNDING)
            }

            PartnerOrderStatus.REFUNDED -> {
                if (order.state == TopUpState.COMPLETED) backwards(order) else order.to(TopUpState.REFUNDED)
            }

            PartnerOrderStatus.EXPIRED -> {
                ended(order, TopUpState.EXPIRED, TopUpReason.EXPIRED)
            }

            PartnerOrderStatus.CANCELLED -> {
                ended(order, TopUpState.CANCELLED, TopUpReason.CANCELLED)
            }

            PartnerOrderStatus.DEPOSIT_INVALID -> {
                order.toReview(TopUpReason.DEPOSIT_INVALID)
            }

            PartnerOrderStatus.UNRECOGNISED -> {
                order.toReview(TopUpReason.UNKNOWN_STATUS)
            }
        }
    }

    private val TopUp.hasMoney: Boolean get() = state in WITH_MONEY

    private fun waiting(order: TopUp): TopUp =
        if (order.state == TopUpState.CREATING) order.to(TopUpState.AWAITING_PAYMENT) else order

    private fun ended(
        order: TopUp,
        state: TopUpState,
        reason: TopUpReason,
    ): TopUp =
        when {
            order.hasMoney -> backwards(order)
            order.state.isUnpaidEnd -> order
            else -> order.to(state, reason)
        }

    private fun backwards(order: TopUp): TopUp = order.toReview(TopUpReason.PARTNER_MISMATCH)

    /**
     * [order] after the partner said, at [now], that it has none. Repeated for [PartnerWord.MISSING_PATIENCE] it is a
     * person's to look into, unless it had ended unpaid anyway.
     */
    fun missing(order: TopUp, now: Instant): TopUp? {
        if (order.isOver || order.partnerOrderId == null) return null
        val missing = MissingAtPartner(order.missing?.since ?: now, now)
        val noted = order.copy(missing = missing)
        val isLeft =
            order.state.isUnpaidEnd || order.state == TopUpState.REVIEW ||
                !missing.hasLasted(PartnerWord.MISSING_PATIENCE)
        return if (isLeft) noted else noted.toReview(TopUpReason.PARTNER_MISSING)
    }

    private val FINAL = setOf(PartnerOrderStatus.COMPLETED, PartnerOrderStatus.REFUNDED)
    private val UNPAID =
        setOf(
            PartnerOrderStatus.AWAITING_DEPOSIT,
            PartnerOrderStatus.CHECKING_DEPOSIT,
            PartnerOrderStatus.EXPIRED,
            PartnerOrderStatus.CANCELLED,
        )
    private val BEYOND_PAYOUT = setOf(TopUpState.REFUNDING, TopUpState.COMPLETED)
    private val WITH_MONEY =
        setOf(TopUpState.PAID, TopUpState.DELAYED, TopUpState.REFUNDING, TopUpState.COMPLETED)
}
